package com.yohannzhang.aigit.dsh;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.StartupActivity;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.yohannzhang.aigit.config.PromptSettings;
import com.yohannzhang.aigit.ui.DshWebWindowFactory;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * IDE 打开工程后立即在后台准备 dsh 工具窗：进程预热与页面预加载并行执行，
 * 等用户点开工具窗时页面通常已经加载完成，不需要再等启动。
 */
public class DshWebWarmup implements StartupActivity.DumbAware {

    private static final Logger LOG = Logger.getInstance(DshWebWarmup.class);
    /** 每个 IDE 会话只预热一次，多项目时以第一个打开的工程为准 */
    private static final AtomicBoolean WARMED = new AtomicBoolean(false);
    /** 进程预热前的极短延迟，让 IDE 先把界面画出来 */
    private static final long DELAY_MS = 500L;

    @Override
    public void runActivity(@NotNull Project project) {
        String basePath = project.getBasePath();
        if (basePath == null || basePath.isBlank() || !WARMED.compareAndSet(false, true)) {
            return;
        }
        Path workingDir = Paths.get(basePath);
        // 1) 页面预加载：EDT 上尽快创建工具窗内容（不弹窗），JCEF 初始化在后台完成
        if (PromptSettings.getInstance().isPreloadWindow()) {
            ApplicationManager.getApplication().invokeLater(() -> preloadToolWindow(project));
        }
        // 2) 进程预热：与页面加载并行，避免 node 冷启动时页面一直转圈
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                Thread.sleep(DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            LOG.info("开始预热 dsh web: " + basePath);
            try {
                DshWebServer server = DshWebSession.acquire(workingDir);
                // 没有窗口在用，按空闲超时回收，避免常驻
                DshWebSession.release(workingDir, server);
            } catch (Exception e) {
                LOG.info("dsh web 预热失败: " + e.getMessage());
            }
        });
    }

    /**
     * 提前调用工具窗工厂创建内容（不弹出窗口），让 JCEF 在后台把 dsh 页面加载完。
     * 仅当用户在设置里开启预加载时才会走到这里。
     */
    private void preloadToolWindow(@NotNull Project project) {
        if (project.isDisposed()) {
            return;
        }
        try {
            ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                    .getToolWindow(DshWebWindowFactory.TOOL_WINDOW_ID);
            if (toolWindow == null || toolWindow.getContentManager().getContentCount() > 0) {
                return;
            }
            new DshWebWindowFactory().createToolWindowContent(project, toolWindow);
            LOG.info("已提前创建 dsh Web 工具窗内容");
        } catch (Exception e) {
            LOG.info("提前创建 dsh Web 工具窗失败: " + e.getMessage());
        }
    }
}
