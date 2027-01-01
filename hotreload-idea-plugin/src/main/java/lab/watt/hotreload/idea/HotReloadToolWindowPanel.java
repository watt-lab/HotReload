package lab.watt.hotreload.idea;

import com.intellij.icons.AllIcons;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.WrapLayout;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * HotReload 工具窗口：顶部展示状态与手动重载入口，中间展示热重载历史，底部可展开「这些改动需要重启」清单。
 */
public final class HotReloadToolWindowPanel {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private static final String JBR_ENABLE_TOOLTIP =
            "一键启用 JBR 增强模式：自动使用 IDEA 自带 JBR 运行并切换到结构热更模式，"
                    + "无需手动选择项目 SDK 或修改启动参数；重启应用后生效";

    private static final JBColor COLOR_OK = new JBColor(new Color(0x1A7F37), new Color(0x3FB950));
    private static final JBColor COLOR_FAIL = new JBColor(new Color(0xCF222E), new Color(0xF85149));
    private static final JBColor COLOR_INFO = new JBColor(new Color(0x0969DA), new Color(0x58A6FF));
    private static final JBColor COLOR_IDLE = new JBColor(new Color(0x8C959F), new Color(0x8B949E));

    private final Project project;
    private final HotReloadStatusMonitor monitor;

    private final JPanel panel = new JPanel(new BorderLayout());
    private final JBLabel statusLabel = new JBLabel("尚未检测到运行中的 agent");
    private final JBLabel modeLabel = new JBLabel("");
    private final JBLabel manualStatus = new JBLabel("");
    private final JButton manualReloadButton = new JButton("手动重载", AllIcons.Actions.Refresh);
    private final JButton exportVmArgsButton = new JButton("导出 VM 参数");
    private final JButton invokeMethodButton = new JButton("方法调用", AllIcons.Actions.Execute);
    private final JButton mcpSetupButton = new JButton("MCP 配置", AllIcons.Actions.Install);
    private final JButton jbrEnableButton = new JButton("启用 JBR");
    private final HistoryTableModel model = new HistoryTableModel();
    private final JBTable table = new JBTable(model) {
        @Override
        public String getToolTipText(MouseEvent event) {
            int row = rowAtPoint(event.getPoint());
            int column = columnAtPoint(event.getPoint());
            if (row >= 0 && column >= 0) {
                Object value = getValueAt(row, column);
                return value == null ? null : value.toString();
            }
            return null;
        }
    };
    private final CardLayout cardsLayout = new CardLayout();
    private final JPanel cards = new JPanel(cardsLayout);
    private final JBLabel restartHeader = new JBLabel();
    private final JPanel restartBody = new JPanel();
    private boolean restartExpanded;
    private boolean restartEnhancedMode;
    private boolean manualReloading;

    public HotReloadToolWindowPanel(Project project, HotReloadStatusMonitor monitor) {
        this.project = project;
        this.monitor = monitor;
        initHeader();
        initTable();
        initRestartSection();
        updateRestartSection(false);
        updateManualReloadEnabled();
    }

    private void initHeader() {
        JPanel statusRow = new JPanel();
        statusRow.setLayout(new BoxLayout(statusRow, BoxLayout.X_AXIS));
        statusRow.add(statusLabel);
        statusRow.add(Box.createHorizontalStrut(JBUI.scale(8)));
        modeLabel.setForeground(UIUtil.getContextHelpForeground());
        modeLabel.setToolTipText(modeTooltip(false));
        statusRow.add(modeLabel);
        statusRow.add(Box.createHorizontalGlue());

        manualReloadButton.setFocusable(false);
        manualReloadButton.setToolTipText("重新编译项目 Java 源码并同步资源文件，让运行中的 agent 检测变化并热重载");
        manualReloadButton.addActionListener(event -> triggerManualReload());
        exportVmArgsButton.setFocusable(false);
        exportVmArgsButton.setToolTipText("查看并复制本地 IDEA 运行与外部容器 / 脚本的 VM 参数模板");
        exportVmArgsButton.addActionListener(event -> HotReloadVmArgsDialog.show(project));
        invokeMethodButton.setFocusable(false);
        invokeMethodButton.setToolTipText("选择类 / Spring Bean / 方法，填写 JSON 参数，调用 /invoke 展示结果");
        invokeMethodButton.addActionListener(event -> HotReloadInvokeDialog.show(project));
        mcpSetupButton.setFocusable(false);
        mcpSetupButton.setToolTipText("安装官方 Agent Skill 与 MCP 配置到当前项目（幂等）");
        mcpSetupButton.addActionListener(event -> HotReloadMcpSetupDialog.show(project));
        jbrEnableButton.setFocusable(false);
        jbrEnableButton.setToolTipText(JBR_ENABLE_TOOLTIP);
        jbrEnableButton.addActionListener(event -> enableBundledJbr());
        manualStatus.setForeground(UIUtil.getContextHelpForeground());
        manualStatus.setBorder(JBUI.Borders.emptyTop(4));
        manualStatus.setVisible(false);

        // 窄面板下自动换行，避免按钮被挤压或截断
        JPanel buttonsRow = new JPanel(new WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4)));
        buttonsRow.add(manualReloadButton);
        buttonsRow.add(exportVmArgsButton);
        buttonsRow.add(invokeMethodButton);
        buttonsRow.add(mcpSetupButton);
        buttonsRow.add(jbrEnableButton);

        JPanel actionRow = new JPanel(new BorderLayout());
        actionRow.setBorder(JBUI.Borders.emptyTop(6));
        actionRow.add(buttonsRow, BorderLayout.CENTER);
        actionRow.add(manualStatus, BorderLayout.SOUTH);

        JPanel header = new JPanel(new BorderLayout());
        header.setBorder(JBUI.Borders.empty(8, 10, 6, 10));
        header.add(statusRow, BorderLayout.NORTH);
        header.add(actionRow, BorderLayout.CENTER);
        panel.add(header, BorderLayout.NORTH);
    }

    private void initTable() {
        table.setRowHeight(JBUI.scale(26));
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setFillsViewportHeight(true);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_ALL_COLUMNS);
        table.getTableHeader().setReorderingAllowed(false);
        int[] widths = {76, 92, 60, 300, 300};
        int[] minWidths = {70, 84, 54, 140, 140};
        for (int i = 0; i < widths.length && i < table.getColumnCount(); i++) {
            var column = table.getColumnModel().getColumn(i);
            column.setPreferredWidth(JBUI.scale(widths[i]));
            column.setMinWidth(JBUI.scale(minWidths[i]));
        }
        table.setDefaultRenderer(Object.class, new CellRenderer());

        JBScrollPane tableScroll = new JBScrollPane(table);
        tableScroll.setBorder(JBUI.Borders.empty());
        cards.add(tableScroll, "table");

        JBLabel empty = new JBLabel("暂无热重载记录 — 保存源码后会自动热重载并显示在这里");
        empty.setHorizontalAlignment(SwingConstants.CENTER);
        empty.setForeground(UIUtil.getContextHelpForeground());
        JPanel emptyPanel = new JPanel(new BorderLayout());
        emptyPanel.add(empty, BorderLayout.CENTER);
        cards.add(emptyPanel, "empty");

        panel.add(cards, BorderLayout.CENTER);
    }

    private void initRestartSection() {
        restartBody.setLayout(new BoxLayout(restartBody, BoxLayout.Y_AXIS));
        restartBody.setBorder(JBUI.Borders.emptyTop(4));
        rebuildRestartBody(false);
        restartBody.setVisible(false);

        restartHeader.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        restartHeader.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                restartExpanded = !restartExpanded;
                updateRestartSection(restartEnhancedMode);
            }
        });

        JPanel restartPanel = new JPanel(new BorderLayout());
        restartPanel.setBorder(BorderFactory.createCompoundBorder(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(6, 10, 6, 10)));
        restartPanel.add(restartHeader, BorderLayout.NORTH);
        restartPanel.add(restartBody, BorderLayout.CENTER);
        panel.add(restartPanel, BorderLayout.SOUTH);
    }

    private void rebuildRestartBody(boolean enhanced) {
        restartBody.removeAll();
        for (String item : HotReloadRestartGuide.items(enhanced)) {
            JBLabel line = new JBLabel("• " + item);
            line.setForeground(UIUtil.getContextHelpForeground());
            line.setAlignmentX(Component.LEFT_ALIGNMENT);
            restartBody.add(line);
        }
        restartBody.revalidate();
        restartBody.repaint();
    }

    private void updateRestartSection(boolean enhanced) {
        if (enhanced != restartEnhancedMode) {
            restartEnhancedMode = enhanced;
            rebuildRestartBody(enhanced);
        }
        restartHeader.setText("<html>这些改动需要重启（" + HotReloadRestartGuide.items(enhanced).size() + " 项） "
                + (restartExpanded ? "▾" : "▸") + "</html>");
        restartBody.setVisible(restartExpanded);
    }

    public JComponent getComponent() {
        return panel;
    }

    public void refresh() {
        ApplicationManager.getApplication().invokeLater(() -> {
            boolean enhancedMode = false;
            boolean enabled = isEnabled();
            if (!enabled) {
                statusLabel.setText("HotReload 已禁用（可在 Settings > Tools > HotReload 中启用）");
                statusLabel.setIcon(dotIcon(COLOR_IDLE));
                modeLabel.setText("");
                modeLabel.setToolTipText(null);
            } else {
                HotReloadStatusMonitor.Snapshot snapshot = monitor.snapshot();
                if (snapshot == null || snapshot.status().isEmpty()) {
                    statusLabel.setText("尚未检测到运行中的 agent");
                    statusLabel.setIcon(dotIcon(COLOR_IDLE));
                    modeLabel.setText("");
                    modeLabel.setToolTipText(null);
                } else {
                    statusLabel.setText(switch (snapshot.status()) {
                        case "started" -> "已挂载";
                        case "reloaded" -> "已热重载";
                        case "failed" -> "热重载失败";
                        default -> snapshot.status();
                    });
                    statusLabel.setIcon(dotIcon(statusColor(snapshot.status())));
                    boolean enhanced = "enhanced".equals(snapshot.mode());
                    enhancedMode = enhanced;
                    modeLabel.setText(enhanced ? "增强模式（JBR）" : "标准 JDK");
                    modeLabel.setToolTipText(modeTooltip(enhanced));
                }
            }
            List<HotReloadStatusMonitor.Snapshot> history = monitor.history();
            model.setRows(history);
            cardsLayout.show(cards, history.isEmpty() ? "empty" : "table");
            updateRestartSection(enhancedMode);
            updateJbrButton(enhancedMode);
            updateManualReloadEnabled();
        });
    }

    private void enableBundledJbr() {
        if (!isEnabled()) {
            notifyDisabled();
            return;
        }
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null) {
            return;
        }
        if (!JbrSupport.enableBundledStructureMode(settings)) {
            notifyJbr("未找到 IDEA 自带 JetBrains Runtime（jbr）目录，请确认 IDE 安装完整。",
                    NotificationType.WARNING);
            return;
        }
        Path jbr = JbrSupport.bundledJbrPath();
        notifyJbr("已启用 JBR 增强模式：重启应用后将自动使用 IDEA 自带 JBR（" + jbr + "）运行。",
                NotificationType.INFORMATION);
        updateJbrButton("enhanced".equals(currentMode()));
    }

    private void notifyJbr(String content, NotificationType type) {
        try {
            Notifications.Bus.notify(new Notification("HotReload", "HotReload JBR", content, type), project);
        } catch (Throwable ignored) {
            // ignore notification failure
        }
    }

    private String currentMode() {
        HotReloadStatusMonitor.Snapshot snapshot = monitor.snapshot();
        return snapshot == null ? "" : snapshot.mode();
    }

    private void updateJbrButton(boolean enhanced) {
        if (enhanced) {
            jbrEnableButton.setText("JBR 已启用");
            jbrEnableButton.setToolTipText("当前应用已以 JBR 增强模式运行");
            jbrEnableButton.setEnabled(false);
            return;
        }
        HotReloadSettings settings = HotReloadSettings.getInstance();
        boolean pendingRestart = settings != null && settings.isUseBundledJbr();
        if (pendingRestart) {
            jbrEnableButton.setText("重启后启用 JBR");
            jbrEnableButton.setToolTipText("已配置使用 IDEA 自带 JBR；重启应用后生效");
            jbrEnableButton.setEnabled(false);
            return;
        }
        jbrEnableButton.setText("启用 JBR");
        jbrEnableButton.setToolTipText(JBR_ENABLE_TOOLTIP);
        jbrEnableButton.setEnabled(isEnabled());
    }

    private void triggerManualReload() {
        if (manualReloading) {
            return;
        }
        if (!isEnabled()) {
            showManualStatus("HotReload 已禁用，未执行手动重载");
            notifyDisabled();
            updateManualReloadEnabled();
            return;
        }
        manualReloading = true;
        manualReloadButton.setEnabled(false);
        showManualStatus("手动重载中…");
        HotReloadManualReloader.trigger(project, result ->
                ApplicationManager.getApplication().invokeLater(() -> {
                    manualReloading = false;
                    showManualStatus(result.message());
                    updateManualReloadEnabled();
                }));
    }

    private void showManualStatus(String text) {
        boolean visible = text != null && !text.isBlank();
        manualStatus.setText(visible ? text : "");
        manualStatus.setVisible(visible);
        panel.revalidate();
        panel.repaint();
    }

    private void notifyDisabled() {
        try {
            Notification notification = new Notification("HotReload", "HotReload 已禁用",
                    "请先在 Settings > Tools > HotReload 中启用 HotReload，再使用手动重载。",
                    NotificationType.WARNING);
            Notifications.Bus.notify(notification, project);
        } catch (Throwable ignored) {
            // status label already shows the disabled hint
        }
    }

    private void updateManualReloadEnabled() {
        manualReloadButton.setEnabled(!manualReloading && isEnabled());
    }

    private static boolean isEnabled() {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            return settings == null || settings.isEnabled();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String modeTooltip(boolean enhanced) {
        if (enhanced) {
            return "<html>JBR 增强模式：支持增删方法/字段、接口增删、首次修改父类<br>"
                    + "新增字段对已有对象为默认值；再次修改父类需重启</html>";
        }
        return "<html>标准 JDK：仅支持方法体重载<br>"
                + "结构变更需 JBR 增强模式（设置页可一键启用 IDEA 自带 JBR）</html>";
    }

    private static Color statusColor(String status) {
        return switch (status) {
            case "started" -> COLOR_INFO;
            case "reloaded" -> COLOR_OK;
            case "failed" -> COLOR_FAIL;
            default -> COLOR_IDLE;
        };
    }

    private static Icon dotIcon(Color color) {
        return new Icon() {
            @Override
            public void paintIcon(Component c, Graphics g, int x, int y) {
                Graphics2D g2 = (Graphics2D) g.create();
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(color);
                    g2.fillOval(x, y, 8, 8);
                } finally {
                    g2.dispose();
                }
            }

            @Override
            public int getIconWidth() {
                return 8;
            }

            @Override
            public int getIconHeight() {
                return 8;
            }
        };
    }

    private final class CellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable owner, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            Component component = super.getTableCellRendererComponent(owner, value, isSelected, hasFocus, row, column);
            setBorder(JBUI.Borders.empty(0, 8, 0, 8));
            component.setFont(owner.getFont());
            if (isSelected) {
                component.setForeground(owner.getSelectionForeground());
                return component;
            }
            String text = value == null ? "" : value.toString();
            if (column == 1) {
                component.setForeground(statusColor(model.statusAt(row)));
                component.setFont(owner.getFont().deriveFont(Font.BOLD));
            } else if (column == 4 && !text.isBlank()) {
                component.setForeground(COLOR_FAIL);
            } else if (column == 0 || column == 2) {
                component.setForeground(UIUtil.getContextHelpForeground());
            } else {
                component.setForeground(owner.getForeground());
            }
            return component;
        }
    }

    private static final class HistoryTableModel extends AbstractTableModel {

        private static final String[] COLUMNS = {"时间", "状态", "模式", "重载 / 资源", "失败与建议"};
        private List<HotReloadStatusMonitor.Snapshot> rows = List.of();

        void setRows(List<HotReloadStatusMonitor.Snapshot> snapshots) {
            List<HotReloadStatusMonitor.Snapshot> reversed = new ArrayList<>(snapshots);
            Collections.reverse(reversed);
            rows = reversed;
            fireTableDataChanged();
        }

        String statusAt(int rowIndex) {
            if (rowIndex < 0 || rowIndex >= rows.size()) {
                return "";
            }
            String status = rows.get(rowIndex).status();
            return status == null ? "" : status;
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            HotReloadStatusMonitor.Snapshot s = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> TIME_FORMAT.format(Instant.ofEpochMilli(s.time()));
                case 1 -> switch (s.status()) {
                    case "started" -> "已挂载";
                    case "reloaded" -> "已热重载";
                    case "failed" -> "失败";
                    default -> s.status();
                };
                case 2 -> "enhanced".equals(s.mode()) ? "增强" : "标准";
                case 3 -> join(s.redefined(), s.resources());
                case 4 -> join(s.failed(), s.hints());
                default -> "";
            };
        }

        private static String join(String first, String second) {
            boolean hasFirst = first != null && !first.isBlank();
            boolean hasSecond = second != null && !second.isBlank();
            if (hasFirst && hasSecond) {
                return first + " | " + second;
            }
            if (hasFirst) {
                return first;
            }
            return hasSecond ? second : "";
        }
    }
}
