package lab.watt.hotreload.idea;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.Scrollable;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Rectangle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Settings > Tools > HotReload 设置页。
 *
 * <p>包含：启用开关、保存编译、常量联动、运行模式切换（structure / method-body）、
 * 控制端口与 token、方法调用面板入口、MCP 配置安装入口、预检 warnings 展示。</p>
 */
public final class HotReloadConfigurable implements Configurable {

    private static final String RUN_MODE_STRUCTURE_LABEL = "结构热更模式（structure）";
    private static final String RUN_MODE_METHOD_BODY_LABEL = "方法体极速模式（method-body）";

    private JPanel panel;
    private JCheckBox enableBox;
    private JCheckBox compileBox;
    private JCheckBox recompileConstantsBox;
    private JButton exportVmArgsButton;
    private JComboBox<String> runModeCombo;
    private JButton jbrButton;
    private JBLabel jbrStatusLabel;
    private boolean useBundledJbrDraft;
    private JBTextField controlPortField;
    private JBTextField controlTokenField;
    private JButton invokeButton;
    private JButton mcpSetupButton;
    private JButton refreshWarningsButton;
    private JTextArea warningsArea;

    @Override
    public String getDisplayName() {
        return "HotReload";
    }

    @Override
    public JComponent createComponent() {
        enableBox = new JCheckBox("启用 HotReload");
        compileBox = new JCheckBox("保存 Java 源码时自动编译");
        recompileConstantsBox = new JCheckBox("修改编译期常量时联动重编译其它源码文件");
        enableBox.addItemListener(event -> updateEnabledState());

        exportVmArgsButton = new JButton("导出外部运行 VM 参数…");
        exportVmArgsButton.addActionListener(event -> exportVmArgs());

        // 运行模式切换
        runModeCombo = new JComboBox<>(new String[]{RUN_MODE_STRUCTURE_LABEL, RUN_MODE_METHOD_BODY_LABEL});
        runModeCombo.setToolTipText("<html>方法体极速模式（method-body）：不加增强参数，延迟更低<br>"
                + "结构热更模式（structure）：-XX:+AllowEnhancedClassRedefinition -XX:TieredStopAtLevel=1，仅 JBR<br>"
                + "支持增删方法/字段、接口增删、首次修改父类</html>");

        jbrButton = new JButton("一键启用 JBR 增强模式");
        jbrButton.setToolTipText("自动使用 IDEA 自带 JBR 运行，并切换为结构热更模式；"
                + "无需手动选择项目 SDK 或修改启动参数");
        jbrButton.addActionListener(event -> toggleBundledJbr());
        jbrStatusLabel = hint("");

        // 控制端口与 token
        controlPortField = new JBTextField();
        controlPortField.setColumns(6);
        controlTokenField = new JBTextField();
        controlTokenField.setColumns(20);

        // 方法调用面板入口
        invokeButton = new JButton("打开方法调用面板…");
        invokeButton.setToolTipText("选择类 / Spring Bean / 方法，填写 JSON 参数，调用 /invoke 展示结果");

        // MCP 配置安装入口
        mcpSetupButton = new JButton("安装 Agent Skill / MCP 配置…");
        mcpSetupButton.setToolTipText("写入/合并官方 Skill 与 MCP 配置（幂等，不联网）");

        // 预检 warnings 展示
        warningsArea = new JTextArea();
        warningsArea.setEditable(false);
        warningsArea.setRows(4);
        warningsArea.setColumns(40);
        warningsArea.setLineWrap(true);
        warningsArea.setWrapStyleWord(true);
        warningsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        warningsArea.setBorder(JBUI.Borders.empty(4, 0, 4, 0));
        refreshWarningsButton = new JButton("刷新预检");
        refreshWarningsButton.setToolTipText("重新连接 agent 控制接口查询 JBR 预检结果");
        refreshWarningsButton.addActionListener(event -> refreshWarnings());

        JPanel form = FormBuilder.createFormBuilder()
                .addComponent(enableBox)
                .addComponentToRightColumn(hint("运行 / 调试时自动挂载 agent；关闭后停止全部自动化行为"))
                .addVerticalGap(12)
                .addComponent(compileBox)
                .addComponentToRightColumn(hint("保存即编译，并触发运行中应用热重载"))
                .addComponent(recompileConstantsBox)
                .addComponentToRightColumn(hint("修改 static final 常量时，联动编译引用它的源码文件"))
                .addVerticalGap(12)
                .addLabeledComponent("运行模式：", runModeCombo)
                .addComponentToRightColumn(hint("结构热更模式需 JBR；方法体极速模式仅改方法体、延迟更低"))
                .addComponent(jbrButton)
                .addComponentToRightColumn(jbrStatusLabel)
                .addVerticalGap(8)
                .addLabeledComponent("控制端口：", controlPortField)
                .addComponentToRightColumn(hint("控制接口端口，默认 17865；方法调用与 MCP 使用此端口"))
                .addLabeledComponent("控制令牌：", controlTokenField)
                .addComponentToRightColumn(hint("对应 hotreload.control-token；留空表示无鉴权"))
                .addVerticalGap(12)
                .addComponent(invokeButton)
                .addComponentToRightColumn(hint("选择类 / Bean / 方法，填写 JSON 参数调用 /invoke"))
                .addComponent(mcpSetupButton)
                .addComponentToRightColumn(hint("写入官方 Agent Skill 与 MCP 配置到当前项目（幂等）"))
                .addVerticalGap(12)
                .addComponent(new JBLabel("JBR 预检 warnings："))
                .addComponentToRightColumn(warningsArea)
                .addComponent(refreshWarningsButton)
                .addComponentToRightColumn(hint("重新连接 agent 查询预检结果"))
                .addVerticalGap(8)
                .addComponent(exportVmArgsButton)
                .addComponentToRightColumn(hint("查看并复制本地运行与外部启动的 VM 参数模板"))
                .addVerticalGap(8)
                .addComponent(hint("提示：JBR 开启 JFR 可能禁用增强重定义。"))
                .addComponent(hint("提示：JBR + G1GC 的 CodeCache 缓解参数已自动追加。"))
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        panel = new WidthTrackingPanel();
        panel.add(form, BorderLayout.CENTER);
        reset();
        return panel;
    }

    @Override
    public boolean isModified() {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || enableBox == null) {
            return false;
        }
        if (enableBox.isSelected() != settings.isEnabled()) {
            return true;
        }
        if (compileBox != null && compileBox.isSelected() != settings.isCompileOnSave()) {
            return true;
        }
        if (recompileConstantsBox != null && recompileConstantsBox.isSelected() != settings.isRecompileConstants()) {
            return true;
        }
        if (runModeCombo != null && !runModeValue(runModeCombo.getSelectedItem()).equals(settings.getRunMode())) {
            return true;
        }
        if (useBundledJbrDraft != settings.isUseBundledJbr()) {
            return true;
        }
        if (controlPortField != null) {
            try {
                int port = Integer.parseInt(controlPortField.getText().trim());
                if (port != settings.getControlPort()) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                return true;
            }
        }
        if (controlTokenField != null && !controlTokenField.getText().equals(settings.getControlToken())) {
            return true;
        }
        return false;
    }

    @Override
    public void apply() {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || enableBox == null) {
            return;
        }
        boolean wasEnabled = settings.isEnabled();
        boolean enabled = enableBox.isSelected();
        settings.setEnabled(enabled);
        if (compileBox != null) {
            settings.setCompileOnSave(compileBox.isSelected());
        }
        if (recompileConstantsBox != null) {
            settings.setRecompileConstants(recompileConstantsBox.isSelected());
        }
        if (runModeCombo != null) {
            settings.setRunMode(runModeValue(runModeCombo.getSelectedItem()));
        }
        settings.setUseBundledJbr(useBundledJbrDraft);
        if (controlPortField != null) {
            try {
                settings.setControlPort(Integer.parseInt(controlPortField.getText().trim()));
            } catch (NumberFormatException ignored) {
                // keep previous
            }
        }
        if (controlTokenField != null) {
            settings.setControlToken(controlTokenField.getText());
        }
        if (wasEnabled != enabled) {
            refreshStatusMonitors(enabled);
        }
        refreshWarnings();
    }

    @Override
    public void reset() {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || enableBox == null) {
            return;
        }
        enableBox.setSelected(settings.isEnabled());
        if (compileBox != null) {
            compileBox.setSelected(settings.isCompileOnSave());
        }
        if (recompileConstantsBox != null) {
            recompileConstantsBox.setSelected(settings.isRecompileConstants());
        }
        if (runModeCombo != null) {
            runModeCombo.setSelectedItem(runModeLabel(settings.getRunMode()));
        }
        useBundledJbrDraft = settings.isUseBundledJbr();
        updateJbrUi();
        if (controlPortField != null) {
            controlPortField.setText(String.valueOf(settings.getControlPort()));
        }
        if (controlTokenField != null) {
            controlTokenField.setText(settings.getControlToken());
        }
        updateEnabledState();
        refreshWarnings();
    }

    @Override
    public void disposeUIResources() {
        panel = null;
        enableBox = null;
        compileBox = null;
        recompileConstantsBox = null;
        exportVmArgsButton = null;
        runModeCombo = null;
        jbrButton = null;
        jbrStatusLabel = null;
        controlPortField = null;
        controlTokenField = null;
        invokeButton = null;
        mcpSetupButton = null;
        refreshWarningsButton = null;
        warningsArea = null;
    }

    private void exportVmArgs() {
        HotReloadVmArgsDialog.show(firstOpenProject());
    }

    private void toggleBundledJbr() {
        if (!useBundledJbrDraft) {
            Path jbr = JbrSupport.bundledJbrPath();
            if (jbr == null) {
                Messages.showWarningDialog("未找到 IDEA 自带 JetBrains Runtime（jbr）目录，请确认 IDE 安装完整。",
                        "HotReload");
                return;
            }
            useBundledJbrDraft = true;
            if (runModeCombo != null) {
                runModeCombo.setSelectedItem(RUN_MODE_STRUCTURE_LABEL);
            }
        } else {
            useBundledJbrDraft = false;
        }
        updateJbrUi();
    }

    private void updateJbrUi() {
        if (jbrButton == null || jbrStatusLabel == null) {
            return;
        }
        if (useBundledJbrDraft) {
            Path jbr = JbrSupport.bundledJbrPath();
            jbrButton.setText("关闭自动使用 JBR");
            if (jbr == null) {
                jbrStatusLabel.setText("已启用，但未找到 IDEA 自带 JBR，启动时将回退到默认 JDK");
                jbrStatusLabel.setToolTipText(null);
            } else {
                jbrStatusLabel.setText("已启用：运行配置自动使用 IDEA 自带 JBR（应用并重启后生效）");
                jbrStatusLabel.setToolTipText("JBR 路径：" + jbr);
            }
        } else {
            jbrButton.setText("一键启用 JBR 增强模式");
            jbrStatusLabel.setText("未启用：使用项目 / 运行配置选择的 JDK");
            jbrStatusLabel.setToolTipText(null);
        }
    }

    private void refreshWarnings() {
        if (warningsArea == null) {
            return;
        }
        Project project = firstOpenProject();
        if (project == null) {
            warningsArea.setText("（无打开的项目）");
            return;
        }
        int port = HotReloadControlClient.resolvePort(project);
        String token = HotReloadControlClient.resolveToken(project);
        String response = HotReloadControlClient.status(port, token);
        if (response == null) {
            warningsArea.setText("（未检测到运行中的 agent：启动应用后点击「刷新预检」查看 JBR 预检 warnings）");
            return;
        }
        List<String> warnings = extractWarnings(response);
        if (warnings.isEmpty()) {
            warningsArea.setText("（无预检 warnings）");
        } else {
            warningsArea.setText(String.join("\n", warnings));
        }
    }

    private static List<String> extractWarnings(String json) {
        List<String> result = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return result;
        }
        int idx = json.indexOf("\"warnings\"");
        if (idx < 0) {
            return result;
        }
        int arrayStart = json.indexOf('[', idx);
        if (arrayStart < 0) {
            return result;
        }
        int depth = 0;
        int arrayEnd = -1;
        for (int i = arrayStart; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    arrayEnd = i;
                    break;
                }
            }
        }
        if (arrayEnd < 0) {
            return result;
        }
        String arrayContent = json.substring(arrayStart + 1, arrayEnd);
        int i = 0;
        while (i < arrayContent.length()) {
            if (arrayContent.charAt(i) == '"') {
                int start = i + 1;
                StringBuilder sb = new StringBuilder();
                i = start;
                while (i < arrayContent.length()) {
                    char c = arrayContent.charAt(i);
                    if (c == '\\' && i + 1 < arrayContent.length()) {
                        sb.append(arrayContent.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (c == '"') {
                        break;
                    }
                    sb.append(c);
                    i++;
                }
                if (sb.length() > 0) {
                    result.add(sb.toString());
                }
                i++;
            } else {
                i++;
            }
        }
        return result;
    }

    private static String runModeLabel(String mode) {
        return "method-body".equals(mode) ? RUN_MODE_METHOD_BODY_LABEL : RUN_MODE_STRUCTURE_LABEL;
    }

    private static String runModeValue(Object label) {
        return RUN_MODE_METHOD_BODY_LABEL.equals(label) ? "method-body" : "structure";
    }

    private static Project firstOpenProject() {
        try {
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                if (project != null && !project.isDisposed()) {
                    return project;
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private void updateEnabledState() {
        boolean enabled = enableBox == null || enableBox.isSelected();
        if (compileBox != null) {
            compileBox.setEnabled(enabled);
        }
        if (recompileConstantsBox != null) {
            recompileConstantsBox.setEnabled(enabled);
        }
        if (runModeCombo != null) {
            runModeCombo.setEnabled(enabled);
        }
        if (jbrButton != null) {
            jbrButton.setEnabled(enabled);
        }
        if (controlPortField != null) {
            controlPortField.setEnabled(enabled);
        }
        if (controlTokenField != null) {
            controlTokenField.setEnabled(enabled);
        }
        if (invokeButton != null) {
            invokeButton.setEnabled(enabled);
        }
        if (mcpSetupButton != null) {
            mcpSetupButton.setEnabled(enabled);
        }
    }

    private static JBLabel hint(String text) {
        JBLabel label = new JBLabel(text);
        label.setForeground(UIUtil.getContextHelpForeground());
        return label;
    }

    /**
     * 设置页外壳：始终跟踪设置面板视口宽度，避免长提示撑出横向滚动条。
     */
    private static final class WidthTrackingPanel extends JPanel implements Scrollable {

        WidthTrackingPanel() {
            super(new BorderLayout());
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return visibleRect.height;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    private static void refreshStatusMonitors(boolean enabled) {
        try {
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                if (project == null || project.isDisposed() || !project.isInitialized()) {
                    continue;
                }
                HotReloadStatusMonitor monitor = HotReloadStatusMonitor.getInstance(project);
                if (monitor == null) {
                    continue;
                }
                if (enabled) {
                    monitor.start();
                }
                monitor.settingsChanged();
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }
}
