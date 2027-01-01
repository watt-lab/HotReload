# HotReload

Java 热重载套件：不重启 JVM，改完编译即生效。

- 许可证：Apache-2.0
- 仓库地址：[Gitee](https://gitee.com/watt-lab/hotreload) ｜ [GitHub](https://github.com/watt-lab/HotReload)
- 当前版本：agent 0.3.0-SNAPSHOT；IDEA 插件 0.4.3

## 特性

### 核心引擎（hotreload-core）

- 方法体热替换；在 JetBrains Runtime（JBR）+ `-XX:+AllowEnhancedClassRedefinition` 下支持增删方法 / 字段、接口增删、首次修改父类
- 匿名内部类序号漂移自动迁移、JDK 动态代理重生成、Lambda 槽位对齐、危险结构安全门、SHA-256 摘要跳过未变类
- 静态字段初始值提取（按基线只更新变更字段）、枚举常量刷新（含构造参数与已有常量字段同步）、存量实例新增字段初始化
- **结构安全门 v2**：删除成员批次外读者分析（JVMS 5.4.3 解析，hits/abstractMissing/dispatchShifted/retargeted/incompatibleAccess/inconclusive 五类判决）、枚举重排/Record 组件/局部类漂移/匿名合成 schema 门、字段类型/static 翻转拒绝
- **InitFix v2**：存量实例新增字段初始化修复——ASM 切片提取 + 效应安全门（白名单纯函数）+ 参数回溯 + 多根共识 + 依赖闭包/Tarjan 成环 + 隐藏 nestmate 伴生类补丁 + 条件写入（`int/long/float/double/引用` 走 Unsafe CAS；`byte/short/char/boolean` 当前为读默认值后普通写，非原子）+ 失败台账（6 类失败码 + TTL 重试）
- **两阶段 Schema-First**：新增实例字段时 Phase A（新结构+旧方法体）→ B（InitFix 补字段）→ C（完整新字节，JIT deopt 屏障），消除读穿窗口；宿主+匿名漂移类原子分组，多 ClassLoader 同名类全部成功才记摘要
- **偏移门**（实验性，默认关闭 `hotreload.offsetgate.enabled=false`）：VarHandle/Atomic*FieldUpdater/Unsafe 偏移持有者扫描 + 布局预测（已实现子孙类/继承字段偏移预测、未知类 fail-closed、包级私有祖先链不抛 IllegalAccessError）
- **Native JVMTI 全堆扫描**：JNI 绑定类（`NativeHeapScannerJni`）已进入 Maven 编译路径；C++/JVMTI 实现已在 Linux x86_64 + OpenJDK 17 + g++ 10.2 实测通过 `NativeHeapScannerNativeCheck`（单类/批量/8 类批量）；Windows x86_64 DLL 已通过 MinGW-w64 交叉编译并在 Wine + Windows JRE 17 下输出 `ALL CHECKS PASSED`（MSVC/真实 Windows 可由 CI 补充验证），按 `native/README.md` 构建后通过 `-Dhotreload.native.scan=true` 开启；默认/不可用时自动回退 `TrackedInstances`
- **注解逃生口**：`@HotReloadInit` / `@HotReloadReinit` 已取消，不实现
- 文件监听 OVERFLOW 全量恢复、目录删除重建恢复、构建 marker 立即触发、逐类 `outcomes` 结果报告
- Fast Restart：需重启类失败时自动关闭 Spring 上下文并用 `RestartClassLoader` 重跑 main（默认开启，支持 `java -cp`、`java -jar`、`java -m module/Main` 与 `@argfile`）
- Spring Boot fat-jar（`BOOT-INF/classes` 解压监听 + jar 重建回放）、新增依赖热加载（`hotreload.deps-dir` + 清单）
- 本地控制接口（`hotreload.control-port`）：`/status`、`/last-failure`、`/trigger`、`/reload`、`/invoke`、`/groovy`、`/sql`、`/sql/clear`、`/stale`、`/diagnose`、`/inspect`，支持 `hotreload.control-token` 鉴权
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

- Logback / Log4j2 配置热重载；Jackson 2 / Jackson 3（Spring Boot 4 `tools.jackson`）/ Fastjson2 / Gson / HuTool / EasyExcel 缓存清理；MapStruct 无运行时静态缓存（守卫安全跳过）
- SQL 监控插件（JDBC 执行耗时与 SQL 记录）；Solon / Grails / Quarkus / SAP Commerce 适配

### 工具链（hotreload-dev）

- CLI `HotReloadCtl`：`status / trigger / last-failure / compile / push / invoke / groovy / sql / find-url / apply / wait / setup / install / stale / diagnose / inspect`
- MCP server（stdio JSON-RPC）：`hotreload_status / trigger / last_failure / push / invoke / groovy / sql / find_url / apply / wait / check_stale / diagnose / inspect`，支持 `--read-only` / `HOTRELOAD_MCP_READONLY=1` 只读模式
- 开发启动器 `HotReloadDev`：监听源码 → 增量编译 / 资源同步 → 带 agent 启动应用
- AI 编码代理接入流程见 [AGENTS.md](AGENTS.md)

### MCP 工具表

MCP server 通过 stdio JSON-RPC 暴露以下工具；`port` / `token` 可选（默认取 `HOTRELOAD_CONTROL_PORT` / `HOTRELOAD_CONTROL_TOKEN`）。只读模式（`--read-only` 或 `HOTRELOAD_MCP_READONLY=1`）拒绝写工具并返回明确错误。

| 工具 | 读写 | 说明 |
| --- | --- | --- |
| `hotreload_status` | 只读 | 查询 agent 状态：版本、pid、重定义模式、监听目录与最近一次重载概要 |
| `hotreload_last_failure` | 只读 | 查询最近一次热重载失败信息：失败类/资源、原因与建议 hint |
| `hotreload_check_stale` | 只读 | 检查已加载类与磁盘/override 字节是否一致，返回 stale 类名、加载器、摘要或原因 |
| `hotreload_diagnose` | 只读 | 结构化失败诊断：last failure、rejected outcomes、failure hints、异常摘要、InitFix ledger 失败记录与重启建议 |
| `hotreload_inspect` | 只读 | 类加载信息、tracked 实例数量、InitFix ledger；可选读取指定实例字段值（异常隔离、敏感信息最小化） |
| `hotreload_find_url` | 只读 | 在本地源码中定位匹配 URL 的 controller 方法与 file:line（不访问网络） |
| `hotreload_trigger` | 写 | 触发一次监听根目录的全量 rescan |
| `hotreload_apply` | 写 | 编译 + 触发 + 等待重载完成，返回 apply_method 摘要 |
| `hotreload_wait` | 写 | 触发 rescan 并等待重载完成（不编译） |
| `hotreload_push` | 写 | 推送本地 .class / 资源文件或目录到运行中的 agent（POST /reload） |
| `hotreload_invoke` | 写 | 调用运行中应用的指定类或 Spring bean 方法（POST /invoke） |
| `hotreload_groovy` | 写 | 在运行中应用内执行 Groovy 脚本（POST /groovy） |
| `hotreload_sql` | 写 | 查看 SQL 记录（clear=false）；`clear=true` 时清理（POST /sql/clear） |

### IDEA 插件（hotreload-idea-plugin）

- 自动挂载 agent、双运行模式（默认结构热更模式：JBR 自动追加 `-XX:+AllowEnhancedClassRedefinition`、`-XX:TieredStopAtLevel=1`、`-XX:ReservedCodeCacheSize=512m`、`-XX:+UseCodeCacheFlushing`，JDK 24+ 自动加 `--sun-misc-unsafe-memory-access=allow`；可切方法体极速模式：不追加增强参数）、非 JBR 一次性提示、设置页「一键启用 JBR 增强模式」（自动使用 IDEA 自带 JBR 运行，无需手动选择项目 SDK 或改启动参数）
- 保存自动编译 Java、资源自动同步输出目录、新增依赖自动导出、常量联动重编译（PSI 引用搜索 + 串行编译）
- 状态栏图标 + 重载数量、工具窗口（最近 200 条历史、逐类 outcomes、窄面板按钮自动换行、可折叠「这些改动需要重启」、「手动重载」）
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

之后每次编译（IDE Build / `mvn compile`）产生新 `.class` 文件即自动热替换。安装 IDEA 插件后无需手写参数：Run / Debug 启动前会自动挂载 agent、追加状态文件参数；结构热更模式（默认）下 JBR 还会自动追加增强参数。

### JBR 兼容性预检与双运行模式

agent 启动阶段会做一次无副作用预检（仅读取 JVM 启动参数与系统属性，不调用 JFR API），结果写入启动日志并经 `GET /status` 的 `runMode` / `warnings` 字段暴露：

- **结构热更模式**（`-XX:+AllowEnhancedClassRedefinition -XX:TieredStopAtLevel=1`，仅 JBR）：增删方法 / 字段、接口增删、首次修改父类。
- **方法体极速模式**（不开启 `AllowEnhancedClassRedefinition`，标准 JDK 即可）：仅改方法体，延迟更低。

预检提示项：

- 非 JBR 却开启增强参数：参数被忽略，仅支持方法体。
- JBR 开启 JFR（`-XX:StartFlightRecording` / `FlightRecorderOptions`）：可能禁用增强重定义，建议关闭 JFR 或改用方法体极速模式。
- JBR + G1GC：JBR-7351 类 CodeCache / 类卸载风险；建议 `-XX:ReservedCodeCacheSize=512m -XX:+UseCodeCacheFlushing`。
- Async Stack Traces（`-XX:+UseAsyncStackTraces`）/ IDEA debugger instrumenting agent：可能与增强重定义冲突，建议关闭或改用方法体极速模式。
- 增强模式已开启但未加 `-XX:TieredStopAtLevel=1`：仅 Debug/INFO 级 JIT drain 尾延迟建议。
- 活动栈帧：JBR 25 实测重定义期间正在执行的方法可继续执行旧方法体，后续调用使用新实现，无需等待调用栈退出。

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
| `hotreload.extra-classpath` | 空 | 类路径覆盖目录（逗号 / 分号分隔）：已加载类来自 jar / fat-jar / 原始 classpath 时，覆盖目录存在同名 `.class` 则优先使用覆盖目录字节进行重定义、安全门与“未变摘要”判断；覆盖目录同时纳入监听并触发重载（等价于 JRebel 的 `rebel.xml` / `extraClasspath`） |
| `hotreload.watch-resources` | 空 | 外部资源目录（逗号 / 分号分隔）：目录中资源文件变化触发资源刷新流程（Thymeleaf / FreeMarker / 静态资源 / 配置读取最新内容后触发现有刷新事件，等价于 JRebel 的 `watchResources`） |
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
| `hotreload.stall-timeout-ms` | `15000` | 单次重载超过该毫秒数仍未结束时输出一次全线程栈（诊断），不中断重载；0 关闭 |
| `hotreload.perf-log` | `false` | 输出逐阶段（防抖/收集/引擎/Phase A/B/C/插件）耗时明细 |
| `hotreload.slow-plugin-ms` | `500` | 单个插件刷新超过该毫秒数时输出 WARN；0 不判定 |

### 结果报告（outcomes）

状态文件的 `outcomes` 记录最近一次 flush 中每个类的处理结果（`className|status|reason`，多项以 `; ` 分隔）；`status` 为 `applied` / `skipped` / `rejected`。`GET /status` 的 `lastReload.outcomes` 与 `GET /last-failure` 返回结构化数组。

### 控制接口与远程调试

- `GET /status`、`GET /last-failure`、`POST /trigger`
- `POST /reload`：推送 class / 资源（base64 JSON）到首个监听目录并触发 rescan
- `POST /invoke`：按类名 / Bean 名直调方法；`POST /groovy`：执行 Groovy 脚本（需 classpath 有 Groovy）
- `GET /sql`、`POST /sql/clear`：查看 / 清空最近 SQL 记录
- `GET /stale`：检查已加载类与磁盘/override 字节是否一致（只读证据）
- `GET /diagnose`：结构化失败诊断（只读证据：last failure、rejected outcomes、failure hints、InitFix ledger）
- `GET /inspect`：只读检视（类加载信息、tracked 实例数量、InitFix ledger，可选字段值）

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
| Spring | Web 端口热切（`server.port`）、`server.compression.*`、`server.tomcat.*` Connector 参数（threads / max-connections / accept-count / timeout / keep-alive） | 支持（Tomcat Connector / ProtocolHandler 热应用与失败回滚；非 Tomcat 重建 WebServer 兜底） |
| MyBatis-Plus | Mapper XML / 注解 SQL / TableInfo / typeHandler / 多数据源 / 新增 Mapper 与 Entity | 支持 |
| 生态 | 静态资源、Thymeleaf / FreeMarker、LiveReload、Logback / Log4j2、第三方缓存清理、SQL 监控、Solon / Grails / Quarkus / SAP | 支持 |
| 其它 | Spring Boot fat-jar、新增依赖热加载、应用内快速重启 Fast Restart | 支持 |
| 其它 | 启动期配置（如 `server.servlet.context-path` 等）、BOOT-INF/lib 内依赖类、标准 JDK 结构热替换（companion class） | 未识别启动期配置不支持热更；BOOT-INF/lib 变化自动触发 Fast Restart；标准 JDK companion class 规划中 |

说明：
- 需 JBR：JetBrains Runtime + `-XX:+AllowEnhancedClassRedefinition`（结构热更模式，IDEA 插件默认）；标准 JDK 仅支持方法体，方法体极速模式不追加增强参数。
- Fast Restart 可能残留静态状态与旧 ClassLoader 引用，连续超过 3 次需手动重启进程。
- Hibernate 完整实体结构 / 映射变更会自动触发 Fast Restart；Solon / Grails / Quarkus / SAP 适配为反射最佳努力。

## 兼容矩阵与支持边界

### JDK 版本

| JDK | 状态 | 说明 |
| --- | --- | --- |
| JDK 17 | 支持（基线） | 构建 `maven.compiler.release=17`，CI 与单测基线 |
| JDK 21 | 支持 | LTS，运行期兼容；结构热更仍依赖 JBR 增强参数 |
| JDK 25 | 支持 | JBR 25 实测可用（IDEA 插件构建需 JDK 25） |
| JDK 8 / 11 | 不支持 | 字节码基线为 17，低版本无法加载 agent 与插件类；不计划回退 |

### Spring / Jackson 版本

| 组件 | 版本 | 状态 | 说明 |
| --- | --- | --- | --- |
| Spring Framework | 6.x（Spring Boot 3） | 支持 | 主流生产版本；Spring 插件与生态插件均有单测覆盖 |
| Spring Framework | 7.x（Spring Boot 4） | 已验证 | 生态插件以 Spring 7.0.9 单测验证模板缓存刷新路径；Jackson 3 清理路径已验证 |
| Jackson | 2.x | 支持 | ObjectMapper / TypeFactory / SerializerCache / DeserializerCache 缓存清理 |
| Jackson | 3.x（`tools.jackson`，Spring Boot 4） | 已验证 | 字段名差异（`_serializationContexts` / `_deserializationContexts`）与 flush 入口已适配并单测覆盖 |

### 生态库缓存清理

| 库 | 缓存清理 | 说明 |
| --- | --- | --- |
| Jackson 2 / 3 | 已实现并单测 | 实例级 + 默认 TypeFactory |
| Fastjson2 / Gson / HuTool / EasyExcel | 已实现并单测 | 见 `ThirdPartyCacheRefresherTest` |
| MapStruct | 守卫安全跳过 | 无运行时静态缓存；生成实现类变更由类重定义覆盖 |
| Forest | 策略待定 | 本地离线仓库无 Forest 依赖，字段名未实测；暂不实现反射清理，避免虚标 |

### 真实脚手架

RuoYi、JeecgBoot、mall 等脚手架**未在仓库内实测**：本仓库单测仅覆盖纯 Java / Spring / MyBatis-Plus / Web 冒烟示例，不伪造上述脚手架的测试结论。真实项目接入前建议先以本仓库示例验证，再按需扩展。

## 更新日志

### 0.4.3

- 核心引擎：结构安全门 v2（删除成员读者分析、枚举重排 / Record / 局部类漂移门）、InitFix v2 与两阶段 Schema-First（存量实例新增字段初始化修复）、偏移门（实验性，默认关闭）、Native JVMTI 全堆扫描（默认关闭，不可用时自动回退）、StallWatchdog 慢重载诊断与重载耗时统计、fat-jar `BOOT-INF/lib` 依赖变更自动检测并触发 Fast Restart（快照优先读取 Zip 元数据、纯依赖变化跳过 classes 解压）、Fast Restart 支持 `-m module/Main` 与 `@argfile`
- JBR 与运行模式：启动预检扩展（JFR / Async Stack Traces / G1GC CodeCache 缓解建议）、双运行模式（结构热更 / 方法体极速）与 VM 参数模板更新；JBR 25 实测活动栈帧不阻塞结构重定义并同步清理提示
- Spring / 生态：配置解析与 Web 端口热切增强、`server.tomcat.*` Connector 参数（threads / max-connections / accept-count / timeout / keep-alive）热应用与失败回滚、Spring Bean 保留与第三方缓存清理增强、Hibernate 实体结构 / 映射变更自动触发 Fast Restart（仅映射注解指纹、懒加载 EMF 基线兜底、flush 收尾后统一调度重启）、Security 过滤链工厂参数解析增强（@Value / Optional / 静态 @Bean / 覆盖方法 / 跨配置类静态链定位）
- 工具链：hotreload-ctl setup / install 与官方 Agent Skill（SKILL.md）安装、MCP server 与 CLI 工具增强
- IDEA 插件：双运行模式设置（中文标签）、设置页与工具窗一键启用 JBR 增强模式（自动使用 IDEA 自带 JBR 运行，自动追加增强参数 / CodeCache 缓解参数 / JDK 24+ Unsafe 警告抑制参数，无需手选 SDK）、预检刷新按钮与中性未启动提示（普通 IDEA Run 的 idea_rt agent 不再误报 Async Stack Traces）、控制端口 / token 配置、方法调用面板（方法发现 / JSON 参数 / 调用历史 / 结果复制）、Agent Skill / MCP 配置安装对话框、精简状态栏与工具窗提示、按运行模式动态展示需重启清单、状态栏点击打开工具窗、菜单入口精简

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
