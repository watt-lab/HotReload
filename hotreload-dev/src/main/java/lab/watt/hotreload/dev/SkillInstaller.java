package lab.watt.hotreload.dev;

import lab.watt.hotreload.dev.mcp.Json;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 官方 Skill 与 MCP 配置安装器：供 {@code hotreload-ctl setup/install} 调用。
 *
 * <p>写入/合并 {@code .claude/skills/hotreload/SKILL.md}、{@code .agents/skills/hotreload/SKILL.md}、
 * {@code .mcp.json}、{@code .cursor/mcp.json}；幂等：SKILL.md 覆盖为官方内容，MCP 配置合并保留已有其它 server。
 * 自动定位 hotreload-dev jar，不依赖联网。</p>
 */
public final class SkillInstaller {

    private SkillInstaller() {
    }

    /**
     * 定位 hotreload-dev jar：显式 --jar / 环境变量 HOTRELOAD_DEV_JAR / 项目与当前目录的
     * hotreload-dev/target/*.jar；找不到返回 null。
     */
    static String locateDevJar(String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path.toString();
            }
        }
        String env = System.getenv("HOTRELOAD_DEV_JAR");
        if (env != null && !env.isBlank()) {
            Path path = Path.of(env).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path.toString();
            }
        }
        List<Path> targets = new ArrayList<>();
        targets.add(Path.of("hotreload-dev/target"));
        targets.add(Path.of("").toAbsolutePath().normalize().resolve("hotreload-dev/target"));
        for (Path target : targets) {
            if (!Files.isDirectory(target)) {
                continue;
            }
            try (Stream<Path> files = Files.list(target)) {
                List<Path> jars = files
                        .filter(p -> p.getFileName().toString().startsWith("hotreload-dev-")
                                && p.getFileName().toString().endsWith(".jar"))
                        .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                        .toList();
                if (!jars.isEmpty()) {
                    return jars.get(0).toString();
                }
            } catch (IOException ignored) {
                // 目录读取失败：继续尝试下一候选
            }
        }
        return null;
    }

    /**
     * 向项目目录写入 Skill 与 MCP 配置（幂等），返回退出码（0 成功，1 失败）。
     */
    static int install(Path project, String devJar, PrintStream out, PrintStream err) {
        int failures = 0;
        failures += writeSkillFile(project.resolve(".claude/skills/hotreload/SKILL.md"), out, err);
        failures += writeSkillFile(project.resolve(".agents/skills/hotreload/SKILL.md"), out, err);
        failures += mergeMcpConfig(project.resolve(".mcp.json"), devJar, out, err);
        failures += mergeMcpConfig(project.resolve(".cursor/mcp.json"), devJar, out, err);
        if (failures == 0) {
            out.println("[hotreload-ctl] installed hotreload skill + mcp config under " + project);
            out.println("[hotreload-ctl]   .claude/skills/hotreload/SKILL.md");
            out.println("[hotreload-ctl]   .agents/skills/hotreload/SKILL.md");
            out.println("[hotreload-ctl]   .mcp.json");
            out.println("[hotreload-ctl]   .cursor/mcp.json");
            out.println("[hotreload-ctl]   dev jar: " + devJar);
        }
        return failures == 0 ? 0 : 1;
    }

    private static int writeSkillFile(Path target, PrintStream out, PrintStream err) {
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, SkillContent.TEXT, StandardCharsets.UTF_8);
            out.println("[hotreload-ctl] wrote " + target);
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot write " + target + ": " + e);
            return 1;
        }
    }

    /**
     * 合并 MCP 配置：读取已有 .mcp.json（保留其它 server），更新/插入 hotreload server 条目；不存在则新建。
     */
    private static int mergeMcpConfig(Path target, String devJar, PrintStream out, PrintStream err) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (Files.isRegularFile(target)) {
            try {
                String existing = Files.readString(target, StandardCharsets.UTF_8);
                Object parsed = Json.parse(existing);
                if (parsed instanceof Map<?, ?> map) {
                    map.forEach((k, v) -> root.put(String.valueOf(k), v));
                }
            } catch (IOException | RuntimeException e) {
                err.println("[hotreload-ctl] existing " + target + " is not valid JSON, will overwrite: " + e.getMessage());
                // 非 JSON：覆盖为仅含 hotreload 的配置
            }
        }
        Object serversRaw = root.get("mcpServers");
        Map<String, Object> servers = new LinkedHashMap<>();
        if (serversRaw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> servers.put(String.valueOf(k), v));
        }
        servers.put("hotreload", hotreloadServer(devJar));
        root.put("mcpServers", servers);
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, Json.stringify(root), StandardCharsets.UTF_8);
            out.println("[hotreload-ctl] merged " + target);
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot write " + target + ": " + e);
            return 1;
        }
    }

    private static Map<String, Object> hotreloadServer(String devJar) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("command", "java");
        List<Object> args = new ArrayList<>();
        args.add("-cp");
        args.add(devJar);
        args.add(SkillContent.MCP_MAIN_CLASS);
        server.put("args", args);
        return server;
    }

    /**
     * 打印 Claude Code / Codex / Cursor 一键配置命令（--global），返回退出码。
     */
    static int printGlobalCommands(String jar, PrintStream out, PrintStream err) {
        String devJar = jar;
        if (devJar == null || devJar.isBlank()) {
            devJar = locateDevJar(null);
        }
        if (devJar == null) {
            err.println("[hotreload-ctl] cannot locate hotreload-dev jar; pass --jar <path>");
            return 1;
        }
        String javaCmd = isWindows() ? "java.exe" : "java";
        out.println("# Claude Code");
        out.println("claude mcp add hotreload -- " + javaCmd + " -cp \"" + devJar + "\" " + SkillContent.MCP_MAIN_CLASS);
        out.println();
        out.println("# Codex");
        out.println("codex mcp add hotreload -- " + javaCmd + " -cp \"" + devJar + "\" " + SkillContent.MCP_MAIN_CLASS);
        out.println();
        out.println("# Cursor: 在项目根目录 .cursor/mcp.json 中添加：");
        out.println("{\n  \"mcpServers\": {\n    \"hotreload\": {\n      \"command\": \"" + javaCmd + "\",\n"
                + "      \"args\": [\"-cp\", \"" + devJar + "\", \"" + SkillContent.MCP_MAIN_CLASS + "\"]\n    }\n  }\n}");
        return 0;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
