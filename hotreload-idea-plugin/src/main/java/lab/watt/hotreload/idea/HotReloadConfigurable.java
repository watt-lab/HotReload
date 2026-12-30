package lab.watt.hotreload.idea;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.UIUtil;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JPanel;

/**
 * Settings > Tools > HotReload 设置页。
 */
public final class HotReloadConfigurable implements Configurable {

    private JPanel panel;
    private JCheckBox enableBox;
    private JCheckBox compileBox;
    private JCheckBox recompileConstantsBox;
    private JButton exportVmArgsButton;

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

        panel = FormBuilder.createFormBuilder()
                .addComponent(enableBox)
                .addComponentToRightColumn(hint("运行 / 调试时自动挂载 agent；关闭后停止全部自动化行为"))
                .addVerticalGap(12)
                .addComponent(compileBox)
                .addComponentToRightColumn(hint("保存即编译，并触发运行中应用热重载"))
                .addComponent(recompileConstantsBox)
                .addComponentToRightColumn(hint("修改 static final 常量时，联动编译引用它的源码文件"))
                .addVerticalGap(12)
                .addComponent(exportVmArgsButton)
                .addComponentToRightColumn(hint("查看并复制本地 IDEA 运行与外部容器 / 脚本的 VM 参数模板"))
                .addVerticalGap(8)
                .addComponent(hint("JBR 性能建议：开发期可加 -XX:TieredStopAtLevel=1；只改方法体时可不启用 AllowEnhancedClassRedefinition。"))
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        reset();
        return panel;
    }

    @Override
    public boolean isModified() {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || enableBox == null) {
            return false;
        }
        return enableBox.isSelected() != settings.isEnabled()
                || (compileBox != null && compileBox.isSelected() != settings.isCompileOnSave())
                || (recompileConstantsBox != null
                && recompileConstantsBox.isSelected() != settings.isRecompileConstants());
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
        if (wasEnabled != enabled) {
            refreshStatusMonitors(enabled);
        }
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
        updateEnabledState();
    }

    @Override
    public void disposeUIResources() {
        panel = null;
        enableBox = null;
        compileBox = null;
        recompileConstantsBox = null;
        exportVmArgsButton = null;
    }

    private void exportVmArgs() {
        HotReloadVmArgsDialog.show(firstOpenProject());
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
    }

    private static JBLabel hint(String text) {
        JBLabel label = new JBLabel(text);
        label.setForeground(UIUtil.getContextHelpForeground());
        return label;
    }

    /**
     * 总开关切换后：启用时恢复已打开项目的状态轮询与执行监听，并通知状态栏/工具窗口刷新。
     */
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
