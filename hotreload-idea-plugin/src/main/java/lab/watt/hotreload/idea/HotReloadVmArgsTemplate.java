package lab.watt.hotreload.idea;

import com.intellij.openapi.project.Project;

import java.nio.file.Path;

/**
 * 生成可复制的 HotReload VM 参数模板：覆盖本地 IDEA 运行/调试与外部容器/脚本场景。
 * 模板只列出 HotReload agent / HotReloadConfig 真实支持的配置项，不引入不存在的参数。
 */
final class HotReloadVmArgsTemplate {

    private HotReloadVmArgsTemplate() {
    }

    static String build(Project project) {
        Path agent = null;
        try {
            agent = AgentJar.resolve();
        } catch (Throwable ignored) {
            // 解析失败时继续生成模板，使用占位符提示用户
        }
        String agentPath = agent == null
                ? "<hotreload-agent.jar 路径（未能解析内置 agent，请确认插件已打包 agent/hotreload-agent.jar）>"
                : agent.toAbsolutePath().normalize().toString();
        String statusFile = HotReloadPaths.statusFile(project).toAbsolutePath().normalize().toString();

        StringBuilder out = new StringBuilder(4096);
        out.append("HotReload 外部运行 VM 参数模板\n");
        out.append("说明：以下 -javaagent 与 -Dhotreload.* 均为 HotReload agent / HotReloadConfig 真实支持的配置项；\n");
        out.append("      --add-opens 与 JBR 参数是 JVM 标准参数。所有 hotreload.* 配置也可写入 classpath 下的 hotreload.properties。\n");
        out.append("      提示：IDEA 本地运行/调试时插件已自动追加 -javaagent 与 -Dhotreload.status-file，通常无需手动配置。\n");
        out.append('\n');
        out.append("===== 一、本地 IDEA 运行 / 调试（手动补充 VM 参数时参考）=====\n");
        out.append("-javaagent:").append(agentPath).append('\n');
        out.append("-Dhotreload.status-file=").append(statusFile).append('\n');
        out.append('\n');
        out.append("----- 双运行模式选择 -----\n");
        out.append("# 结构热更模式（增删方法/字段、接口增删、首次修改父类）：\n");
        out.append("#   -XX:+AllowEnhancedClassRedefinition -XX:TieredStopAtLevel=1   （仅 JBR 支持）\n");
        out.append("# 方法体极速模式（只改方法体，标准 JDK 即可，延迟更低）：\n");
        out.append("#   不加 -XX:+AllowEnhancedClassRedefinition 即可；JBR 下也可不启用增强\n");
        out.append("#   提示：JBR 开启 JFR（-XX:StartFlightRecording）时可能禁用增强重定义，\n");
        out.append("#         请关闭 JFR 或改用方法体极速模式。\n");
        out.append('\n');
        out.append("-XX:+AllowEnhancedClassRedefinition\n");
        out.append("    # 仅 JetBrains Runtime (JBR) 支持，启用增强类重定义（增删方法/字段、接口增删、首次修改父类等）\n");
        out.append("    # 非 JBR 的 OpenJDK / Temurin 请删除上一行：仅支持方法体重载\n");
        out.append("-XX:TieredStopAtLevel=1\n");
        out.append("-XX:ReservedCodeCacheSize=512m\n");
        out.append("-XX:+UseCodeCacheFlushing\n");
        out.append("    # 以上为 JBR 增强模式推荐组合：TieredStopAtLevel=1 缓解 JIT drain 尾延迟；\n");
        out.append("    # ReservedCodeCacheSize/UseCodeCacheFlushing 缓解 G1GC + JBR-7351 类 CodeCache / 类卸载风险；\n");
        out.append("    # 只改方法体时可不启用 AllowEnhancedClassRedefinition 与上述 JBR 参数\n");
        out.append("    # JBR 25 实测：活动栈帧可继续执行旧方法体；Async Stack Traces / IDEA Debug(JDWP) 调试模式可能与增强重定义冲突。\n");
        out.append("    # JDK 24+（含 JBR 25）可加 --sun-misc-unsafe-memory-access=allow 抑制 ByteBuddy 探测 sun.misc.Unsafe 的终端弃用警告。\n");
        out.append('\n');
        out.append("===== 二、外部容器 / Tomcat / Jetty / 启动脚本 =====\n");
        out.append("# 1) 通用参数（HotReloadConfig 真实支持项）：\n");
        out.append("-javaagent:").append(agentPath).append('\n');
        out.append("-Dhotreload.watch=<classes目录>                 # 监听目录，多个用逗号或分号分隔；不配时依赖 classpath 自动探测\n");
        out.append("-Dhotreload.auto-watch-classpath=true           # 自动监听 java.class.path 中的所有目录（默认 true）\n");
        out.append("-Dhotreload.build-marker=<文件>                  # 可选：构建完成 marker 文件（检测到 mtime/size 变化后立即结束防抖并 flush；留空不启用）\n");
        out.append("-Dhotreload.extra-classpath=<覆盖目录>           # 可选：类路径覆盖目录（逗号/分号分隔）：已加载类来自 jar/fat-jar 时，覆盖目录同名 .class 优先用于重定义/安全门/未变判断；覆盖目录同时纳入监听并触发重载\n");
        out.append("-Dhotreload.watch-resources=<资源目录>           # 可选：外部资源目录（逗号/分号分隔）：资源文件变化触发资源刷新流程（Thymeleaf/FreeMarker/静态资源/配置）\n");
        out.append("-Dhotreload.control-port=<port>                  # 可选：本地 HTTP 控制接口端口（仅绑定 127.0.0.1，0 表示关闭，默认 0）\n");
        out.append("# 其它可选配置（与 hotreload.properties 同名）：\n");
        out.append("# -Dhotreload.debounce=400                       # 文件事件合并窗口（毫秒，最小 50）\n");
        out.append("# -Dhotreload.log-level=INFO                    # DEBUG / INFO / WARN / ERROR\n");
        out.append("# -Dhotreload.log-file=<日志文件>                 # 追加写入的日志文件路径\n");
        out.append("# -Dhotreload.status-file=<状态文件>              # 状态输出文件，供 IDEA 插件/脚本读取\n");
        out.append("# -Dhotreload.reset-statics=false                 # 重定义后是否连未变更的静态字段一起重置为初始值\n");
        out.append("# -Dhotreload.fatjar=<fat-jar 路径>               # Spring Boot fat-jar 路径；留空时自动从 java.class.path 探测\n");
        out.append("# -Dhotreload.fast-restart=true                   # 热重载失败且必须重启时是否自动执行应用内快速重启\n");
        out.append("# -Dhotreload.disabled-plugins=<插件名>           # 禁用指定插件（逗号或分号分隔，如 spring;mybatis-plus），被禁用的插件不初始化、不收事件\n");
        out.append('\n');
        out.append("# 2) 按 JDK 版本的说明：\n");
        out.append("# - JDK 8 / JDK 11：标准 JDK 无需 --add-opens，默认仅支持方法体重载；增强模式请使用 JetBrains Runtime (JBR)\n");
        out.append("# - JDK 17 / JDK 21：建议追加以下常用 --add-opens（JDK 缓存清理 / Proxy 重生成等反射能力需要，缺失时 agent 会安全降级）：\n");
        out.append("--add-opens=java.base/java.lang=ALL-UNNAMED\n");
        out.append("--add-opens=java.base/java.io=ALL-UNNAMED\n");
        out.append("--add-opens=java.base/java.lang.reflect=ALL-UNNAMED\n");
        out.append("--add-opens=java.base/jdk.internal.loader=ALL-UNNAMED\n");
        out.append("# - JBR 增强模式（结构热更模式）：追加 -XX:+AllowEnhancedClassRedefinition -XX:TieredStopAtLevel=1\n");
        out.append("#   -XX:ReservedCodeCacheSize=512m -XX:+UseCodeCacheFlushing；\n");
        out.append("#   只改方法体时可改用方法体极速模式（不加增强参数，延迟更低）；\n");
        out.append("#   JBR 开启 JFR 时可能禁用增强重定义，请关闭 JFR 或改用方法体极速模式；\n");
        out.append("#   JBR + G1GC 注意 JBR-7351 类 CodeCache / 类卸载风险，建议 -XX:ReservedCodeCacheSize=512m 并启用 CodeCacheFlushing。\n");
        out.append('\n');
        out.append("# 3) 外部启动示例（JDK 17 / JDK 21 + Spring Boot jar）：\n");
        out.append("java -javaagent:").append(agentPath).append(" \\\n");
        out.append("     -Dhotreload.watch=<classes目录> \\\n");
        out.append("     -Dhotreload.auto-watch-classpath=true \\\n");
        out.append("     -Dhotreload.build-marker=<文件> \\\n");
        out.append("     -Dhotreload.extra-classpath=<覆盖目录> \\\n");
        out.append("     -Dhotreload.watch-resources=<资源目录> \\\n");
        out.append("     -Dhotreload.control-port=<port> \\\n");
        out.append("     --add-opens=java.base/java.lang=ALL-UNNAMED \\\n");
        out.append("     --add-opens=java.base/java.io=ALL-UNNAMED \\\n");
        out.append("     --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \\\n");
        out.append("     --add-opens=java.base/jdk.internal.loader=ALL-UNNAMED \\\n");
        out.append("     -jar your-app.jar\n");
        return out.toString();
    }
}
