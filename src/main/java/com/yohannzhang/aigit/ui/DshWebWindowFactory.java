package com.yohannzhang.aigit.ui;

import com.intellij.ide.ui.LafManagerListener;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationInfo;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefClient;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.UIUtil;
import com.yohannzhang.aigit.dsh.DshRuntime;
import com.yohannzhang.aigit.dsh.DshWebServer;
import com.yohannzhang.aigit.dsh.DshWebSession;
import org.cef.CefSettings;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.handler.CefDisplayHandler;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefLoadHandler;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefRequestHandler;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具窗口：直接加载 dsh 自带的 Web UI（`dsh --profile web`），
 * 前端、模型与接口地址全部复用 dsh 自己的配置，插件不再维护第二套设置。
 */
public class DshWebWindowFactory implements ToolWindowFactory {

    private static final Logger LOGGER = Logger.getInstance(DshWebWindowFactory.class);

    /** 与 plugin.xml 中 toolWindow 的 id 保持一致，供启动预热时提前创建内容 */
    public static final String TOOL_WINDOW_ID = "DSHWebChat";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        if (toolWindow.getContentManager().getContentCount() > 0) {
            return;
        }
        toolWindow.setStripeTitle("DSH Pilot");
        JComponent panel;
        try {
            panel = new DshWebPanel(project);
        } catch (Throwable t) {
            // IDE 缺少 JCEF 相关类时在构造阶段抛 NoClassDefFoundError，退回纯 Swing 提示页
            LOGGER.warn("初始化 dsh Web 面板失败", t);
            panel = new FallbackPanel(t);
        }
        Content content = toolWindow.getContentManager().getFactory().createContent(panel, "", false);
        content.setDisposer((Disposable) panel);
        toolWindow.getContentManager().addContent(content);
    }

    /**
     * 纯 Swing 兜底页：不引用任何 JCEF 类，保证 IDE 缺少 JCEF 组件时仍能显示说明
     */
    private static final class FallbackPanel extends JPanel implements Disposable {
        private FallbackPanel(Throwable error) {
            super(new BorderLayout());
            setBackground(UIUtil.getPanelBackground());
            JTextArea area = new JTextArea();
            area.setEditable(false);
            area.setOpaque(false);
            area.setLineWrap(true);
            area.setWrapStyleWord(true);
            area.setBorder(new EmptyBorder(24, 24, 24, 24));
            area.setForeground(UIUtil.getContextHelpForeground());
            area.setFont(UIUtil.getLabelFont().deriveFont(Font.PLAIN));
            area.setText("dsh Web 窗口无法加载\n\n"
                    + "当前 IDE 缺少 JCEF 内嵌浏览器组件或组件加载失败：\n" + error);
            add(area, BorderLayout.CENTER);
        }

        @Override
        public void dispose() {
        }
    }

    private static final class DshWebPanel extends JPanel implements Disposable {

        private static final String CARD_BROWSER = "browser";
        private static final String CARD_SWING = "swing";
        private static final int SLOW_START_HINT_MS = 8_000;
        private static final int PAGE_LOAD_TIMEOUT_MS = 30_000;

        private final Project project;
        private final CardLayout centerLayout;
        private final JPanel centerPanel;
        private final JPanel actionsPanel;
        private final JButton retryButton;
        private final JButton copyButton;
        private final AtomicInteger startGeneration = new AtomicInteger();
        private final Object serverLock = new Object();
        private final List<String> consoleErrors = Collections.synchronizedList(new ArrayList<>());
        private volatile DshWebServer activeServer;
        private volatile JBCefBrowser browser;
        private volatile JBCefClient cefClient;
        private volatile CefLoadHandler loadHandler;
        private volatile CefDisplayHandler displayHandler;
        private volatile CefRequestHandler requestHandler;
        private volatile JcefLegacyCompat.LegacyRequestHandler compatHandler;
        private volatile boolean disposed;
        private volatile boolean webLoaded;
        private volatile boolean loadCompleted;
        private volatile boolean showingSwingPage;
        private volatile String currentDetail = "";
        private volatile boolean currentError;
        private volatile String lastDiagnostics = "";
        private volatile String lastExecutable;
        private volatile Timer slowStartTimer;
        private volatile Timer loadWatchdog;
        private JPanel swingPage;
        private JLabel swingTitleLabel;
        private JLabel swingDetailLabel;

        private DshWebPanel(Project project) {
            super(new BorderLayout());
            this.project = project;

            centerLayout = new CardLayout();
            centerPanel = new JPanel(centerLayout);
            centerPanel.setBackground(UIUtil.getPanelBackground());
            add(centerPanel, BorderLayout.CENTER);

            retryButton = new JButton("重试启动");
            retryButton.addActionListener(e -> retryStart());
            copyButton = new JButton("复制诊断信息");
            copyButton.addActionListener(e -> copyDiagnostics());
            actionsPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 8));
            actionsPanel.setOpaque(false);
            actionsPanel.add(retryButton);
            actionsPanel.add(copyButton);
            actionsPanel.setVisible(false);
            add(actionsPanel, BorderLayout.SOUTH);

            setBackground(UIUtil.getPanelBackground());
            ApplicationManager.getApplication().getMessageBus().connect(this).subscribe(
                    LafManagerListener.TOPIC,
                    (LafManagerListener) source -> ApplicationManager.getApplication()
                            .invokeLater(this::refreshPageTheme));

            if (!jcefSupported()) {
                String detail = jcefUnsupportedMessage();
                lastDiagnostics = buildDiagnostics(detail, null);
                showSwingPage("dsh Web 无法加载", detail, true, true);
                return;
            }

            // 先起 dsh 后台进程，让进程冷启动与 JCEF 初始化并行
            startServer();
            if (!initBrowser()) {
                closeServer();
                lastDiagnostics = buildDiagnostics(currentDetail, lastExecutable);
                showSwingPage("JCEF 初始化失败", currentDetail, true, true);
                return;
            }
            try {
                beginLoading("首次启动需要准备 profile，请稍候");
            } catch (RuntimeException | LinkageError e) {
                LOGGER.warn("加载占位页失败", e);
                closeServer();
                lastDiagnostics = buildDiagnostics("加载占位页失败: " + e, lastExecutable);
                showSwingPage("JCEF 初始化失败", "加载占位页失败: " + e, true, true);
            }
        }

        private static boolean jcefSupported() {
            try {
                return JBCefApp.isSupported();
            } catch (Throwable t) {
                LOGGER.warn("检查 JCEF 支持失败", t);
                return false;
            }
        }

        private static String jcefUnsupportedMessage() {
            return "当前 IDE 未启用或无法初始化 JCEF 内嵌浏览器，dsh Web 窗口无法显示。\n"
                    + "请确认使用 JetBrains Runtime，并在 Registry 中启用 ide.browser.jcef.enabled；"
                    + "也可以升级 IDE 后重试。";
        }

        private boolean initBrowser() {
            try {
                JBCefClient client = JBCefApp.getInstance().createClient();
                cefClient = client;
                JBCefBrowser created = new JBCefBrowser(client, "about:blank");
                browser = created;
                CefLoadHandler handler = new CefLoadHandlerAdapter() {
                    @Override
                    public void onLoadEnd(CefBrowser cefBrowser, CefFrame frame, int httpStatusCode) {
                        if (disposed || !webLoaded || (frame != null && !frame.isMain())) {
                            return;
                        }
                        String frameUrl = null;
                        try {
                            frameUrl = frame == null ? null : frame.getURL();
                        } catch (Throwable ignored) {
                            // 取不到 URL 时按正常加载完成处理
                        }
                        // 忽略浏览器创建时的 about:blank / 内部错误页等非 HTTP 加载，
                        // 避免提前撤掉加载看门狗
                        if (frameUrl != null && !frameUrl.startsWith("http://") && !frameUrl.startsWith("https://")) {
                            return;
                        }
                        final int generation = startGeneration.get();
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (disposed || generation != startGeneration.get() || !webLoaded) {
                                return;
                            }
                            loadCompleted = true;
                            stopLoadWatchdog();
                            injectAutoSelect();
                        });
                    }

                    @Override
                    public void onLoadError(CefBrowser cefBrowser, CefFrame frame, ErrorCode errorCode,
                                            String errorText, String failedUrl) {
                        if (disposed || !webLoaded || (frame != null && !frame.isMain())) {
                            return;
                        }
                        if (errorCode == ErrorCode.ERR_ABORTED) {
                            return;
                        }
                        final String message = "页面加载失败（" + errorCode + "）：" + errorText;
                        LOGGER.warn("[dsh web] " + message);
                        final int generation = startGeneration.get();
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (disposed || generation != startGeneration.get() || !webLoaded) {
                                return;
                            }
                            lastDiagnostics = buildDiagnostics(message, lastExecutable);
                            showSwingPage("dsh Web 页面加载失败", message, true, true);
                        });
                    }
                };
                loadHandler = handler;
                created.getJBCefClient().addLoadHandler(handler, created.getCefBrowser());

                CefDisplayHandler display = new CefDisplayHandlerAdapter() {
                    @Override
                    public boolean onConsoleMessage(CefBrowser cefBrowser, CefSettings.LogSeverity level,
                                                    String message, String source, int line) {
                        if (level == CefSettings.LogSeverity.LOGSEVERITY_ERROR
                                || level == CefSettings.LogSeverity.LOGSEVERITY_FATAL) {
                            String text = message + " (" + source + ":" + line + ")";
                            LOGGER.warn("[dsh web console] " + sanitize(text));
                            recordConsoleError(text);
                        }
                        return false;
                    }
                };
                displayHandler = display;
                created.getJBCefClient().addDisplayHandler(display, created.getCefBrowser());

                // IDE 整体主题切换后，把新配色重新同步给 dsh 页面
                // 通过消息总线订阅，避免依赖某些 IDE 版本才有的 addLafManagerListener 重载；
                // 订阅失败只影响主题跟随，不能让浏览器初始化被判为失败
                try {
                    ApplicationManager.getApplication().getMessageBus().connect(this)
                            .subscribe(LafManagerListener.TOPIC, source ->
                                    ApplicationManager.getApplication().invokeLater(() -> {
                                        if (!disposed) {
                                            applyTheme();
                                        }
                                    }));
                } catch (RuntimeException | LinkageError e) {
                    LOGGER.info("订阅 IDE 主题切换事件失败，主题仅在加载时同步: " + e.getMessage());
                }

                // 只有旧内核（Chromium < 94）才装资源拦截：需要改写脚本语法并给主文档补
                // Iterator 等新 API。新版 JCEF 完全不做拦截，主文档交给浏览器自己加载，
                // 否则 dsh 前端的 WebSocket 会一直卡在“重新连接中”。
                if (JcefLegacyCompat.needsLegacySupport()) {
                    JcefLegacyCompat.LegacyRequestHandler compat =
                            new JcefLegacyCompat.LegacyRequestHandler(true);
                    compatHandler = compat;
                    requestHandler = compat;
                    created.getJBCefClient().addRequestHandler(compat, created.getCefBrowser());
                    LOGGER.info("检测到旧版 JCEF（Chromium " + JcefLegacyCompat.chromiumVersionText()
                            + "），启用 dsh Web 前端兼容模式");
                }

                Component browserComponent = created.getComponent();
                if (browserComponent instanceof JComponent) {
                    browserComponent.setBackground(UIUtil.getPanelBackground());
                }
                centerPanel.add(browserComponent, CARD_BROWSER);
                centerPanel.revalidate();
                centerPanel.repaint();
                return true;
            } catch (RuntimeException | LinkageError e) {
                disposeBrowser();
                LOGGER.warn("JCEF 初始化失败", e);
                currentDetail = "当前 IDE 的 JCEF（内嵌浏览器）初始化失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                return false;
            }
        }

        private void injectAutoSelect() {
            JBCefBrowser current = browser;
            String script = themeScript(!JBColor.isBright()) + PREVIEW_FLASH_MASK_SCRIPT
                    + V4_FORMAT_HINT_SCRIPT + autoSelectScript();
            if (current == null || current.getCefBrowser() == null || script.isEmpty()) {
                return;
            }
            try {
                current.getCefBrowser().executeJavaScript(script, "about:blank", 0);
            } catch (Exception e) {
                LOGGER.info("注入自动选工作区脚本失败: " + e.getMessage());
            }
        }

        /**
         * IDE 主题切换后重新同步配色
         */
        private void applyTheme() {
            JBCefBrowser current = browser;
            if (current == null || current.getCefBrowser() == null) {
                return;
            }
            try {
                current.getCefBrowser().executeJavaScript(themeScript(!JBColor.isBright()), "about:blank", 0);
            } catch (Exception e) {
                LOGGER.info("同步 dsh 主题失败: " + e.getMessage());
            }
        }

        /**
         * 让 dsh Web 的深浅色跟随 IDE：dsh 用 body[data-ds-dark-theme] 选择调色板，
         * 这里改写该属性与根节点 color-scheme，并在前端重渲染后自动恢复。
         */
        private static String themeScript(boolean dark) {
            return "(function(){"
                    + "var dark=" + dark + ";"
                    + "var html=document.documentElement;"
                    + "function apply(){try{"
                    + "var want=dark?'dark':'light';"
                    + "if(html.style.colorScheme!==want)html.style.colorScheme=want;"
                    + "var b=document.body;if(!b)return;"
                    + "var has=b.hasAttribute('data-ds-dark-theme');"
                    + "if(dark&&!has)b.setAttribute('data-ds-dark-theme','');"
                    + "else if(!dark&&has)b.removeAttribute('data-ds-dark-theme');"
                    + "}catch(e){}}"
                    + "apply();"
                    + "if(window.__dshThemeObserver)window.__dshThemeObserver.disconnect();"
                    + "var obs=new MutationObserver(function(){apply();});"
                    + "obs.observe(html,{attributes:true,attributeFilter:['style']});"
                    + "if(document.body)obs.observe(document.body,{attributes:true,attributeFilter:['data-ds-dark-theme']});"
                    + "window.__dshThemeObserver=obs;"
                    + "})();";
        }

        /**
         * 旧会话的消息格式与当前 dsh 的 v4 校验不兼容时会报
         * “format v4 message requires a producer-owned source kind”，
         * 该会话已无法继续追加内容。这里检测到该错误就在页面底部提示新建会话，
         * 不改变 dsh 自身行为，用户可关闭提示。
         */
        private static final String V4_FORMAT_HINT_SCRIPT = "(function(){"
                + "if(window.__dshV4Hint)return;window.__dshV4Hint=true;"
                + "var KEY='producer-owned source kind';"
                + "function show(){"
                + "if(window.__dshV4Dismissed)return;"
                + "if(document.querySelector('[data-dsh-v4-hint]'))return;"
                + "var body=document.body;if(!body)return;"
                + "if((body.innerText||'').indexOf(KEY)<0)return;"
                + "var bar=document.createElement('div');"
                + "bar.setAttribute('data-dsh-v4-hint','');"
                + "bar.style.cssText='position:fixed;left:50%;transform:translateX(-50%);bottom:96px;"
                + "z-index:2147483000;max-width:520px;padding:10px 14px;border-radius:8px;"
                + "font:13px/1.6 -apple-system,BlinkMacSystemFont,\"Segoe UI\",sans-serif;"
                + "background:rgba(255,193,7,.16);border:1px solid rgba(255,193,7,.55);"
                + "box-shadow:0 4px 16px rgba(0,0,0,.12)';"
                + "bar.innerHTML='该会话的消息格式与当前 dsh 不兼容，已无法继续追加内容。请新建会话后重试。"
                + "<span style=\"margin-left:12px;cursor:pointer;text-decoration:underline\" data-dsh-v4-close>知道了</span>';"
                + "bar.querySelector('[data-dsh-v4-close]').onclick=function(){"
                + "window.__dshV4Dismissed=true;bar.remove();};"
                + "body.appendChild(bar);}"
                + "setInterval(show,1500);})();";

        /**
         * 切工程后 dsh 前端恢复预览面板时，文件内容还没到，会先渲染
         * “Preview is not available for this file type yet.” 再切换成真实内容。
         * 这里短暂隐藏该空状态，等预览真正加载出来或超时后再恢复，
         * 避免每次切工程都闪一下不可用提示。
         */
        private static final String PREVIEW_FLASH_MASK_SCRIPT = "(function(){"
                + "if(window.__dshPreviewMask)return;window.__dshPreviewMask=true;"
                + "var style=document.createElement('style');"
                + "style.textContent='[data-textpreview-unsupported]{visibility:hidden!important}';"
                + "(document.head||document.documentElement).appendChild(style);"
                + "var seen=false,ticks=0;"
                + "var timer=setInterval(function(){"
                + "ticks++;"
                + "var el=document.querySelector('[data-textpreview-unsupported]');"
                + "if(el)seen=true;"
                // 空状态出现过又消失，说明预览已就绪，立即撤掉隐藏规则
                + "if((seen&&!el)||ticks>40){clearInterval(timer);style.remove();}"
                + "},250);})();";

        /**
         * 注入脚本：页面停在「选择一个工作区」时，自动点开同名工作区条目。
         * 纯 DOM 操作：先看顶部「选择工作区」按钮当前指向哪个工作区，
         * 不是当前工程就展开菜单并点选同名条目，找不到就什么都不做，不影响手动选择。
         */
        private String autoSelectScript() {
            String basePath = project.getBasePath();
            if (basePath == null || basePath.isBlank()) {
                return "";
            }
            java.nio.file.Path root = Paths.get(basePath);
            java.nio.file.Path name = root.getFileName();
            String title = name == null ? basePath : name.toString();
            return "(function(){"
                    + "if(window.__dshAutoWorkspace)return;window.__dshAutoWorkspace=true;"
                    + "var title=" + new com.google.gson.JsonPrimitive(title) + ";"
                    + "var ticks=0,clickedAt=0;"
                    + "function switcher(){"
                    + "var nodes=document.querySelectorAll('[aria-label]');"
                    + "for(var i=0;i<nodes.length;i++){"
                    + "var l=(nodes[i].getAttribute('aria-label')||'').trim().toLowerCase();"
                    + "if(l==='选择工作区'||l==='select workspace'||l==='switch workspace')return nodes[i];}"
                    + "return null;}"
                    + "function isTargetOpen(){"
                    + "var b=switcher();"
                    + "if(!b)return null;"
                    + "var t=(b.textContent||'').trim();"
                    + "return t.indexOf(title)>=0;}"
                    + "function step(){"
                    + "if(ticks++>75){clearInterval(timer);return;}"
                    + "var open=isTargetOpen();"
                    + "if(open===null)return;"
                    + "if(open){clearInterval(timer);return;}"
                    + "var items=document.querySelectorAll('[role=\"menuitem\"]');"
                    + "for(var i=0;i<items.length;i++){"
                    + "if((items[i].textContent||'').trim()===title){items[i].click();return;}}"
                    // 菜单还没展开就点开切换器，2 秒内不重复点击，避免反复开关
                    + "var now=Date.now();"
                    + "if(now-clickedAt>2000){clickedAt=now;var b=switcher();if(b)b.click();}"
                    + "}"
                    + "var timer=setInterval(step,400);"
                    + "step();"
                    + "})();";
        }

        private void retryStart() {
            if (disposed) {
                return;
            }
            DshRuntime.resetCache();
            lastDiagnostics = "";
            consoleErrors.clear();
            closeServer();

            if (browser == null) {
                showSwingPage("正在启动 dsh Web…", "正在重新检测 JCEF 并启动，请稍候", false, false);
                if (!jcefSupported()) {
                    String detail = jcefUnsupportedMessage();
                    lastDiagnostics = buildDiagnostics(detail, null);
                    showSwingPage("dsh Web 无法加载", detail, true, true);
                    return;
                }
                if (!initBrowser()) {
                    lastDiagnostics = buildDiagnostics(currentDetail, lastExecutable);
                    showSwingPage("JCEF 初始化失败", currentDetail, true, true);
                    return;
                }
            }
            startServer();
            beginLoading("正在重新检测 dsh 并启动，请稍候");
        }

        private void beginLoading(String detail) {
            showSwingPage("正在启动 dsh Web…", detail, false, false);
            startSlowStartHint(startGeneration.get());
        }

        /**
         * 起 dsh web 并把带 token 的地址交给 JCEF
         */
        private void startServer() {
            if (disposed) {
                return;
            }
            final int generation = startGeneration.incrementAndGet();
            final Path workingDir = workingDir();
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                String executable = null;
                try {
                    executable = DshRuntime.executable();
                    lastExecutable = executable;
                    if (executable == null || executable.isBlank()) {
                        throw new IllegalStateException(DshRuntime.notFoundMessage());
                    }
                    if (isStale(generation)) {
                        return;
                    }
                    // 真正打开工具窗时才把工程目录写进 dsh 工作区，避免后台启动改写用户配置
                    DshWebServer.prepareWorkspace(workingDir);
                    if (isStale(generation)) {
                        return;
                    }
                    DshWebServer started = DshWebSession.acquire(workingDir);
                    boolean accepted;
                    synchronized (serverLock) {
                        accepted = !disposed && generation == startGeneration.get();
                        if (accepted) {
                            activeServer = started;
                        }
                    }
                    if (!accepted) {
                        // 启动期间窗口已关闭或重试启动：归还进程，无人使用时由空闲超时回收
                        DshWebSession.release(workingDir, started);
                        return;
                    }
                    String url = started.getUrl();
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (isStale(generation)) {
                            return;
                        }
                        try {
                            JBCefBrowser current = browser;
                            if (current == null) {
                                throw new IllegalStateException("JCEF 浏览器未初始化");
                            }
                            JcefLegacyCompat.LegacyRequestHandler compat = compatHandler;
                            if (compat != null) {
                                compat.setServerUrl(url);
                            }
                            showBrowserPage();
                            webLoaded = true;
                            loadCompleted = false;
                            actionsPanel.setVisible(false);
                            startLoadWatchdog(generation);
                            current.loadURL(url);
                        } catch (RuntimeException | LinkageError e) {
                            LOGGER.warn("加载 dsh Web 页面失败", e);
                            String message = e.getMessage() == null ? e.toString() : e.getMessage();
                            lastDiagnostics = buildDiagnostics(message, lastExecutable);
                            showSwingPage("dsh Web 页面加载失败", message, true, true);
                        }
                    });
                } catch (Throwable t) {
                    if (isStale(generation)) {
                        return;
                    }
                    LOGGER.warn("dsh web 启动失败", t);
                    String message = t.getMessage() == null ? t.toString() : t.getMessage();
                    lastDiagnostics = buildDiagnostics(message, executable);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (isStale(generation)) {
                            return;
                        }
                        showSwingPage("dsh Web 启动失败", message, true, true);
                    });
                }
            });
        }

        private boolean isStale(int generation) {
            return disposed || generation != startGeneration.get();
        }

        private void showBrowserPage() {
            stopSlowStartHint();
            showingSwingPage = false;
            centerLayout.show(centerPanel, CARD_BROWSER);
            centerPanel.revalidate();
            centerPanel.repaint();
        }

        private void showSwingPage(String title, String detail, boolean error, boolean showActions) {
            stopSlowStartHint();
            stopLoadWatchdog();
            currentDetail = detail == null ? "" : detail;
            currentError = error;
            webLoaded = false;
            loadCompleted = false;
            actionsPanel.setVisible(showActions);
            if (swingPage == null) {
                swingPage = buildSwingPage();
            }
            if (swingPage.getParent() != centerPanel) {
                centerPanel.add(swingPage, CARD_SWING);
            }
            swingTitleLabel.setText(title);
            String display = currentDetail;
            if (display.length() > 2000) {
                display = display.substring(0, 2000) + "…";
            }
            swingDetailLabel.setText(toCenteredHtml(display));
            applySwingTheme();
            showingSwingPage = true;
            centerLayout.show(centerPanel, CARD_SWING);
            centerPanel.revalidate();
            centerPanel.repaint();
        }

        private static String toCenteredHtml(String text) {
            List<String> lines = new ArrayList<>();
            String normalized = text == null ? "" : text;
            for (String rawLine : normalized.split("\n", -1)) {
                if (rawLine.isEmpty()) {
                    lines.add("");
                    continue;
                }
                int start = 0;
                while (start < rawLine.length()) {
                    int end = Math.min(rawLine.length(), start + 42);
                    lines.add(rawLine.substring(start, end));
                    start = end;
                }
            }
            boolean truncated = false;
            if (lines.size() > 16) {
                lines = new ArrayList<>(lines.subList(0, 16));
                truncated = true;
            }
            StringBuilder html = new StringBuilder("<html><center>");
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) {
                    html.append("<br>");
                }
                html.append(escapeHtml(lines.get(i)));
            }
            if (truncated) {
                if (!lines.isEmpty()) {
                    html.append("<br>");
                }
                html.append("…");
            }
            html.append("</center></html>");
            return html.toString();
        }

        private static String escapeHtml(String value) {
            StringBuilder out = new StringBuilder(value.length());
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '&':
                        out.append("&amp;");
                        break;
                    case '<':
                        out.append("&lt;");
                        break;
                    case '>':
                        out.append("&gt;");
                        break;
                    case '"':
                        out.append("&quot;");
                        break;
                    default:
                        out.append(c);
                        break;
                }
            }
            return out.toString();
        }

        private void startSlowStartHint(int generation) {
            stopSlowStartHint();
            Timer timer = new Timer(SLOW_START_HINT_MS, e -> {
                slowStartTimer = null;
                if (disposed || generation != startGeneration.get() || webLoaded || !showingSwingPage) {
                    return;
                }
                actionsPanel.setVisible(true);
                if (swingDetailLabel != null) {
                    String text = currentDetail + "\n\n启动时间较长，可以继续等待，或点击下方“重试启动”。";
                    swingDetailLabel.setText(toCenteredHtml(text));
                }
                if (swingPage != null) {
                    swingPage.revalidate();
                    swingPage.repaint();
                }
            });
            timer.setRepeats(false);
            slowStartTimer = timer;
            timer.start();
        }

        private void stopSlowStartHint() {
            Timer timer = slowStartTimer;
            slowStartTimer = null;
            if (timer != null) {
                timer.stop();
            }
        }

        private void startLoadWatchdog(int generation) {
            stopLoadWatchdog();
            Timer timer = new Timer(PAGE_LOAD_TIMEOUT_MS, e -> {
                loadWatchdog = null;
                if (disposed || generation != startGeneration.get() || !webLoaded || loadCompleted) {
                    return;
                }
                String message = "dsh Web 进程已启动，但页面在 " + (PAGE_LOAD_TIMEOUT_MS / 1000)
                        + " 秒内未加载完成，可能是本地端口无法访问或 JCEF 渲染异常。";
                LOGGER.warn("[dsh web] " + message);
                lastDiagnostics = buildDiagnostics(message, lastExecutable);
                showSwingPage("dsh Web 页面加载超时", message, true, true);
            });
            timer.setRepeats(false);
            loadWatchdog = timer;
            timer.start();
        }

        private void stopLoadWatchdog() {
            Timer timer = loadWatchdog;
            loadWatchdog = null;
            if (timer != null) {
                timer.stop();
            }
        }

        private JPanel buildSwingPage() {
            JPanel pagePanel = new JPanel(new GridBagLayout());
            pagePanel.setBorder(new EmptyBorder(24, 24, 24, 24));
            JPanel box = new JPanel();
            box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
            box.setOpaque(false);
            swingTitleLabel = new JLabel("", SwingConstants.CENTER);
            swingTitleLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
            swingDetailLabel = new JLabel("", SwingConstants.CENTER);
            swingDetailLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
            box.add(swingTitleLabel);
            box.add(Box.createVerticalStrut(10));
            box.add(swingDetailLabel);
            pagePanel.add(box);
            return pagePanel;
        }

        private void applySwingTheme() {
            if (swingPage == null || swingTitleLabel == null || swingDetailLabel == null) {
                return;
            }
            Color background = UIUtil.getPanelBackground();
            Color muted = UIUtil.getContextHelpForeground();
            Color accent = currentError
                    ? JBColor.namedColor("Notification.errorForeground", new Color(0xC7222D))
                    : JBColor.namedColor("Link.activeForeground", new Color(0x2470B3));
            Font font = UIUtil.getLabelFont();
            int fontSize = Math.max(12, font.getSize());
            swingPage.setBackground(background);
            swingTitleLabel.setFont(font.deriveFont(Font.BOLD, fontSize + 1f));
            swingTitleLabel.setForeground(accent);
            swingDetailLabel.setFont(font.deriveFont((float) Math.max(12, fontSize - 1)));
            swingDetailLabel.setForeground(muted);
            swingDetailLabel.setBackground(background);
            swingDetailLabel.setOpaque(false);
        }

        /**
         * 主题切换时刷新占位页/错误页，已加载的 dsh Web 页面保持不动
         */
        private void refreshPageTheme() {
            if (disposed) {
                return;
            }
            Color background = UIUtil.getPanelBackground();
            setBackground(background);
            centerPanel.setBackground(background);
            JBCefBrowser current = browser;
            Component component = current == null ? null : current.getComponent();
            if (component != null) {
                component.setBackground(background);
            }
            if (showingSwingPage) {
                applySwingTheme();
            }
        }

        private void recordConsoleError(String message) {
            String clean = sanitize(message);
            if (clean.length() > 400) {
                clean = clean.substring(0, 400) + "…";
            }
            synchronized (consoleErrors) {
                consoleErrors.add(clean);
                while (consoleErrors.size() > 5) {
                    consoleErrors.remove(0);
                }
            }
        }

        private String recentConsoleErrors() {
            synchronized (consoleErrors) {
                if (consoleErrors.isEmpty()) {
                    return "";
                }
                StringBuilder sb = new StringBuilder();
                for (String error : consoleErrors) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append("- ").append(error);
                }
                return sb.toString();
            }
        }

        private void copyDiagnostics() {
            String text = lastDiagnostics;
            if (text == null || text.isBlank()) {
                text = buildDiagnostics(currentDetail, lastExecutable);
            }
            CopyPasteManager.getInstance().setContents(new StringSelection(text));
            Messages.showInfoMessage(project, "诊断信息已复制到剪贴板", "DSH Pilot");
        }

        private String buildDiagnostics(String message, String executable) {
            StringBuilder sb = new StringBuilder();
            sb.append("DSH Pilot 诊断信息\n");
            sb.append("操作系统: ").append(System.getProperty("os.name", ""))
                    .append(' ').append(System.getProperty("os.version", "")).append('\n');
            try {
                ApplicationInfo info = ApplicationInfo.getInstance();
                sb.append("IDE: ").append(info.getFullVersion())
                        .append(" (").append(info.getBuild().asString()).append(")\n");
            } catch (Throwable ignored) {
                // 获取 IDE 版本失败不影响诊断
            }
            sb.append("JCEF Chromium: ").append(JcefLegacyCompat.chromiumVersionText()).append('\n');
            sb.append("前端兼容模式: ").append(JcefLegacyCompat.needsLegacySupport() ? "已启用" : "未启用").append('\n');
            sb.append("dsh 路径: ")
                    .append(executable == null || executable.isBlank() ? "未找到" : executable).append('\n');
            sb.append("用户目录: ").append(System.getProperty("user.home", "")).append('\n');
            Path dataHome = DshWebServer.lastHome();
            sb.append("dsh 数据目录: ").append(dataHome == null ? "(未启动)" : dataHome).append('\n');
            appendEnv(sb, "PATH");
            appendEnv(sb, "DSH_PATH");
            appendEnv(sb, "DSH_HOME");
            sb.append("错误信息: ").append(sanitize(message == null ? "" : message));
            String errors = recentConsoleErrors();
            if (!errors.isEmpty()) {
                sb.append("\n浏览器控制台错误:\n").append(errors);
            }
            return sb.toString();
        }

        private static void appendEnv(StringBuilder sb, String name) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                sb.append(name).append(": ").append(value.trim()).append('\n');
            }
        }

        private static String sanitize(String text) {
            if (text == null) {
                return "";
            }
            return text.replaceAll("(?i)([?&]token=)[^&\\s]+", "$1***");
        }

        /**
         * 立刻回收 dsh 进程：重试启动或 JCEF 不可用时使用；
         * 正常关闭窗口不杀进程，交给 session 空闲回收，下次打开可以秒进
         */
        private void closeServer() {
            synchronized (serverLock) {
                startGeneration.incrementAndGet();
                activeServer = null;
            }
            // invalidate 内部异步关闭进程，可在 EDT 直接调用
            DshWebSession.invalidate(workingDir());
        }

        private Path workingDir() {
            String basePath = project.getBasePath();
            return basePath == null ? Paths.get(".") : Paths.get(basePath);
        }

        @Override
        public void dispose() {
            DshWebServer server;
            synchronized (serverLock) {
                disposed = true;
                startGeneration.incrementAndGet();
                server = activeServer;
                activeServer = null;
            }
            if (server != null) {
                // 保留 dsh 进程，下次打开工具窗直接复用
                DshWebSession.release(workingDir(), server);
            }
            stopSlowStartHint();
            stopLoadWatchdog();
            disposeBrowser();
        }

        /**
         * 释放 JCEF 资源：先摘掉自己挂的 handler，再销毁浏览器与自定义 client
         * （JBCefBrowser.dispose() 不会销毁非默认 client，不单独释放会泄漏原生回调）
         */
        private void disposeBrowser() {
            JBCefBrowser current = browser;
            JBCefClient client = cefClient;
            browser = null;
            cefClient = null;
            if (current != null) {
                CefBrowser cefBrowser = null;
                try {
                    cefBrowser = current.getCefBrowser();
                } catch (Throwable ignored) {
                    // 浏览器已销毁时忽略
                }
                if (cefBrowser != null) {
                    try {
                        removeHandlers(current.getJBCefClient(), cefBrowser);
                    } catch (Throwable ignored) {
                        // 浏览器已销毁时忽略
                    }
                }
                try {
                    current.dispose();
                } catch (Throwable t) {
                    LOGGER.info("释放 JCEF 浏览器失败: " + t.getMessage());
                }
            }
            if (client != null) {
                try {
                    if (!client.isDisposed()) {
                        client.dispose();
                    }
                } catch (Throwable t) {
                    LOGGER.info("释放 JCEF 客户端失败: " + t.getMessage());
                }
            }
            JcefLegacyCompat.LegacyRequestHandler compat = compatHandler;
            compatHandler = null;
            if (compat != null) {
                try {
                    compat.clear();
                } catch (Throwable ignored) {
                    // 清理兼容处理器失败不影响释放
                }
            }
        }

        private void removeHandlers(JBCefClient client, CefBrowser cefBrowser) {
            CefLoadHandler lh = loadHandler;
            loadHandler = null;
            if (lh != null) {
                try {
                    client.removeLoadHandler(lh, cefBrowser);
                } catch (Exception ignored) {
                    // 浏览器已销毁时忽略
                }
            }
            CefDisplayHandler dh = displayHandler;
            displayHandler = null;
            if (dh != null) {
                try {
                    client.removeDisplayHandler(dh, cefBrowser);
                } catch (Exception ignored) {
                    // 浏览器已销毁时忽略
                }
            }
            CefRequestHandler rh = requestHandler;
            requestHandler = null;
            if (rh != null) {
                try {
                    client.removeRequestHandler(rh, cefBrowser);
                } catch (Exception ignored) {
                    // 浏览器已销毁时忽略
                }
            }
        }
    }
}
