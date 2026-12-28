package com.yohannzhang.aigit.service;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.ui.CommitMessage;

import java.lang.ref.WeakReference;

/**
 * 每个工程一份的提交信息生成状态：状态按工程隔离，同一工程同时只允许一次生成。
 * 每次生成对应一个 {@link Generation} 令牌，收尾时只有令牌仍是当前任务才能写回结果，
 * 避免被取消或被新任务取代的旧任务回写、清空新任务的结果。
 */
public final class CommitMessageGenerationService implements Disposable {

    private Generation currentGeneration;

    public static CommitMessageGenerationService getInstance(Project project) {
        return project.getService(CommitMessageGenerationService.class);
    }

    public synchronized boolean isProcessing() {
        return currentGeneration != null;
    }

    /**
     * 占用当前工程的生成状态（在 EDT 上调用），返回本次任务的令牌
     */
    public synchronized Generation start(CommitMessage commitMessage, ActionButton button) {
        Generation generation = new Generation(commitMessage, safeText(commitMessage), button);
        currentGeneration = generation;
        return generation;
    }

    /**
     * 取走当前任务并清空状态（用户主动取消时使用），返回的任务由调用方负责取消和恢复界面
     */
    public synchronized Generation takeForCancel() {
        Generation generation = currentGeneration;
        currentGeneration = null;
        return generation;
    }

    /**
     * 后台任务收尾：只有仍是当前任务才清理状态并返回 true，界面更新由调用方在 EDT 上完成
     */
    public synchronized boolean finish(Generation generation) {
        if (generation == null || currentGeneration != generation) {
            return false;
        }
        currentGeneration = null;
        return true;
    }

    private static String safeText(CommitMessage commitMessage) {
        String text = commitMessage.getText();
        return text == null ? "" : text;
    }

    @Override
    public void dispose() {
        Generation generation;
        synchronized (this) {
            generation = currentGeneration;
            currentGeneration = null;
        }
        if (generation != null) {
            generation.cancel();
        }
    }

    public static final class Generation {
        private final CommitMessage commitMessage;
        private final String previousMessage;
        private final WeakReference<ActionButton> button;
        private volatile ProgressIndicator indicator;
        private volatile boolean cancelled;

        private Generation(CommitMessage commitMessage, String previousMessage, ActionButton button) {
            this.commitMessage = commitMessage;
            this.previousMessage = previousMessage;
            this.button = button == null ? null : new WeakReference<>(button);
        }

        public CommitMessage getCommitMessage() {
            return commitMessage;
        }

        /** 开始生成前的草稿，取消或失败时恢复 */
        public String getPreviousMessage() {
            return previousMessage;
        }

        public ProgressIndicator getIndicator() {
            return indicator;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public ActionButton getButton() {
            return button == null ? null : button.get();
        }

        /**
         * 后台任务启动时绑定进度条；若进度条到达前已被取消，则立即取消它
         */
        public void attachIndicator(ProgressIndicator indicator) {
            this.indicator = indicator;
            if (cancelled) {
                indicator.cancel();
            }
        }

        public void cancel() {
            cancelled = true;
            ProgressIndicator current = indicator;
            if (current != null) {
                current.cancel();
            }
        }
    }
}
