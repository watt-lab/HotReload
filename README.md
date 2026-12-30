# HotReload

Java 热重载套件：不重启 JVM，改完编译即生效。

- 许可证：Apache-2.0
- 仓库地址：[Gitee](https://gitee.com/watt-lab/hotreload) ｜ [GitHub](https://github.com/watt-lab/HotReload)
- 当前版本：agent 0.3.0-SNAPSHOT；IDEA 插件 0.4.2

## 特性

### 核心引擎（hotreload-core）

- 方法体热替换；在 JetBrains Runtime（JBR）+ `-XX:+AllowEnhancedClassRedefinition` 下支持增删方法 / 字段、接口增删、首次修改父类
- 匿名内部类序号漂移自动迁移、JDK 动态代理重生成、Lambda 槽位对齐、危险结构安全门、SHA-256 摘要跳过未变类
- 静态字段初始值提取（按基线只更新变更字段）、枚举常量刷新（含构造参数与已有常量字段同步）、存量实例新增字段初始化
- 文件监听 OVERFLOW 全量恢复、目录删除重建恢复、构建 marker 立即触发、逐类 `outcomes` 结果报告
- Fast Restart：需重启类失败时自动关闭 Spring 上下文并用 `RestartClassLoader` 重跑 main（默认开启，支持 `java -cp` 与 `java -jar`）
- Spring Boot fat-jar（`BOOT-INF/classes` 解压监听 + jar 重建回放）、新增依赖热加载（`hotreload.deps-dir` + 清单）
- 本地控制接口（`hotreload.control-port`）：`/status`、`/last-failure`、`/trigger`、`/reload`、`/invoke`、`/groovy`、`/sql`、`/sql/clear`，支持 `hotreload.control-token` 鉴权
- LiveReload（SSE）：`hotreload.live-reload-port` 开启后资源 / 模板变更自动刷新浏览器
- 插件 SPI（`ReloadPlugin`，`ServiceLoader` 发现）；`hotreload.disabled-plugins` 可按插件名禁用

### Spring 插件（hotreload-plugin-spring）

- Bean 刷新、配置刷新（`@Value` / `@ConfigurationProperties` / properties / yml）、新 `@Component` 注册、Bean 注销、bean XML、`@Bean` 增删
- 事件与定时任务重注册：`@EventListener`、`@Scheduled`、`@KafkaListener` / `@RabbitListener` / `@JmsListener` / `@RocketMQMessageListener`
- MVC 路由与参数解析缓存、Spring Security 过滤链全量重建、Spring Cloud Gateway 路由热刷新
- Spring 内部缓存清理：`@Autowired` / `@Transactional` / `@Cacheable` / `@Async` / `@Aspect` / `@ExceptionHandler` / Validator / MessageSource
- Lifecycle / SmartLifecycle 停启、AOP JDK 动态代理刷新包装、dynamic-datasource `@DS`、`server.port` 端口热切
- 生态集成：`@XxlJob`、Quartz、PowerJob、Sa-Token、OpenFeign、Dubbo、Hibernate 实体缓存清理、Nacos / Apollo 配置变更联动
- 静态资源热更新、Thymeleaf / FreeMarker 模板热重载

### MyBatis-Plus 插件（hotreload-plugin-mybatis-plus）

- Mapper XML 修改 / 增删（解析失败自动回滚）、Mapper 注解 SQL 重解析、实体 `TableInfo` 与 `BaseMapper` CRUD 列同步
- `typeHandler` / `Interceptor` 热更新、多数据源路由、新增 `@Mapper` / `BaseMapper` 子接口 / `@TableName` 实体自动注册

### 生态插件（hotreload-plugin-ecosystem）

- Logback / Log4j2 配置热重载；Jackson / Fastjson2 / Gson / HuTool / EasyExcel 缓存清理
- SQL 监控插件（JDBC 执行耗时与 SQL 记录）；Solon / Grails / Quarkus / SAP Commerce 适配

### 工具链（hotreload-dev）

- CLI `HotReloadCtl`：`status / trigger / last-failure / compile / push / invoke / groovy / sql / find-url`
- MCP server（stdio JSON-RPC）：`hotreload_status / trigger / last_failure / push / invoke / groovy / sql / find_url`
- 开发启动器 `HotReloadDev`：监听源码 → 增量编译 / 资源同步 → 带 agent 启动应用
- AI 编码代理接入流程见 [AGENTS.md](AGENTS.md)

### IDEA 插件（hotreload-idea-plugin）

- 自动挂载 agent、JBR 自动追加 `-XX:+AllowEnhancedClassRedefinition`、非 JBR 一次性提示
- 保存自动编译 Java、资源自动同步输出目录、新增依赖自动导出、常量联动重编译（PSI 引用搜索 + 串行编译）
- 状态栏图标 + 重载数量、工具窗口（最近 200 条历史、逐类 outcomes、可折叠「需重启的改动」、「手动重载」）
- 右键资源目录生成 `hotreload.properties` 模板；设置页 / 工具窗口导出 VM 参数模板；动态 Attach 兜底；三个设置开关
- 打包内置 `hotreload-agent.jar`；当前适配 IntelliJ IDEA 2026.3 (build 263.*)

## 快速开始

### 构建

需要 JDK 17+ 与 Maven 3.9+：

```bash
mvn -q -DskipTests package
```

产物：`hotreload-agent/target/hotreload-agent.jar`

IDEA 插件：先完成上面的 agent 构建，再在 `hotreload-idea-plugin` 目录执行 `gradle buildPlugin`（需要 IntelliJ IDEA 2026.3、Gradle 9.x、JDK 25）。

### 使用

```bash
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=your-app/target/classes \
     -cp "your-app/target/classes:..." com.example.Main
```

之后每次编译（IDE Build / `mvn compile`）产生新 `.class` 文件即自动热替换。安装 IDEA 插件后无需手写参数：Run / Debug 启动前会自动挂载 agent、追加状态文件参数与 JBR 增强参数。

### 内置示例

- `hotreload-example`：纯 Java 冒烟
- `hotreload-example-spring`：Spring Boot Bean / 配置 / 新 Bean
- `hotreload-example-mybatis-plus`：MyBatis-Plus Mapper XML 热重载（H2）
- `hotreload-example-web`：MVC 路由 / 事件 / Bean 注销

## 配置

优先级：内置默认值 < classpath 下的 `hotreload.properties` < `-Dhotreload.*` 系统属性。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `hotreload.watch` | 空 | 监听目录，逗号或分号分隔；不配时依赖 classpath 自动探测 |
| `hotreload.auto-watch-classpath` | `true` | 自动监听 `java.class.path` 中的所有目录 |
| `hotreload.debounce` | `400` | 文件事件合并窗口（毫秒，最小 50） |
| `hotreload.log-level` | `INFO` | DEBUG / INFO / WARN / ERROR |
| `hotreload.log-file` | 空 | 追加写入的日志文件路径 |
| `hotreload.status-file` | 空 | 状态文件路径（IDEA 插件与控制接口读取） |
| `hotreload.reset-statics` | `false` | 是否连未变更的静态字段也一并重置初始值 |
| `hotreload.fatjar` | 空 | 显式指定 Spring Boot fat-jar 路径（默认自动探测） |
| `hotreload.control-port` | `0` | 本地 HTTP 控制接口端口（仅 127.0.0.1，0 关闭） |
| `hotreload.control-token` | 空 | 控制接口写操作 token（`X-HotReload-Token` 请求头） |
| `hotreload.build-marker` | 空 | 构建完成 marker 文件；mtime / size 变化后立即结束防抖并 flush |
| `hotreload.fast-restart` | `true` | 需重启类失败时是否自动快速重启 |
| `hotreload.deps-dir` | 空 | 新依赖 jar 投递目录（新 `.jar` 与 `hotreload-deps.txt` 清单热追加） |
| `hotreload.disabled-plugins` | 空 | 禁用插件（逗号 / 分号分隔，如 `spring,ecosystem`） |
| `hotreload.live-reload-port` | `0` | LiveReload（SSE）端口，0 关闭 |

### 结果报告（outcomes）

状态文件的 `outcomes` 记录最近一次 flush 中每个类的处理结果（`className|status|reason`，多项以 `; ` 分隔）；`status` 为 `applied` / `skipped` / `rejected`。`GET /status` 的 `lastReload.outcomes` 与 `GET /last-failure` 返回结构化数组。

### 控制接口与远程调试

- `GET /status`、`GET /last-failure`、`POST /trigger`
- `POST /reload`：推送 class / 资源（base64 JSON）到首个监听目录并触发 rescan
- `POST /invoke`：按类名 / Bean 名直调方法；`POST /groovy`：执行 Groovy 脚本（需 classpath 有 Groovy）
- `GET /sql`、`POST /sql/clear`：查看 / 清空最近 SQL 记录

## 支持清单

| 类型 | 改动 | 状态 |
| --- | --- | --- |
| 类 | 方法体修改 | 支持 |
| 类 | 增删方法 / 字段、接口增删、首次修改父类 | 支持（需 JBR 增强模式） |
| 类 | 再次修改父类、标准 JDK 改层级、删除类文件 | 自动触发 Fast Restart（默认开启） |
| 类 | 静态字段 / 枚举常量 / 存量实例字段刷新、匿名类漂移、JDK 代理、Lambda 对齐、摘要跳过未变类 | 支持 |
| Spring | Bean / 配置 / 事件 / 定时 / MVC 路由 / Bean 注销 / Lifecycle / AOP JDK 代理 | 支持 |
| Spring | Security 过滤链全量重建、Spring Cloud Gateway 路由热刷新 | 支持 |
| Spring | 消息监听器、XXL-JOB / Quartz / PowerJob、OpenFeign / Dubbo、dynamic-datasource、Nacos / Apollo、Hibernate 缓存清理 | 支持 |
| Spring | Web 端口热切（`server.port`） | 支持（Tomcat Connector 热切；非 Tomcat 重建 WebServer 兜底） |
| MyBatis-Plus | Mapper XML / 注解 SQL / TableInfo / typeHandler / 多数据源 / 新增 Mapper 与 Entity | 支持 |
| 生态 | 静态资源、Thymeleaf / FreeMarker、LiveReload、Logback / Log4j2、第三方缓存清理、SQL 监控、Solon / Grails / Quarkus / SAP | 支持 |
| 其它 | Spring Boot fat-jar、新增依赖热加载、应用内快速重启 Fast Restart | 支持 |
| 其它 | 启动期配置、BOOT-INF/lib 内依赖类、标准 JDK 结构热替换（companion class） | 不支持 / 规划中 |

说明：
- 需 JBR：JetBrains Runtime + `-XX:+AllowEnhancedClassRedefinition`（IDEA 插件会自动追加）；标准 JDK 仅支持方法体。
- Fast Restart 可能残留静态状态与旧 ClassLoader 引用，连续超过 3 次需手动重启进程。
- Hibernate 完整实体结构 / 映射变更需重启或 Fast Restart；Solon / Grails / Quarkus / SAP 适配为反射最佳努力。

## 更新日志

### 0.4.2

- 核心引擎：接口增删与首次修改父类（JBR）、静态字段 / 枚举 / 存量实例字段初始化、匿名类漂移迁移、JDK 代理重生成、Lambda 对齐、危险结构安全门、OVERFLOW / 目录重建恢复、build marker、outcomes
- 需重启项：Fast Restart（`java -cp` / `java -jar`）、`server.port` 端口热切、新增依赖热加载、插件开关 `disabled-plugins`
- Spring：Security 过滤链全量重建、Gateway 路由热刷新、AOP JDK 代理、Lifecycle、MVC 参数缓存、Nacos / Apollo 联动、Hibernate 缓存清理
- 生态：MyBatis-Plus 新 Mapper / Entity 自动注册、Kafka / RabbitMQ / JMS / RocketMQ、XXL-JOB / Quartz / PowerJob / Sa-Token、OpenFeign / Dubbo、模板与静态资源、LiveReload、Logback / Log4j2、第三方缓存清理
- 工具链与 IDEA 插件：控制接口 / CLI / MCP 扩展（远程热部署、invoke、Groovy、SQL、find-url）、SQL 监控、PSI 常量联动编译、JBR 语义提示、依赖自动导出、配置 / VM 参数模板、界面重构

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `hotreload-core` | agent 引导、配置 / 日志、目录监听、重定义引擎、插件 API、控制接口、Fast Restart、fat-jar、依赖热加载 |
| `hotreload-plugin-spring` | Spring 热重载：Bean / 配置 / Security / Gateway / 定时 / 事件 / MVC / 端口 / 各生态集成 |
| `hotreload-plugin-mybatis-plus` | MyBatis-Plus：Mapper XML / 注解 SQL / TableInfo / 多数据源 |
| `hotreload-plugin-ecosystem` | 日志配置、模板缓存、第三方库缓存、SQL 监控、Solon / Grails / Quarkus / SAP 适配 |
| `hotreload-dev` | 开发启动器、本地控制 CLI、MCP server |
| `hotreload-agent` | shade 打包的 agent fat-jar |
| `hotreload-idea-plugin` | IntelliJ IDEA 插件（自动挂载、保存编译、依赖导出、工具窗口、配置 / VM 模板） |
| `hotreload-example*` | 纯 Java / Spring Boot / MyBatis-Plus / Web 冒烟示例 |

插件扩展点：

```java
public interface ReloadPlugin {
    String name();
    default void init(PluginEnvironment environment) {}
    default void onClassesRedefined(ClassesRedefinedEvent event) {}
    default void onResourceChanged(ResourceChangedEvent event) {}
    default void onClassFilesAdded(ClassFilesAddedEvent event) {}
}
```

在 `META-INF/services/lab.watt.hotreload.api.ReloadPlugin` 登记实现类即可被自动加载。

## License

[Apache License 2.0](LICENSE)

> AI生成
