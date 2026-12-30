# AGENTS.md — AI 编码代理使用 HotReload 的短指南

给 Trae / Claude Code / Codex 等编码代理：改完 Java 代码后不要重启应用，按下面流程验证。

## 前提
- 运行中的 JVM 已挂 agent：`-javaagent:hotreload-agent/target/hotreload-agent.jar`（IDEA 插件会自动挂载；`java -cp ... MainClass` 启动）
- 结构变更（增删方法/字段、改注解值、接口增删、首次改父类）需要 JetBrains Runtime（JBR）+ `-XX:+AllowEnhancedClassRedefinition`（IDEA 插件自动加）；标准 JDK 只能改方法体
- 建议开启本地控制接口：启动加 `-Dhotreload.control-port=17865`（只绑定 127.0.0.1）

## 改完代码后的固定流程
1. 只编译（IDE Build / `mvn -q compile` / gradle compileJava），不要重启应用
2. 等约 1~2 秒（防抖默认 400ms；构建工具可加 `-Dhotreload.build-marker=<file>`，构建完写入该文件立即触发）
3. 查状态（三选一）：
   - CLI：`java -cp hotreload-dev/target/hotreload-dev-0.3.0-SNAPSHOT.jar lab.watt.hotreload.dev.HotReloadCtl status`（`trigger` / `last-failure` 同理，端口可加在命令后；另支持 `compile`（先构建再触发重载）/ `push` / `invoke` / `groovy` / `sql` / `find-url`，详见 `--help`）
   - HTTP：`curl http://127.0.0.1:17865/status`、`/last-failure`、`/sql`；`curl -X POST http://127.0.0.1:17865/trigger` 立即触发一次监听根全量 rescan；`POST /reload` 推送 class/资源、`POST /invoke` 直调方法、`POST /groovy` 执行 Groovy 脚本（配置 `hotreload.control-token` 时写操作需带 `X-HotReload-Token`）
   - MCP：`java -cp hotreload-dev/target/hotreload-dev-0.3.0-SNAPSHOT.jar lab.watt.hotreload.dev.mcp.HotReloadMcpServer`（stdio JSON-RPC，旧工具 `hotreload_status` / `hotreload_trigger` / `hotreload_last_failure`，新增 `hotreload_push` / `hotreload_invoke` / `hotreload_groovy` / `hotreload_sql` / `hotreload_find_url`）
4. 看 `lastReload.outcomes`（`applied` / `skipped` / `rejected` + 原因）确认生效
5. 出现 `rejected` 且带「重启」提示时不要反复重试：
   - 默认 `hotreload.fast-restart=true`：需重启类会自动触发应用内快速重启（关 Spring 上下文 + 新建 RestartClassLoader 重跑 main，支持 `java -cp` 与 `java -jar`），稍等后再查 `/status`
   - 连续重启超过 3 次后需手动重启进程；或 `hotreload.fast-restart=false` 关闭自动重启

## 常见改动速查
- 改方法体：标准 JDK 即可
- 增删方法/字段、改注解值：需 JBR
- 接口增删、首次改父类：JBR 支持；再次改父类 / 标准 JDK 改层级 / 删类：不支持热替换，走 Fast Restart 兜底
- 改配置：properties/yml 热刷新（`@Value` / `@ConfigurationProperties`）；`server.port` 变更：Spring Boot + 内嵌 Tomcat 自动热切端口
- 模板/静态资源：`.html/.htm/.ftl` 清 Thymeleaf/FreeMarker 缓存；`.js/.css` 等清 Spring 资源链缓存
- 新增依赖 jar：放到 `-Dhotreload.deps-dir=<dir>` 目录即追加到 system class loader（fat-jar 不支持）
- `java -jar` fat-jar：解压 `BOOT-INF/classes/` 监听原 jar 重建后回放

## 关键配置项（`-Dhotreload.*`）
- `watch`：监听目录（默认自动监听 java.class.path 中的目录）
- `debounce`：防抖毫秒（默认 400）
- `status-file`：状态文件路径（`/status`、`/last-failure` 依赖它）
- `control-port`：本地控制接口端口（默认 0 关闭）
- `control-token`：控制接口写操作 token（为空不校验；通过 `X-HotReload-Token` 请求头传递）
- `fast-restart`：需重启类失败时自动快速重启（默认 true）
- `deps-dir`：新依赖 jar 投递目录
- `build-marker`：构建完成 marker 文件
- `reset-statics`：是否全量重置静态字段初值（默认 false）
- `disabled-plugins`：禁用指定插件（逗号分隔插件名，如 `spring,ecosystem`）
- `live-reload-port`：LiveReload（SSE）端口，页面引入 `/livereload.js` 后资源/模板变更自动刷新浏览器
