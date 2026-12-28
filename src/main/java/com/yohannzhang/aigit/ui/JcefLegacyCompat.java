package com.yohannzhang.aigit.ui;

import com.intellij.openapi.diagnostic.Logger;
import org.cef.CefApp;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.callback.CefCallback;
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.handler.CefResourceHandler;
import org.cef.handler.CefResourceHandlerAdapter;
import org.cef.handler.CefResourceRequestHandler;
import org.cef.handler.CefResourceRequestHandlerAdapter;
import org.cef.misc.BoolRef;
import org.cef.misc.IntRef;
import org.cef.misc.StringRef;
import org.cef.network.CefRequest;
import org.cef.network.CefResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 兼容旧版 JCEF（Chromium &lt; 94）：dsh Web 前端使用了 class static block、
 * Object.hasOwn、Array/String.prototype.at、Promise.withResolvers、AbortSignal.any
 * 等较新的语法和 API，2021.3 自带 JCEF（Chromium 89）会解析失败或运行报错导致白屏。
 * 这里通过 CEF 资源拦截在本地改写 JS：静态块转为静态字段 IIFE，无法解析的 v 正则降级
 * 为 u 模式，并在脚本开头注入最小 polyfill。
 */
final class JcefLegacyCompat {

    private static final Logger LOGGER = Logger.getInstance(JcefLegacyCompat.class);
    private static final int MIN_CHROME_WITH_STATIC_BLOCK = 94;
    private static final int MAX_SCRIPT_BYTES = 32 * 1024 * 1024;
    private static final long MAX_CACHE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_CACHE_ENTRIES = 64;
    /** 资源拦截的下载不再占用 CEF 的 IO 线程，固定少量线程防止请求堆积占满内存 */
    private static final ExecutorService FETCH_EXECUTOR = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "dsh-jcef-compat-fetch");
        thread.setDaemon(true);
        return thread;
    });

    // dsh PDF 预览 chunk 中的 linkify 正则在 Chromium 112+ 才支持 v flag，
    // 替换为语义等价的 u 模式写法，避免 Chromium 89 整段脚本解析失败。
    private static final String PDF_LINKIFY_V_REGEX =
            "/\\b(?:https?:\\/\\/|mailto:|www\\.)(?:[\\S--[\\p{P}<>]]|\\/|[\\S--[\\[\\]]]+[\\S--[\\p{P}<>]])+"
                    + "|(?=\\p{L})[\\S--[@\\p{Ps}\\p{Pe}<>]]{1,64}@([\\S--[[\\p{P}--\\-]<>]]{1,63}"
                    + "(?:\\.[\\S--[[\\p{P}--\\-]<>]]{1,63})+)/gv";
    private static final String PDF_LINKIFY_U_REGEX =
            "/\\b(?:https?:\\/\\/|mailto:|www\\.)(?:[^\\s\\p{P}<>]|\\/|[^\\s\\[\\]]+[^\\s\\p{P}<>])+"
                    + "|(?=\\p{L})[^\\s@\\p{Ps}\\p{Pe}<>]{1,64}@((?:[^\\s\\p{P}<>]|-){1,63}"
                    + "(?:\\.(?:[^\\s\\p{P}<>]|-){1,63})+)/gu";

    private static final String POLYFILL_JS = loadPolyfill();

    private JcefLegacyCompat() {
    }

    private static String loadPolyfill() {
        try (InputStream in = JcefLegacyCompat.class.getResourceAsStream("legacy-polyfill.js")) {
            if (in == null) {
                LOGGER.warn("未找到旧版 JCEF polyfill 资源 legacy-polyfill.js");
                return "";
            }
            return new String(readAll(in, 4 * 1024 * 1024), StandardCharsets.UTF_8) + "\n";
        } catch (IOException e) {
            LOGGER.warn("加载旧版 JCEF polyfill 失败: " + e.getMessage());
            return "";
        }
    }

    static int chromiumMajorVersion() {
        try {
            return CefApp.getInstance().getVersion().CHROME_VERSION_MAJOR;
        } catch (Throwable t) {
            return -1;
        }
    }

    static String chromiumVersionText() {
        try {
            String text = CefApp.getInstance().getVersion().getChromeVersion();
            if (text == null || text.isBlank() || text.startsWith("0.0.0")) {
                return "未知（JCEF 未初始化，IDE 基线 " + ideBaseline() + "）";
            }
            return text;
        } catch (Throwable t) {
            return "未知";
        }
    }

    static boolean needsLegacySupport() {
        int major = chromiumMajorVersion();
        if (major > 0) {
            return major < MIN_CHROME_WITH_STATIC_BLOCK;
        }
        // JCEF 还没初始化时版本号是 0.0.0.0，读不到真实版本：
        // 2022.2 起 IDE 自带 Chromium 100+，按 IDE 基线兜底，避免在新 IDE 上误启用旧内核改写
        return ideBaseline() < 222;
    }

    /**
     * IDE 基线版本（如 2021.3 为 213），取不到时返回较大值，按“新 IDE”处理
     */
    private static int ideBaseline() {
        try {
            return com.intellij.openapi.application.ApplicationInfo.getInstance().getBuild().getBaselineVersion();
        } catch (Throwable t) {
            return Integer.MAX_VALUE;
        }
    }

    static byte[] transformJs(byte[] source) {
        String js = new String(source, StandardCharsets.UTF_8);
        if (!js.isEmpty() && js.charAt(0) == '\uFEFF') {
            js = js.substring(1);
        }
        if (js.contains(PDF_LINKIFY_V_REGEX)) {
            js = js.replace(PDF_LINKIFY_V_REGEX, PDF_LINKIFY_U_REGEX);
        }
        String transformed = POLYFILL_JS + rewriteStaticBlocks(js);
        return transformed.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] readAll(InputStream input, int maxBytes) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024)) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > maxBytes) {
                    throw new IOException("内容超过大小上限（" + maxBytes + " 字节）");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    // ---- class static block 改写 ----

    private static final int TOK_START = 0;
    private static final int TOK_VALUE = 1;
    private static final int TOK_PUNCT = 2;
    private static final int TOK_KEYWORD = 3;

    static String rewriteStaticBlocks(String src) {
        return rewriteStaticBlocks(src, new int[]{0});
    }

    private static String rewriteStaticBlocks(String src, int[] counter) {
        int n = src.length();
        StringBuilder out = new StringBuilder(n + 64);
        int i = 0;
        int copyFrom = 0;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                String word = src.substring(start, i);
                if ("static".equals(word)) {
                    int brace = skipTrivia(src, i);
                    if (brace < n && src.charAt(brace) == '{') {
                        int end = findMatchingBrace(src, brace);
                        if (end > brace) {
                            out.append(src, copyFrom, start);
                            int id = counter[0]++;
                            out.append("static __dshPilotStaticBlock").append(id).append("=(()=>{");
                            out.append(rewriteStaticBlocks(src.substring(brace + 1, end), counter));
                            out.append("})();");
                            copyFrom = end + 1;
                            i = end + 1;
                            last = TOK_VALUE;
                            continue;
                        }
                    }
                }
                last = keywordAllowsRegex(word) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        out.append(src, copyFrom, n);
        return out.toString();
    }

    private static int findMatchingBrace(String src, int openBrace) {
        int n = src.length();
        int depth = 0;
        int i = openBrace;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                last = keywordAllowsRegex(src.substring(start, i)) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '{') {
                depth++;
                i++;
                last = TOK_PUNCT;
                continue;
            }
            if (c == '}') {
                depth--;
                i++;
                if (depth == 0) {
                    return i - 1;
                }
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        return -1;
    }

    private static int skipQuoted(String src, int start, char quote) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) {
                return i + 1;
            }
            if (c == '\n' || c == '\r') {
                return i + 1;
            }
            i++;
        }
        return n;
    }

    private static int skipTemplate(String src, int start) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '`') {
                return i + 1;
            }
            if (c == '$' && i + 1 < n && src.charAt(i + 1) == '{') {
                i = skipTemplateExpression(src, i + 2);
                continue;
            }
            i++;
        }
        return n;
    }

    private static int skipTemplateExpression(String src, int start) {
        int n = src.length();
        int depth = 1;
        int i = start;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int identStart = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                last = keywordAllowsRegex(src.substring(identStart, i)) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '{') {
                depth++;
                i++;
                last = TOK_PUNCT;
                continue;
            }
            if (c == '}') {
                depth--;
                i++;
                if (depth == 0) {
                    return i;
                }
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        return n;
    }

    private static int skipLineComment(String src, int start) {
        int n = src.length();
        int i = start + 2;
        while (i < n && src.charAt(i) != '\n' && src.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String src, int start) {
        int n = src.length();
        int i = start + 2;
        while (i + 1 < n) {
            if (src.charAt(i) == '*' && src.charAt(i + 1) == '/') {
                return i + 2;
            }
            i++;
        }
        return n;
    }

    private static int skipRegex(String src, int start) {
        int n = src.length();
        int i = start + 1;
        boolean inClass = false;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '\n' || c == '\r') {
                return i;
            }
            if (c == '[') {
                inClass = true;
                i++;
                continue;
            }
            if (c == ']') {
                inClass = false;
                i++;
                continue;
            }
            if (c == '/' && !inClass) {
                i++;
                while (i < n && Character.isLetter(src.charAt(i))) {
                    i++;
                }
                return i;
            }
            i++;
        }
        return n;
    }

    private static int skipTrivia(String src, int start) {
        int n = src.length();
        int i = start;
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
            }
            return i;
        }
        return n;
    }

    private static int skipNumber(String src, int start) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '.') {
                i++;
                continue;
            }
            if ((c == '+' || c == '-') && i > start && (src.charAt(i - 1) == 'e' || src.charAt(i - 1) == 'E')) {
                i++;
                continue;
            }
            break;
        }
        return i;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$' || c >= 0x80;
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c >= 0x80;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean keywordAllowsRegex(String word) {
        switch (word) {
            case "return":
            case "throw":
            case "case":
            case "delete":
            case "void":
            case "typeof":
            case "instanceof":
            case "in":
            case "of":
            case "new":
            case "do":
            case "else":
            case "yield":
            case "await":
                return true;
            default:
                return false;
        }
    }

    private static boolean canStartRegex(int token) {
        return token == TOK_START || token == TOK_PUNCT || token == TOK_KEYWORD;
    }

    private static int punctuatorToken(char c) {
        switch (c) {
            case '(':
            case '[':
            case '{':
            case ',':
            case ';':
            case ':':
            case '?':
            case '=':
            case '+':
            case '-':
            case '*':
            case '%':
            case '&':
            case '|':
            case '^':
            case '!':
            case '~':
            case '<':
            case '>':
                return TOK_PUNCT;
            default:
                return TOK_VALUE;
        }
    }

    // ---- 旧版 JCEF 资源拦截 ----

    static final class LegacyRequestHandler extends CefRequestHandlerAdapter {

        private final Object cacheLock = new Object();
        /** 访问顺序的 LRU 缓存，按条目数与总字节数双重淘汰，避免长期使用后内存无限增长 */
        private final LinkedHashMap<String, byte[]> cache = new LinkedHashMap<>(16, 0.75f, true);
        private long cacheBytes;
        private volatile String origin;
        private volatile long epoch;

        void setServerUrl(String url) {
            invalidateCache();
            if (url == null || url.isEmpty()) {
                origin = null;
                return;
            }
            try {
                URI uri = URI.create(url);
                String scheme = uri.getScheme();
                String authority = uri.getRawAuthority();
                origin = scheme == null || authority == null ? null : scheme + "://" + authority;
            } catch (Exception e) {
                origin = null;
            }
        }

        void clear() {
            invalidateCache();
            origin = null;
        }

        private void invalidateCache() {
            synchronized (cacheLock) {
                // 换服务器/清空后，还在下载中的旧请求据此放弃回写与继续
                epoch++;
                cache.clear();
                cacheBytes = 0;
            }
        }

        private byte[] cacheGet(String url) {
            synchronized (cacheLock) {
                return cache.get(url);
            }
        }

        private void cachePut(String url, byte[] data) {
            if (data == null || data.length > MAX_CACHE_BYTES) {
                return;
            }
            synchronized (cacheLock) {
                byte[] previous = cache.put(url, data);
                if (previous != null) {
                    cacheBytes -= previous.length;
                }
                cacheBytes += data.length;
                Iterator<Map.Entry<String, byte[]>> iterator = cache.entrySet().iterator();
                while ((cache.size() > MAX_CACHE_ENTRIES || cacheBytes > MAX_CACHE_BYTES) && iterator.hasNext()) {
                    Map.Entry<String, byte[]> eldest = iterator.next();
                    cacheBytes -= eldest.getValue().length;
                    iterator.remove();
                }
            }
        }

        @Override
        public CefResourceRequestHandler getResourceRequestHandler(CefBrowser browser, CefFrame frame,
                                                                   CefRequest request, boolean isNavigation,
                                                                   boolean isDownload, String requestInitiator,
                                                                   BoolRef disableDefaultHandling) {
            if (request == null) {
                return null;
            }
            CefRequest.ResourceType resourceType = null;
            try {
                resourceType = request.getResourceType();
            } catch (Throwable ignore) {
            }
            String url = request.getURL();
            if (!isScriptRequest(url, resourceType == CefRequest.ResourceType.RT_SCRIPT)) {
                return null;
            }
            return new CefResourceRequestHandlerAdapter() {
                @Override
                public CefResourceHandler getResourceHandler(CefBrowser b, CefFrame f, CefRequest req) {
                    if (req == null) {
                        return null;
                    }
                    String url;
                    String cookie;
                    try {
                        url = req.getURL();
                        cookie = req.getHeaderByName("Cookie");
                    } catch (RuntimeException e) {
                        return null;
                    }
                    if (url == null || url.isEmpty()) {
                        return null;
                    }
                    return new AsyncBytesResourceHandler(LegacyRequestHandler.this, url, cookie, epoch);
                }
            };
        }

        private boolean isScriptRequest(String url, boolean scriptResource) {
            String base = origin;
            if (base == null || url == null || !url.startsWith(base + "/")) {
                return false;
            }
            int end = url.length();
            int query = url.indexOf('?');
            if (query >= 0) {
                end = Math.min(end, query);
            }
            int hash = url.indexOf('#');
            if (hash >= 0) {
                end = Math.min(end, hash);
            }
            String path = url.substring(0, end).toLowerCase(Locale.ROOT);
            if (path.endsWith(".js") || path.endsWith(".mjs")) {
                return true;
            }
            if (scriptResource) {
                return true;
            }
            // dsh 插件 combo 拼包 URL 形如 /plugins/??pkg1/client.js,pkg2/client.js&rev=...
            if (path.equals("/plugins/") || path.equals("/plugins")) {
                String rawQuery = query >= 0 ? url.substring(query) : "";
                return rawQuery.indexOf("client.js") >= 0 && rawQuery.indexOf(".map") < 0;
            }
            return false;
        }

        private byte[] loadTransformed(String url, String cookie, long expectedEpoch) throws IOException {
            byte[] cached = cacheGet(url);
            if (cached != null) {
                return cached;
            }
            HttpURLConnection connection = null;
            try {
                URL target = URI.create(url).toURL();
                String protocol = target.getProtocol();
                if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
                    return null;
                }
                connection = (HttpURLConnection) target.openConnection();
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(8000);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (cookie != null && !cookie.isEmpty()) {
                    connection.setRequestProperty("Cookie", cookie);
                }
                if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                    return null;
                }
                byte[] raw = readAll(connection.getInputStream(), MAX_SCRIPT_BYTES);
                byte[] transformed;
                try {
                    transformed = transformJs(raw);
                } catch (RuntimeException e) {
                    LOGGER.info("改写脚本失败，使用原始脚本: " + e.getMessage());
                    transformed = raw;
                }
                if (epoch != expectedEpoch) {
                    // 下载期间服务器已切换或缓存已清空，结果不再写入缓存
                    return null;
                }
                cachePut(url, transformed);
                return transformed;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    }

    /**
     * 异步资源处理器：下载与改写放到后台线程，processRequest 立即返回 true，
     * 完成后通过 CefCallback 继续；既不阻塞 CEF 的 IO 线程，也能感知请求取消与服务器切换
     */
    private static final class AsyncBytesResourceHandler extends CefResourceHandlerAdapter {

        private final LegacyRequestHandler owner;
        private final String url;
        private final String cookie;
        private final long epoch;
        private volatile byte[] content;
        private volatile boolean failed;
        private volatile boolean cancelled;
        private int offset;

        AsyncBytesResourceHandler(LegacyRequestHandler owner, String url, String cookie, long epoch) {
            this.owner = owner;
            this.url = url;
            this.cookie = cookie;
            this.epoch = epoch;
        }

        @Override
        public boolean processRequest(CefRequest request, CefCallback callback) {
            try {
                FETCH_EXECUTOR.execute(() -> fetch(callback));
            } catch (RuntimeException e) {
                failed = true;
                continueQuietly(callback);
            }
            return true;
        }

        private void fetch(CefCallback callback) {
            if (cancelled || owner.epoch != epoch) {
                cancelQuietly(callback);
                return;
            }
            try {
                byte[] data = owner.loadTransformed(url, cookie, epoch);
                if (cancelled || owner.epoch != epoch) {
                    cancelQuietly(callback);
                    return;
                }
                if (data == null) {
                    failed = true;
                } else {
                    content = data;
                }
                continueQuietly(callback);
            } catch (Exception e) {
                if (cancelled || owner.epoch != epoch) {
                    cancelQuietly(callback);
                    return;
                }
                LOGGER.info("旧版 JCEF 兼容改写失败: " + e.getMessage());
                failed = true;
                continueQuietly(callback);
            }
        }

        private static void continueQuietly(CefCallback callback) {
            try {
                callback.Continue();
            } catch (Throwable ignored) {
                // 请求已取消时忽略
            }
        }

        private static void cancelQuietly(CefCallback callback) {
            try {
                callback.cancel();
            } catch (Throwable ignored) {
                // 请求已取消时忽略
            }
        }

        @Override
        public void getResponseHeaders(CefResponse response, IntRef responseLength, StringRef redirectUrl) {
            byte[] current = content;
            if (failed || current == null) {
                response.setMimeType("application/javascript");
                response.setStatus(404);
                response.setStatusText("Not Found");
                response.setHeaderByName("Content-Type", "application/javascript; charset=utf-8", true);
                response.setHeaderByName("Cache-Control", "no-store", true);
                responseLength.set(0);
                return;
            }
            response.setMimeType("application/javascript");
            response.setStatus(200);
            response.setStatusText("OK");
            response.setHeaderByName("Content-Type", "application/javascript; charset=utf-8", true);
            response.setHeaderByName("Cache-Control", "no-store", true);
            responseLength.set(current.length);
        }

        @Override
        public boolean readResponse(byte[] dataOut, int bytesToRead, IntRef bytesRead, CefCallback callback) {
            byte[] current = content;
            if (current == null || offset >= current.length) {
                bytesRead.set(0);
                return false;
            }
            int length = Math.min(bytesToRead, current.length - offset);
            System.arraycopy(current, offset, dataOut, 0, length);
            offset += length;
            bytesRead.set(length);
            return true;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}
