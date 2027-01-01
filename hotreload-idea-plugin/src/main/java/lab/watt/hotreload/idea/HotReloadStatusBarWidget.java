package lab.watt.hotreload.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.IconLoader;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.StatusBarWidget;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.JBColor;
import com.intellij.util.Consumer;
import com.intellij.util.IconUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.UIManager;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseEvent;

/**
 * 状态栏小组件：显示插件图标 + 最近重载类数，完整信息在悬浮提示里。
 */
public final class HotReloadStatusBarWidget implements StatusBarWidget, StatusBarWidget.IconPresentation {

    public static final String ID = "HotReloadStatus";

    private static final int LOGO_SIZE = 16;
    private static final JBColor COLOR_OK = new JBColor(new Color(0x1A7F37), new Color(0x3FB950));
    private static final JBColor COLOR_FAIL = new JBColor(new Color(0xCF222E), new Color(0xF85149));
    private static final JLabel MEASURER = new JLabel();
    private static final Icon LOGO = loadLogo();

    private final Project project;
    private final HotReloadStatusMonitor monitor;
    private final Runnable listener = this::refresh;
    private volatile StatusBar statusBar;

    public HotReloadStatusBarWidget(Project project) {
        this.project = project;
        this.monitor = HotReloadStatusMonitor.getInstance(project);
        this.monitor.addListener(listener);
    }

    @Override
    public Consumer<MouseEvent> getClickConsumer() {
        return event -> {
            ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow("HotReload");
            if (toolWindow != null) {
                toolWindow.show(null);
            }
        };
    }

    @Override
    public String ID() {
        return ID;
    }

    @Override
    public WidgetPresentation getPresentation() {
        return this;
    }

    @Override
    public Icon getIcon() {
        if (!isEnabled()) {
            return new StatusIcon("", null, true);
        }
        HotReloadStatusMonitor.Snapshot snapshot = monitor.snapshot();
        if (snapshot == null || snapshot.status().isEmpty()) {
            return new StatusIcon("", null, true);
        }
        return switch (snapshot.status()) {
            case "started" -> new StatusIcon("", null, false);
            case "reloaded" -> new StatusIcon(countText(snapshot.redefined()), COLOR_OK, false);
            case "failed" -> new StatusIcon("!", COLOR_FAIL, false);
            default -> new StatusIcon("", null, true);
        };
    }

    @Override
    public String getTooltipText() {
        if (!isEnabled()) {
            return "HotReload 已禁用（可在 Settings > Tools > HotReload 中启用）";
        }
        HotReloadStatusMonitor.Snapshot snapshot = monitor.snapshot();
        if (snapshot == null || snapshot.status().isEmpty()) {
            return "HotReload 尚未检测到运行中的 agent";
        }
        StringBuilder tooltip = new StringBuilder("<html>");
        tooltip.append("<b>HotReload：").append(statusName(snapshot.status())).append("</b>");
        boolean enhanced = "enhanced".equals(snapshot.mode());
        tooltip.append("<br>模式：").append(enhanced ? "JBR 增强模式（支持结构热更）" : "标准 JDK（仅支持方法体重载）");
        if (enhanced) {
            tooltip.append("<br>提示：新增字段对已有对象为默认值；再次修改父类需重启");
        } else {
            tooltip.append("<br>提示：增删方法/字段、改接口/父类需 JBR（设置页可一键启用）");
        }
        if (!snapshot.redefined().isBlank()) {
            tooltip.append("<br>最近重载：").append(HotReloadStatusMonitor.escape(snapshot.redefined()));
        }
        if (!snapshot.resources().isBlank()) {
            tooltip.append("<br>最近资源：").append(HotReloadStatusMonitor.escape(snapshot.resources()));
        }
        if (!snapshot.failed().isBlank()) {
            tooltip.append("<br>失败：").append(HotReloadStatusMonitor.escape(snapshot.failed()));
        }
        if (!snapshot.hints().isBlank()) {
            tooltip.append("<br>建议：").append(HotReloadStatusMonitor.escape(snapshot.hints()));
        }
        tooltip.append("</html>");
        return tooltip.toString();
    }

    @Override
    public void install(StatusBar statusBar) {
        this.statusBar = statusBar;
    }

    @Override
    public void dispose() {
        monitor.removeListener(listener);
    }

    private void refresh() {
        StatusBar bar = statusBar;
        if (bar == null) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            try {
                bar.updateWidget(ID);
            } catch (Throwable ignored) {
                // ignore
            }
        });
    }

    private static boolean isEnabled() {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            return settings == null || settings.isEnabled();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String statusName(String status) {
        return switch (status) {
            case "started" -> "已挂载";
            case "reloaded" -> "已热重载";
            case "failed" -> "热重载失败";
            default -> status;
        };
    }

    private static String countText(String redefined) {
        if (redefined == null || redefined.isBlank()) {
            return "";
        }
        return String.valueOf(redefined.split(",").length);
    }

    private static Icon loadLogo() {
        try {
            Icon icon = IconLoader.getIcon("/META-INF/pluginIcon.svg", HotReloadStatusBarWidget.class);
            int target = JBUI.scale(LOGO_SIZE);
            if (icon.getIconWidth() == target) {
                return icon;
            }
            return IconUtil.scale(icon, null, target / (float) icon.getIconWidth());
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class StatusIcon implements Icon {
        private final String text;
        private final Color textColor;
        private final boolean dimmed;

        StatusIcon(String text, Color textColor, boolean dimmed) {
            this.text = text == null ? "" : text;
            this.textColor = textColor;
            this.dimmed = dimmed;
        }

        private static Font font() {
            Font font = UIManager.getFont("Label.font");
            return font == null ? MEASURER.getFont() : font;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int logoWidth;
                int logoHeight;
                if (LOGO != null) {
                    logoWidth = LOGO.getIconWidth();
                    logoHeight = LOGO.getIconHeight();
                    if (dimmed) {
                        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.45f));
                    }
                    LOGO.paintIcon(c, g2, x, y + (getIconHeight() - logoHeight) / 2);
                    g2.setComposite(AlphaComposite.SrcOver);
                } else {
                    logoWidth = JBUI.scale(LOGO_SIZE);
                    logoHeight = JBUI.scale(LOGO_SIZE);
                }
                if (!text.isEmpty()) {
                    g2.setFont(font());
                    FontMetrics fm = g2.getFontMetrics();
                    g2.setColor(textColor == null ? UIUtil.getLabelForeground() : textColor);
                    int tx = x + logoWidth + JBUI.scale(3);
                    int ty = y + (getIconHeight() + fm.getAscent() - fm.getDescent()) / 2;
                    g2.drawString(text, tx, ty);
                }
            } finally {
                g2.dispose();
            }
        }

        @Override
        public int getIconWidth() {
            int logoWidth = LOGO != null ? LOGO.getIconWidth() : JBUI.scale(LOGO_SIZE);
            if (text.isEmpty()) {
                return logoWidth;
            }
            return logoWidth + JBUI.scale(3) + MEASURER.getFontMetrics(font()).stringWidth(text);
        }

        @Override
        public int getIconHeight() {
            return JBUI.scale(LOGO_SIZE);
        }
    }
}
