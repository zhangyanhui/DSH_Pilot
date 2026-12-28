package com.yohannzhang.aigit.dsh;

import com.intellij.openapi.diagnostic.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * dsh web 进程的复用处（按工程目录区分）。
 * <p>
 * 工具窗关闭时不再立刻杀掉 dsh 进程，下次打开直接复用同一个端口与 token，
 * 省掉 node 冷启动和 profile 初始化；进程空闲一段时间后自动回收，避免长期占用内存。
 * <p>
 * 状态机只锁内存状态：进程启动在锁外进行，同一目录的并发请求共享同一个启动结果，
 * 启动失败或被取消会同步通知等待方；关闭进程统一放到后台线程，不阻塞 EDT。
 */
public final class DshWebSession {

    private static final Logger LOG = Logger.getInstance(DshWebSession.class);
    /** 窗口关闭后进程保留的时长，期间重新打开可以秒进 */
    private static final long IDLE_TIMEOUT_MINUTES = 10L;
    /** 等待其他线程启动结果的上限，防止启动方异常退出时无限等待 */
    private static final long START_WAIT_TIMEOUT_SECONDS = 120L;

    private static final ScheduledExecutorService IDLE_TIMER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "dsh-web-idle");
        thread.setDaemon(true);
        return thread;
    });

    /** 进程关闭放到后台线程，避免 EDT 或空闲定时器被 waitFor 阻塞 */
    private static final ExecutorService CLOSER = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "dsh-web-close");
        thread.setDaemon(true);
        return thread;
    });

    private static final Object LOCK = new Object();
    private static final Map<Path, Entry> SESSIONS = new HashMap<>();

    static {
        // IDE 退出时兜底杀掉子进程，避免 node 残留；并行收尾，不拖慢退出
        Runtime.getRuntime().addShutdownHook(new Thread(DshWebSession::invalidateAll, "dsh-web-shutdown"));
    }

    private DshWebSession() {
    }

    private static final class Entry {
        private final Path key;
        private final CompletableFuture<DshWebServer> future = new CompletableFuture<>();
        /** 以下字段受 LOCK 保护 */
        private DshWebServer server;
        private boolean starting = true;
        private boolean discarded;
        private ScheduledFuture<?> idleTask;

        private Entry(Path key) {
            this.key = key;
        }
    }

    /**
     * 取得可用的 dsh web 进程：同一工程已有存活进程时直接复用，否则新启动一个
     */
    public static DshWebServer acquire(Path dir) throws IOException {
        Path key = normalize(dir);
        // 所有工程共用一个 dsh web 实例：切工程只切工作区，不重启进程
        synchronized (LOCK) {
            Entry alive = anyAliveLocked();
            if (alive != null) {
                cancelIdleLocked(alive);
                if (!key.equals(alive.key)) {
                    // 新工程先登记到工作区列表，前端脚本才能切过去
                    DshWebServer.prepareWorkspace(dir);
                    LOG.info("复用 dsh web 实例，工作区切换到: " + dir);
                }
                return alive.server;
            }
        }
        while (true) {
            Entry entry;
            CompletableFuture<DshWebServer> pending = null;
            DshWebServer stale = null;
            boolean owner = false;
            synchronized (LOCK) {
                entry = SESSIONS.get(key);
                if (entry != null) {
                    if (entry.server != null && entry.server.isAlive()) {
                        cancelIdleLocked(entry);
                        return entry.server;
                    }
                    if (entry.starting) {
                        pending = entry.future;
                    } else {
                        SESSIONS.remove(key);
                        cancelIdleLocked(entry);
                        entry.discarded = true;
                        stale = entry.server;
                    }
                }
                if (pending == null) {
                    entry = new Entry(key);
                    SESSIONS.put(key, entry);
                    owner = true;
                }
            }
            if (stale != null) {
                closeAsync(stale);
            }
            if (pending != null) {
                awaitStart(pending);
                continue;
            }
            if (owner) {
                return startOwned(key, entry);
            }
        }
    }

    private static DshWebServer startOwned(Path key, Entry entry) throws IOException {
        DshWebServer started = null;
        try {
            String executable = DshRuntime.executable();
            if (executable == null || executable.isBlank()) {
                throw new IOException(DshRuntime.notFoundMessage());
            }
            started = DshWebServer.start(key, executable, () -> isDiscarded(key, entry));
            boolean accepted;
            synchronized (LOCK) {
                accepted = !entry.discarded && SESSIONS.get(key) == entry;
                if (accepted) {
                    entry.server = started;
                    entry.starting = false;
                }
            }
            if (!accepted) {
                closeAsync(started);
                IOException cancelled = new IOException("dsh web 启动已取消");
                entry.future.completeExceptionally(cancelled);
                throw cancelled;
            }
            LOG.info("dsh web 已就绪: " + hideToken(started.getUrl()));
            entry.future.complete(started);
            return started;
        } catch (Throwable t) {
            failEntry(key, entry, t);
            if (started != null) {
                closeAsync(started);
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new IOException("dsh web 启动失败", t);
        }
    }

    private static boolean isDiscarded(Path key, Entry entry) {
        synchronized (LOCK) {
            return entry.discarded || SESSIONS.get(key) != entry;
        }
    }

    private static void failEntry(Path key, Entry entry, Throwable error) {
        synchronized (LOCK) {
            entry.starting = false;
            entry.discarded = true;
            cancelIdleLocked(entry);
            if (SESSIONS.get(key) == entry) {
                SESSIONS.remove(key);
            }
        }
        entry.future.completeExceptionally(error);
    }

    private static void awaitStart(CompletableFuture<DshWebServer> future) throws IOException {
        try {
            future.get(START_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 dsh web 启动被中断");
        } catch (TimeoutException e) {
            throw new IOException("等待 dsh web 启动超时");
        } catch (CancellationException e) {
            throw new IOException("dsh web 启动已取消");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IOException("dsh web 启动失败", cause);
        }
    }

    /**
     * 工具窗关闭时调用：只回收自己用过的那个进程，进程先留着，空闲超时后再关闭
     */
    public static void release(Path dir, DshWebServer expected) {
        if (expected == null) {
            return;
        }
        Path key = normalize(dir);
        synchronized (LOCK) {
            Entry entry = SESSIONS.get(key);
            if (entry == null || entry.server != expected) {
                // 共享实例可能登记在别的工程名下，按进程实例找回
                entry = entryByServerLocked(expected);
            }
            if (entry == null) {
                return;
            }
            scheduleIdleLocked(entry.key, entry);
        }
    }

    /**
     * 立即回收该工程的进程（重试启动、JCEF 不可用时使用）；关闭动作在后台执行，不阻塞调用线程
     */
    public static void invalidate(Path dir) {
        Path key = normalize(dir);
        List<Entry> victims = new ArrayList<>();
        synchronized (LOCK) {
            Entry entry = SESSIONS.remove(key);
            if (entry != null) {
                victims.add(entry);
            } else {
                // 共享实例可能登记在别的工程名下，全部回收后重新启动
                victims.addAll(SESSIONS.values());
                SESSIONS.clear();
            }
            for (Entry victim : victims) {
                cancelIdleLocked(victim);
                victim.discarded = true;
                victim.starting = false;
            }
        }
        for (Entry victim : victims) {
            victim.future.completeExceptionally(new IOException("dsh web 启动已取消"));
            if (victim.server != null) {
                closeAsync(victim.server);
            }
        }
    }

    private static Entry anyAliveLocked() {
        for (Entry entry : SESSIONS.values()) {
            if (entry.server != null && entry.server.isAlive()) {
                return entry;
            }
        }
        return null;
    }

    private static Entry entryByServerLocked(DshWebServer server) {
        for (Entry entry : SESSIONS.values()) {
            if (entry.server == server) {
                return entry;
            }
        }
        return null;
    }

    private static void scheduleIdleLocked(Path key, Entry entry) {
        cancelIdleLocked(entry);
        entry.idleTask = IDLE_TIMER.schedule(() -> closeIfIdle(key, entry),
                IDLE_TIMEOUT_MINUTES, TimeUnit.MINUTES);
    }

    private static void closeIfIdle(Path key, Entry expected) {
        DshWebServer server;
        synchronized (LOCK) {
            if (SESSIONS.get(key) != expected || expected.server == null) {
                return;
            }
            expected.idleTask = null;
            expected.discarded = true;
            SESSIONS.remove(key);
            server = expected.server;
        }
        LOG.info("dsh web 空闲超时，回收进程: " + key);
        closeAsync(server);
    }

    private static void invalidateAll() {
        List<Entry> entries;
        synchronized (LOCK) {
            entries = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
            for (Entry entry : entries) {
                cancelIdleLocked(entry);
                entry.discarded = true;
                entry.starting = false;
            }
        }
        IOException cancelled = new IOException("dsh web 启动已取消");
        for (Entry entry : entries) {
            entry.future.completeExceptionally(cancelled);
        }
        DshWebServer.shutdownAll();
    }

    private static void closeAsync(DshWebServer server) {
        try {
            CLOSER.execute(() -> {
                try {
                    server.close();
                } catch (RuntimeException e) {
                    LOG.info("关闭 dsh web 进程失败: " + e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            server.close();
        }
    }

    private static void cancelIdleLocked(Entry entry) {
        ScheduledFuture<?> task = entry.idleTask;
        entry.idleTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private static Path normalize(Path dir) {
        Path base = dir == null ? Path.of(".") : dir;
        return base.toAbsolutePath().normalize();
    }

    private static String hideToken(String url) {
        return url == null ? "" : url.replaceAll("(token=)[^&]+", "$1***");
    }
}
