package com.yohannzhang.aigit.config;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.FormBuilder;
import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.dsh.DshRuntime;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.io.File;

/**
 * 设置页：配置提交信息提示词、输出语言与可选的 dsh 路径。
 * 模型与接口地址不在插件里配置，统一由本机 dsh 自己管理。
 */
public class PromptConfigurable implements Configurable {

    private final PromptSettings settings = PromptSettings.getInstance();

    private JPanel mainPanel;
    private JTextArea promptArea;
    private JComboBox<String> languageCombo;
    private JCheckBox projectFileCheck;
    private JCheckBox preloadCheck;
    private JTextField dshPathField;
    private JButton detectButton;
    private JBLabel detectStatus;

    @Nls(capitalization = Nls.Capitalization.Title)
    @Override
    public String getDisplayName() {
        return "DSH Pilot";
    }

    @Nullable
    @Override
    public JComponent createComponent() {
        promptArea = new JTextArea(settings.getPromptTemplate(), 18, 80);
        promptArea.setLineWrap(true);
        promptArea.setWrapStyleWord(true);
        JBScrollPane scroll = new JBScrollPane(promptArea);
        scroll.setPreferredSize(new Dimension(600, 320));

        languageCombo = new JComboBox<>(Constants.languages);
        languageCombo.setSelectedItem(settings.getLanguage());

        projectFileCheck = new JCheckBox("优先使用工程根目录的 " + Constants.PROJECT_PROMPT_FILE_NAME);
        projectFileCheck.setSelected(settings.isUseProjectFile());

        preloadCheck = new JCheckBox("后台预加载 dsh 窗口（点开秒开；关闭则改为点开时才加载）");
        preloadCheck.setSelected(settings.isPreloadWindow());

        JButton resetButton = new JButton("恢复默认提示词");
        resetButton.addActionListener(e -> promptArea.setText(PromptSettings.DEFAULT_TEMPLATE));

        dshPathField = new JTextField(settings.getDshPath(), 40);
        JButton browseButton = new JButton("浏览...");
        browseButton.addActionListener(e -> chooseDshPath());
        detectButton = new JButton("检测");
        detectButton.addActionListener(e -> runDetection());
        detectStatus = new JBLabel(" ");

        JPanel dshPathPanel = new JPanel(new BorderLayout(8, 0));
        dshPathPanel.add(dshPathField, BorderLayout.CENTER);
        JPanel dshButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        dshButtons.add(browseButton);
        dshButtons.add(detectButton);
        dshPathPanel.add(dshButtons, BorderLayout.EAST);

        mainPanel = FormBuilder.createFormBuilder()
                .addComponent(new JBLabel("<html><b>前置条件</b>：本插件不自带运行时，使用前必须在本机安装 "
                        + "<b>Node.js 24.22.3+</b>（或 26.13.1+）和 <b>dsh</b>，否则提交信息生成与对话窗口都不可用。<br>"
                        + "安装步骤：<br>"
                        + "1. 安装 Node.js：<b>nvm install 24</b>（或 <b>brew install node</b>）<br>"
                        + "2. 安装 dsh：<b>npm i -g @deepseek-ai/dsh</b><br>"
                        + "3. 验证：终端执行 <b>node -v</b> 与 <b>dsh --version</b> 均能正常输出版本<br>"
                        + "4. 在终端执行 <b>dsh</b> 完成模型与密钥配置（插件复用 dsh 的配置，不单独保存）</html>"))
                .addSeparator(12)
                .addLabeledComponent(new JBLabel("提示词模板:"), scroll, true)
                .addComponent(new JBLabel("<html>占位符：<b>{diff}</b> 为代码变更，<b>{language}</b> 为输出语言；"
                        + "模板里缺少占位符时会自动补齐。</html>"))
                .addLabeledComponent(new JBLabel("输出语言:"), languageCombo, false)
                .addComponent(projectFileCheck)
                .addComponent(resetButton)
                .addSeparator(12)
                .addLabeledComponent(new JBLabel("dsh 路径:"), dshPathPanel, true)
                .addComponent(preloadCheck)
                .addComponent(new JBLabel("<html>留空则自动探测；Windows 可填写 <b>dsh.cmd</b> 的完整路径，"
                        + "也可使用环境变量 <b>DSH_PATH</b>。</html>"))
                .addComponent(detectStatus)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        return mainPanel;
    }

    private void chooseDshPath() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("选择 dsh 可执行文件");
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        String current = dshPathField == null ? "" : dshPathField.getText().trim();
        File start = null;
        if (!current.isEmpty()) {
            File parent = new File(current).getParentFile();
            if (parent != null && parent.isDirectory()) {
                start = parent;
            }
        }
        if (start == null) {
            File home = new File(System.getProperty("user.home", "."));
            if (home.isDirectory()) {
                start = home;
            }
        }
        if (start != null) {
            chooser.setCurrentDirectory(start);
        }
        if (mainPanel != null && chooser.showOpenDialog(mainPanel) == JFileChooser.APPROVE_OPTION) {
            File selected = chooser.getSelectedFile();
            if (selected != null && dshPathField != null) {
                dshPathField.setText(selected.getAbsolutePath());
            }
        }
    }

    private void runDetection() {
        if (detectButton == null || detectStatus == null) {
            return;
        }
        String candidate = dshPathField == null ? "" : dshPathField.getText();
        detectButton.setEnabled(false);
        detectStatus.setText("正在检测...");
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            String result = DshRuntime.describeDetection(candidate);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (detectButton == null || detectStatus == null) {
                    return;
                }
                detectStatus.setText("<html>" + StringUtil.escapeXmlEntities(result).replace("\n", "<br>") + "</html>");
                detectButton.setEnabled(true);
            });
        });
    }

    @Override
    public boolean isModified() {
        if (promptArea == null) {
            return false;
        }
        return !promptArea.getText().equals(settings.getPromptTemplate())
                || !String.valueOf(languageCombo.getSelectedItem()).equals(settings.getLanguage())
                || projectFileCheck.isSelected() != settings.isUseProjectFile()
                || preloadCheck.isSelected() != settings.isPreloadWindow()
                || !dshPathField.getText().trim().equals(settings.getDshPath());
    }

    @Override
    public void apply() {
        if (promptArea == null) {
            return;
        }
        settings.setPromptTemplate(promptArea.getText());
        settings.setLanguage(String.valueOf(languageCombo.getSelectedItem()));
        settings.setUseProjectFile(projectFileCheck.isSelected());
        settings.setPreloadWindow(preloadCheck.isSelected());
        settings.setDshPath(dshPathField.getText());
        DshRuntime.resetCache();
    }

    @Override
    public void reset() {
        if (promptArea == null) {
            return;
        }
        promptArea.setText(settings.getPromptTemplate());
        languageCombo.setSelectedItem(settings.getLanguage());
        projectFileCheck.setSelected(settings.isUseProjectFile());
        preloadCheck.setSelected(settings.isPreloadWindow());
        dshPathField.setText(settings.getDshPath());
        detectStatus.setText(" ");
    }

    @Override
    public void disposeUIResources() {
        mainPanel = null;
        promptArea = null;
        languageCombo = null;
        projectFileCheck = null;
        dshPathField = null;
        detectButton = null;
        detectStatus = null;
    }
}
