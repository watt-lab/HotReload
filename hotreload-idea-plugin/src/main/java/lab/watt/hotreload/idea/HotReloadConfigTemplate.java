package lab.watt.hotreload.idea;

/**
 * 生成 classpath 资源根目录下 hotreload.properties 的配置模板内容。
 */
public final class HotReloadConfigTemplate {

    private HotReloadConfigTemplate() {
    }

    public static String build() {
        StringBuilder out = new StringBuilder(2048);
        out.append("# HotReload 配置文件模板（放在 classpath 资源根目录，例如 src/main/resources/hotreload.properties）\n");
        out.append("# 优先级：内置默认值 < classpath 下的 hotreload.properties < -Dhotreload.* 系统属性\n");
        out.append("# 以下均为 HotReloadConfig 真实支持的配置项；取消注释并修改后重启应用生效\n");
        out.append('\n');
        out.append("# 监听目录，逗号或分号分隔；留空时依赖 classpath 自动探测（默认空）\n");
        out.append("# hotreload.watch=your-app/target/classes\n");
        out.append("# 自动监听 java.class.path 中的所有目录（默认 true）\n");
        out.append("# hotreload.auto-watch-classpath=true\n");
        out.append("# 类路径覆盖目录，逗号或分号分隔：已加载类来自 jar/fat-jar/原始 classpath 时，覆盖目录同名 .class 优先用于重定义/安全门/未变判断；覆盖目录同时纳入监听并触发重载（默认空）\n");
        out.append("# hotreload.extra-classpath=\n");
        out.append("# 外部资源目录，逗号或分号分隔：资源文件变化触发资源刷新流程（Thymeleaf/FreeMarker/静态资源/配置）（默认空）\n");
        out.append("# hotreload.watch-resources=\n");
        out.append("# 文件事件合并窗口（毫秒，最小 50，默认 400）\n");
        out.append("# hotreload.debounce=400\n");
        out.append("# 日志级别：DEBUG / INFO / WARN / ERROR（默认 INFO）\n");
        out.append("# hotreload.log-level=INFO\n");
        out.append("# 追加写入的日志文件路径；留空不写文件（默认空）\n");
        out.append("# hotreload.log-file=\n");
        out.append("# 热重载状态输出文件（供 IDEA 插件读取展示）；留空不输出（默认空）\n");
        out.append("# hotreload.status-file=\n");
        out.append("# 类重定义后是否连未变更的静态字段也重置为初始值（默认 false，只更新变更字段）\n");
        out.append("# hotreload.reset-statics=false\n");
        out.append("# 显式指定要监听的 Spring Boot fat-jar 路径；留空时自动从 java.class.path 探测（默认空）\n");
        out.append("# hotreload.fatjar=\n");
        out.append("# 本地 HTTP 控制接口端口（仅绑定 127.0.0.1，0 表示关闭，默认 0）\n");
        out.append("# hotreload.control-port=0\n");
        out.append("# 热重载失败且必须重启时是否自动执行应用内快速重启（默认 true）\n");
        out.append("# hotreload.fast-restart=true\n");
        out.append("# 可选：构建完成 marker 文件路径；检测到 mtime/size 变化后立即结束防抖并 flush，留空不启用\n");
        out.append("# hotreload.build-marker=\n");
        out.append("# 禁用的插件名，逗号或分号分隔（如 spring;mybatis-plus），大小写不敏感；被禁用的插件不初始化、不收事件\n");
        out.append("# hotreload.disabled-plugins=\n");
        return out.toString();
    }
}
