package lab.watt.hotreload.idea;

import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.Action;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.datatransfer.StringSelection;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 安装 Agent Skill / MCP 配置入口：复用任务 6 的 setup 逻辑，通过外部进程调用
 * hotreload-dev jar 中的 {@code HotReloadCtl setup} 命令，写入/合并 Skill 与 MCP 配置。
 */
public final class HotReloadMcpSetupDialog extends DialogWrapper {

    private final Project project;
    private final JTextArea outputArea = new JTextArea();
    private JButton runButton;
    private volatile boolean running;

    private HotReloadMcpSetupDialog(Project project) {
        super(project, true);
        this.project = project;
        setTitle("安装 HotReload Agent Skill / MCP 配置");
        setOKButtonText("关闭");
        init();
    }

    public static void show(Project project) {
        new HotReloadMcpSetupDialog(project).show();
    }

    @Override
    protected JComponent createCenterPanel() {
        outputArea.setEditable(false);
        outputArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        outputArea.setLineWrap(false);
        outputArea.setCaretPosition(0);
        outputArea.setText(prepareOutput(project));

        JBScrollPane scrollPane = new JBScrollPane(outputArea);
        scrollPane.setPreferredSize(new Dimension(780, 420));

        JBLabel hint = new JBLabel("点击「执行安装」将运行 hotreload-ctl setup，写入 .claude/skills/、.agents/skills/、.mcp.json、.cursor/mcp.json（幂等，不覆盖已有其它配置）。");
        hint.setForeground(UIUtil.getContextHelpForeground());
        hint.setBorder(JBUI.Borders.emptyBottom(6));

        runButton = new JButton("执行安装");
        runButton.setEnabled(true);
        runButton.addActionListener(e -> doInstall());

        JButton copyButton = new JButton("复制全部");
        copyButton.addActionListener(e -> {
            String text = outputArea.getText();
            if (text != null && !text.isBlank()) {
                CopyPasteManager.getInstance().setContents(new StringSelection(text));
                copyButton.setText("已复制");
            }
        });

        JPanel buttons = new JPanel(new BorderLayout());
        buttons.add(runButton, BorderLayout.WEST);
        buttons.add(copyButton, BorderLayout.EAST);
        buttons.setBorder(JBUI.Borders.emptyTop(6));

        JPanel root = new JPanel(new BorderLayout());
        root.setBorder(JBUI.Borders.empty(4, 4));
        root.add(hint, BorderLayout.NORTH);
        root.add(scrollPane, BorderLayout.CENTER);
        root.add(buttons, BorderLayout.SOUTH);
        return root;
    }

    @Override
    protected Action[] createActions() {
        return new Action[]{getOKAction()};
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return outputArea;
    }

    private static String prepareOutput(Project project) {
        StringBuilder sb = new StringBuilder();
        sb.append("HotReload Agent Skill / MCP 配置安装器\n");
        sb.append("=").append(StringUtil.repeat("=", 50)).append("\n\n");

        String devJar = locateDevJar(project);
        if (devJar == null) {
            sb.append("未找到 hotreload-dev jar。\n");
            sb.append("请先构建 hotreload-dev 模块（mvn -pl hotreload-dev package），\n");
            sb.append("或在下方「dev jar 路径」中手动指定。\n\n");
            sb.append("也可使用 --global 模式打印 Claude Code / Codex / Cursor 一键配置命令。\n");
            return sb.toString();
        }

        sb.append("dev jar: ").append(devJar).append("\n");
        sb.append("project: ").append(project.getBasePath()).append("\n\n");

        String javaCmd = resolveJavaCommand();
        sb.append("java: ").append(javaCmd).append("\n\n");
        sb.append("将执行命令：\n");
        sb.append("  ").append(javaCmd).append(" -cp \"").append(devJar).append("\" ");
        sb.append("lab.watt.hotreload.dev.HotReloadCtl setup --project \"")
                .append(project.getBasePath()).append("\"\n\n");
        sb.append("写入目标：\n");
        sb.append("  .claude/skills/hotreload/SKILL.md\n");
        sb.append("  .agents/skills/hotreload/SKILL.md\n");
        sb.append("  .mcp.json（合并 hotreload server）\n");
        sb.append("  .cursor/mcp.json（合并 hotreload server）\n");
        return sb.toString();
    }

    private void doInstall() {
        if (running) {
            return;
        }
        running = true;
        runButton.setEnabled(false);
        runButton.setText("安装中…");

        String devJar = locateDevJar(project);
        if (devJar == null) {
            outputArea.append("\n错误：未找到 hotreload-dev jar，无法安装。\n");
            runButton.setEnabled(true);
            runButton.setText("执行安装");
            running = false;
            return;
        }

        String javaCmd = resolveJavaCommand();
        List<String> command = new ArrayList<>();
        command.add(javaCmd);
        command.add("-cp");
        command.add(devJar);
        command.add("lab.watt.hotreload.dev.HotReloadCtl");
        command.add("setup");
        command.add("--project");
        command.add(project.getBasePath());

        outputArea.append("\n--- 开始安装 ---\n");
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            try (InputStream in = process.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    outputArea.append(line + "\n");
                }
            }
            int exitCode = process.waitFor();
            outputArea.append("\n--- 安装完成（退出码 " + exitCode + "）---\n");
        } catch (Exception e) {
            outputArea.append("\n错误：" + e.getMessage() + "\n");
        } finally {
            runButton.setEnabled(true);
            runButton.setText("执行安装");
            running = false;
        }
    }

    /**
     * 定位 hotreload-dev jar：项目目录 hotreload-dev/target/*.jar、环境变量 HOTRELOAD_DEV_JAR。
     */
    private static String locateDevJar(Project project) {
        String env = System.getenv("HOTRELOAD_DEV_JAR");
        if (env != null && !env.isBlank()) {
            Path path = Path.of(env).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path.toString();
            }
        }
        String basePath = project != null ? project.getBasePath() : null;
        if (basePath != null && !basePath.isBlank()) {
            Path targetDir = Path.of(basePath).resolve("hotreload-dev/target");
            if (Files.isDirectory(targetDir)) {
                try {
                    List<Path> jars = new ArrayList<>();
                    try (var stream = Files.list(targetDir)) {
                        jars = stream
                                .filter(p -> {
                                    String name = p.getFileName().toString();
                                    return name.startsWith("hotreload-dev-") && name.endsWith(".jar");
                                })
                                .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                                .toList();
                    }
                    if (!jars.isEmpty()) {
                        return jars.get(0).toString();
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
        return null;
    }

    private static String resolveJavaCommand() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path javaExe = Path.of(javaHome, "bin", isWindows() ? "java.exe" : "java");
            if (Files.isRegularFile(javaExe)) {
                return javaExe.toString();
            }
        }
        return isWindows() ? "java.exe" : "java";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
