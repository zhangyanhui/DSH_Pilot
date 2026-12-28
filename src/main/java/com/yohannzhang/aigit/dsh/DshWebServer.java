package com.yohannzhang.aigit.dsh;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * 以 `dsh --profile web` 启动 dsh 自带的 Web UI，交给 JCEF 直接加载。
 * 只负责起进程、解析出带 token 的访问地址、退出时收尸，不参与协议收发，
 * 也不覆盖 dsh 的模型配置（模型与地址由 dsh 自己管理）。
 */
public final class DshWebServer implements AutoCloseable {

    private static final Logger LOG = Logger.getInstance(DshWebServer.class);
    /** 整个启动流程（含不同参数重试）的总超时，避免异常时长时间卡在启动中 */
    private static final long START_TIMEOUT_SECONDS = 60L;
    /** dsh web 启动完成后会在 stdout 打印这一行前缀 */
    private static final String URL_PREFIX = "dsh web:";
    /** 记录所有存活进程（包括正在启动中的），IDE 退出时统一并行收尾 */
    private static final Set<Process> LIVE_PROCESSES = ConcurrentHashMap.newKeySet();
    private static final Object WORKSPACE_LOCK = new Object();
    /** 最近一次启动实际使用的 DSH_HOME */
    private static volatile Path lastHome;

    private final Process process;
    private final String url;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * @param workingDir    工程根目录，决定 dsh web 的默认工作目录
     * @param dshExecutable dsh 可执行文件（绝对路径或用 PATH 解析的命令名）
     */
    public static DshWebServer start(Path workingDir, String dshExecutable) throws IOException {
        return start(workingDir, dshExecutable, () -> false);
    }

    /**
     * @param cancelled 启动过程中被取消（例如窗口关闭或重试启动），为 true 时尽快终止进程并退出
     */
    static DshWebServer start(Path workingDir, String dshExecutable, BooleanSupplier cancelled) throws IOException {
        IOException last = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_TIMEOUT_SECONDS);
        // 1) 标准启动；2) 早期 dsh 没有 --no-open；3) 直接启动脚本静默退出时改用 node 执行脚本本体
        for (List<String> body : List.of(
                List.of("--port", "0", "--no-open", "--host", "127.0.0.1"),
                List.of("--port", "0", "--host", "127.0.0.1"))) {
            if (cancelled.getAsBoolean()) {
                throw new IOException("dsh web 启动已取消");
            }
            long remainingMs = remainingMillis(deadline);
            if (remainingMs <= 0) {
                break;
            }
            try {
                return launch(workingDir, DshRuntime.command(dshExecutable, "web", body), dshExecutable,
                        remainingMs, cancelled);
            } catch (IOException e) {
                if (cancelled.getAsBoolean()) {
                    throw new IOException("dsh web 启动已取消");
                }
                last = e;
            }
        }
        long remainingMs = remainingMillis(deadline);
        if (remainingMs > 0) {
            if (cancelled.getAsBoolean()) {
                throw new IOException("dsh web 启动已取消");
            }
            List<String> viaNode = DshRuntime.nodeCommand(dshExecutable, "web",
                    List.of("--port", "0", "--no-open", "--host", "127.0.0.1"));
            if (viaNode != null) {
                try {
                    return launch(workingDir, viaNode, dshExecutable, remainingMs, cancelled);
                } catch (IOException e) {
                    if (cancelled.getAsBoolean()) {
                        throw new IOException("dsh web 启动已取消");
                    }
                    last = e;
                }
            }
        }
        if (cancelled.getAsBoolean()) {
            throw new IOException("dsh web 启动已取消");
        }
        throw last == null ? new IOException("dsh web 启动失败") : last;
    }

    /**
     * 最近一次启动实际使用的 dsh 数据目录，供诊断信息展示
     */
    public static Path lastHome() {
        return lastHome;
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static DshWebServer launch(Path workingDir, List<String> argv, String dshExecutable,
                                       long timeoutMs, BooleanSupplier cancelled) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workingDir.toFile());
        DshRuntime.prepareEnvironment(builder, dshExecutable);
        // 直接复用用户自己的 dsh 数据目录，多工程共用一个进程，启动最快
        lastHome = userDshHome();

        long startedAt = System.currentTimeMillis();
        Process process = builder.start();
        LIVE_PROCESSES.add(process);
        AtomicReference<String> url = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        StringBuilder out = new StringBuilder();
        StringBuilder errors = new StringBuilder();

        Thread stdout = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (out) {
                        out.append(line).append('\n');
                        if (out.length() > 4000) {
                            out.delete(0, out.length() - 4000);
                        }
                    }
                    checkUrlLine(line, url, ready);
                }
            } catch (IOException ignored) {
                // 进程退出时忽略
            } finally {
                ready.countDown();
            }
        }, "dsh-web-stdout");
        stdout.setDaemon(true);
        stdout.start();

        Thread stderr = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    checkUrlLine(line, url, ready);
                    LOG.info("[dsh web] " + sanitizeToken(line));
                    synchronized (errors) {
                        errors.append(line).append('\n');
                        if (errors.length() > 4000) {
                            errors.delete(0, errors.length() - 4000);
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程退出时忽略
            }
        }, "dsh-web-stderr");
        stderr.setDaemon(true);
        stderr.start();

        boolean finished = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            while (true) {
                if (cancelled.getAsBoolean()) {
                    break;
                }
                if (!process.isAlive() && url.get() == null) {
                    break;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                long slice = Math.min(TimeUnit.NANOSECONDS.toMillis(remaining), 200L);
                if (ready.await(Math.max(1L, slice), TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        boolean aborted = cancelled.getAsBoolean();
        String resolved = url.get();
        if (!finished || resolved == null) {
            Integer exitCode = null;
            try {
                if (process.waitFor(aborted ? 0L : 500L, TimeUnit.MILLISECONDS)) {
                    exitCode = process.exitValue();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            destroyProcess(process, aborted ? 200L : 1000L);
            if (aborted) {
                throw new IOException("dsh web 启动已取消");
            }
            try {
                stderr.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String detail = failureDetail(argv, startedAt, exitCode, out, errors);
            LOG.warn(detail);
            throw new IOException(detail);
        }
        LOG.info("dsh web 就绪，用时 " + (System.currentTimeMillis() - startedAt) + "ms: " + resolved);
        return new DshWebServer(process, resolved);
    }

    private static void checkUrlLine(String line, AtomicReference<String> url, CountDownLatch ready) {
        if (url.get() != null) {
            return;
        }
        String trimmed = line.trim();
        if (!trimmed.startsWith(URL_PREFIX)) {
            return;
        }
        String candidate = trimmed.substring(URL_PREFIX.length()).trim();
        if (candidate.startsWith("http") && url.compareAndSet(null, candidate)) {
            ready.countDown();
        }
    }

    private static String sanitizeToken(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("(?i)([?&]token=)[^&\\s]+", "$1***");
    }

    /**
     * 启动失败时把命令、耗时、退出码与两端输出都带上，便于用户直接复制诊断信息
     */
    private static String failureDetail(List<String> argv, long startedAt, Integer exitCode,
                                        StringBuilder out, StringBuilder errors) {
        StringBuilder sb = new StringBuilder("dsh web 启动失败");
        sb.append("（耗时 ").append(System.currentTimeMillis() - startedAt).append("ms");
        if (exitCode != null) {
            sb.append("，exit=").append(exitCode);
            if (exitCode == 137 || exitCode == 143) {
                sb.append("，进程被强制终止，可能是安全软件或系统限制拦截");
            }
        } else {
            sb.append("，等待超时，进程仍在运行");
        }
        sb.append("）");
        String command = String.join(" ", argv);
        sb.append("\n命令: ").append(command);
        String error;
        synchronized (errors) {
            error = errors.toString().trim();
        }
        if (!error.isEmpty()) {
            sb.append("\nstderr: ").append(tail(sanitizeToken(error), 800));
            if (error.contains("Unexpected reserved word") || error.contains("SyntaxError")) {
                sb.append("\n提示：dsh 需要 Node.js 24.22.3+（或 26.13.1+），当前 node 版本过低，")
                        .append("请升级 Node.js 或在 Settings > Tools > DSH Pilot 里指定可用的 dsh 路径。");
            }
        }
        String output;
        synchronized (out) {
            output = out.toString().trim();
        }
        if (!output.isEmpty()) {
            sb.append("\nstdout: ").append(tail(sanitizeToken(output), 500));
        }
        return sb.toString();
    }

    private static String tail(String text, int limit) {
        return text.length() <= limit ? text : text.substring(text.length() - limit);
    }

    /** 已经写入过工作区的工程目录，避免重复读写 workspace.json */
    private static final Set<Path> SEEDED_PROJECTS = ConcurrentHashMap.newKeySet();

    /**
     * dsh 的配置目录：优先 DSH_HOME，其次 ~/.dsh（与用户命令行里的 dsh 共用同一份配置）
     */
    private static Path userDshHome() {
        String fromShell = DshRuntime.loginShellEnv().get("DSH_HOME");
        if (fromShell != null && !fromShell.isBlank()) {
            return Paths.get(fromShell.trim());
        }
        String fromEnv = System.getenv("DSH_HOME");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Paths.get(fromEnv.trim());
        }
        return Paths.get(System.getProperty("user.home", "."), ".dsh");
    }

    /**
     * 用户真正打开 dsh Web 窗口时才把工程目录写进 dsh 的工作区注册表，
     * 避免后台预热/启动阶段静默改写用户配置。
     */
    public static void prepareWorkspace(Path projectRoot) {
        seedWorkspace(projectRoot);
    }

    /**
     * 把工程目录写进工作区注册表，让 Web UI 直接以当前项目为工作区。
     * 兼容 dsh 的 v2 / v3 存储格式，版本不认识时直接跳过，不碰原文件。
     */
    private static void seedWorkspace(Path projectRoot) {
        if (projectRoot == null || projectRoot.toString().isBlank()) {
            return;
        }
        Path normalized = projectRoot.toAbsolutePath().normalize();
        if (SEEDED_PROJECTS.contains(normalized)) {
            return;
        }
        synchronized (WORKSPACE_LOCK) {
            seedWorkspaceLocked(projectRoot);
            SEEDED_PROJECTS.add(normalized);
        }
    }

    private static void seedWorkspaceLocked(Path projectRoot) {
        Path file = userDshHome().resolve("storages").resolve("workspace.json");
        try {
            String target = projectRoot.toAbsolutePath().normalize().toString();
            JsonObject root = readWorkspaceStore(file);
            JsonObject unit = object(root, "unit");
            JsonElement versionElement = unit == null ? null : unit.get("version");
            int version = versionElement != null && versionElement.isJsonPrimitive() ? versionElement.getAsInt() : -1;
            JsonObject global = object(root, "global");
            JsonObject tables = object(root, "tables");
            if (global == null || tables == null) {
                return;
            }
            if (version == 2) {
                if (seededV2(tables, target)) {
                    return;
                }
                registerV2(tables, global, projectRoot, target);
            } else if (version == 3) {
                if (seededV3(tables, target)) {
                    return;
                }
                registerV3(tables, global, projectRoot, target);
            } else {
                LOG.info("workspace 存储格式版本不匹配（" + version + "），跳过工作区预置");
                return;
            }
            writeWorkspaceStore(file, root);
            LOG.info("已预置 dsh web 工作区(v" + version + "): " + target);
        } catch (Exception e) {
            // 预置失败不影响启动，用户仍可手动选择工作区
            LOG.info("预置 dsh web 工作区失败，跳过", e);
        }
    }

    private static JsonObject readWorkspaceStore(Path file) throws IOException {
        if (Files.isRegularFile(file)) {
            String text = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (!text.isEmpty()) {
                JsonElement parsed = JsonParser.parseString(text);
                if (parsed.isJsonObject()) {
                    return parsed.getAsJsonObject();
                }
            }
        }
        return emptyWorkspaceStore();
    }

    private static void writeWorkspaceStore(Path file, JsonObject root) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling("workspace.json.aigc-tmp");
        Files.writeString(temp, root.toString(), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static JsonObject workspacesTable(JsonObject tables) {
        JsonObject workspaces = object(tables, "workspaces");
        if (workspaces == null) {
            workspaces = new JsonObject();
            tables.add("workspaces", workspaces);
        }
        return workspaces;
    }

    private static boolean seededV2(JsonObject tables, String target) {
        for (Map.Entry<String, JsonElement> entry : workspacesTable(tables).entrySet()) {
            JsonObject record = entry.getValue().isJsonObject() ? entry.getValue().getAsJsonObject() : null;
            if (record != null && target.equals(text(record, "path"))) {
                return true;
            }
        }
        return false;
    }

    private static void registerV2(JsonObject tables, JsonObject global, Path projectRoot, String target) {
        JsonObject workspaces = workspacesTable(tables);
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        JsonObject record = new JsonObject();
        record.addProperty("path", target);
        record.addProperty("title", title(projectRoot, target));
        record.add("sessionIds", new JsonArray());
        record.addProperty("createdAt", now);
        record.addProperty("updatedAt", now);
        workspaces.add(id, record);
        appendWorkspaceId(global, id);
    }

    /**
     * v3 把目录放在 environments 里，工作区通过 defaultEnvironmentId 引用
     */
    private static boolean seededV3(JsonObject tables, String target) {
        JsonObject environments = object(tables, "environments");
        if (environments == null) {
            return false;
        }
        for (Map.Entry<String, JsonElement> entry : workspacesTable(tables).entrySet()) {
            JsonObject record = entry.getValue().isJsonObject() ? entry.getValue().getAsJsonObject() : null;
            if (record == null) {
                continue;
            }
            JsonElement envElement = environments.get(text(record, "defaultEnvironmentId"));
            if (envElement == null || !envElement.isJsonObject()) {
                continue;
            }
            JsonElement resources = envElement.getAsJsonObject().get("resources");
            if (resources == null || !resources.isJsonArray()) {
                continue;
            }
            for (JsonElement resource : resources.getAsJsonArray()) {
                if (resource.isJsonObject() && target.equals(text(resource.getAsJsonObject(), "path"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void registerV3(JsonObject tables, JsonObject global, Path projectRoot, String target) {
        JsonObject workspaces = workspacesTable(tables);
        JsonObject environments = object(tables, "environments");
        if (environments == null) {
            environments = new JsonObject();
            tables.add("environments", environments);
        }
        String workspaceId = UUID.randomUUID().toString();
        String environmentId = UUID.randomUUID().toString();
        String now = Instant.now().toString();

        JsonObject resource = new JsonObject();
        resource.addProperty("kind", "dir");
        resource.addProperty("path", target);
        JsonArray resources = new JsonArray();
        resources.add(resource);

        JsonObject environment = new JsonObject();
        environment.add("resources", resources);
        environment.addProperty("createdAt", now);
        environment.addProperty("updatedAt", now);
        environments.add(environmentId, environment);

        JsonObject record = new JsonObject();
        record.addProperty("title", title(projectRoot, target));
        record.addProperty("defaultEnvironmentId", environmentId);
        record.add("sessionIds", new JsonArray());
        record.addProperty("createdAt", now);
        record.addProperty("updatedAt", now);
        workspaces.add(workspaceId, record);
        appendWorkspaceId(global, workspaceId);
    }

    private static void appendWorkspaceId(JsonObject global, String id) {
        JsonArray ids = global.has("workspaceIds") && global.get("workspaceIds").isJsonArray()
                ? global.getAsJsonArray("workspaceIds") : new JsonArray();
        ids.add(id);
        global.add("workspaceIds", ids);
        global.addProperty("initialized", true);
        if (!global.has("archivedSessionIds")) {
            global.add("archivedSessionIds", new JsonArray());
        }
        if (!global.has("pinnedSessionIds")) {
            global.add("pinnedSessionIds", new JsonArray());
        }
    }

    /**
     * 空的工作区存储骨架，字段对齐 dsh 的 domain version 3
     */
    private static JsonObject emptyWorkspaceStore() {
        JsonObject unit = new JsonObject();
        unit.addProperty("name", "workspace");
        unit.addProperty("version", 3);

        JsonObject global = new JsonObject();
        global.addProperty("initialized", true);
        global.add("workspaceIds", new JsonArray());
        global.add("archivedSessionIds", new JsonArray());
        global.add("pinnedSessionIds", new JsonArray());

        JsonObject tables = new JsonObject();
        tables.add("workspaces", new JsonObject());
        tables.add("environments", new JsonObject());

        JsonObject root = new JsonObject();
        root.add("unit", unit);
        root.add("global", global);
        root.add("tables", tables);
        return root;
    }

    private static String title(Path projectRoot, String fallback) {
        Path name = projectRoot.getFileName();
        return name == null ? fallback : name.toString();
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement element = parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String text(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    private DshWebServer(Process process, String url) {
        this.process = process;
        this.url = url;
    }

    public String getUrl() {
        return url;
    }

    public boolean isAlive() {
        boolean alive = !closed.get() && process.isAlive();
        if (!alive) {
            LIVE_PROCESSES.remove(process);
        }
        return alive;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        destroyProcess(process, 3000L);
    }

    /**
     * IDE 退出时并行结束所有 dsh web 进程（包括仍在启动中的），每个进程最多等 300ms，
     * 避免串行 waitFor 拖慢退出
     */
    static void shutdownAll() {
        List<Process> processes = new ArrayList<>(LIVE_PROCESSES);
        if (processes.isEmpty()) {
            return;
        }
        List<Thread> threads = new ArrayList<>(processes.size());
        for (Process process : processes) {
            Thread thread = new Thread(() -> destroyProcess(process, 300L), "dsh-web-shutdown-close");
            thread.setDaemon(true);
            thread.start();
            threads.add(thread);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (Thread thread : threads) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * 连子进程一起收掉，避免 node 的 worker 残留
     */
    private static void destroyProcess(Process process, long graceMillis) {
        DshRuntime.destroyProcessTree(process, graceMillis);
        LIVE_PROCESSES.remove(process);
    }
}
