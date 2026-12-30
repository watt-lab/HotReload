# HotReload

Java 热重载套件：不重启 JVM，改完编译即生效。

- 许可证：Apache-2.0
- 仓库地址：https://gitee.com/watt-lab/hotreload（GitHub：https://github.com/watt-lab/HotReload）
- 当前版本：agent 0.3.0-SNAPSHOT；IDEA 插件 0.4.2（MVP）

## 特性（0.3.0）

### 核心 agent（hotreload-core）

- 监听 class 输出目录，`.class` 文件变化后通过 `Instrumentation.redefineClasses` 自动热替换
- **事件队列 OVERFLOW 恢复**：维护监听根目录的文件快照（mtime + size），WatchService 事件队列满溢（OVERFLOW）时对全部根目录做全量 rescan 并 diff，补发丢失的新增/修改/删除事件、递归注册新子目录监听；单路径异常隔离，不再静默丢事件
- **匿名内部类序号漂移迁移**：对比旧类反射结构与新字节码结构，javac 匿名类序号平移时按结构唯一匹配自动迁移（把新 `$1` 的字节改名为旧 `$2` 后重定义，并同步改写宿主类中的匿名类引用）；结构一致走正常重定义；插入新匿名类、映射有歧义或旧匿名类被删等无法迁移时整组跳过并提示重启
- **JDK 动态代理重生成**：被代理接口重定义后，用 `ProxyGenerator` 重新生成同接口集的代理类字节并重定义已加载的 `$Proxy` 类（接口集变化属结构变更，跳过并提示重启；失败只告警不影响主流程）
- **SHA-256 字节码摘要跳过未变类**：类加载时记录 watch 根目录出处字节码的 SHA-256 摘要基线，重编译后字节码未变的类直接跳过重定义；重定义成功后更新基线，失败或外部重定义（如调试器）后忘记基线，确保下次变更仍会重新提交
- **危险结构安全门 / Lambda 对齐**：对结构变更、不可重定义、无法安全迁移等危险场景设安全门（拒绝时保留旧字节码并给出重启提示，避免半更新状态）；Lambda 生成匿名类按结构对齐迁移
- **单次重载结果报告（outcomes）**：每次 flush 为涉及的每个类生成 `applied`（重定义成功）/ `skipped`（未变或未加载等）/ `rejected`（失败）+ 原因/重启提示的条目（由 `RedefinitionResult` 派生，`outcomes` 缺省为空时自动补齐）；日志按批汇总输出（出现 rejected 时 WARN）；状态文件新增单行 `outcomes`（`className|status|reason`，多项以 `; ` 分隔），`GET /status`（`lastReload.outcomes`）与 `GET /last-failure` 同步返回结构化 `outcomes`，原有状态字段与 IDEA 失败通知保持兼容
- **构建完成 marker 触发**：配置 `-Dhotreload.build-marker=<file>` 后轮询该 marker 文件的 mtime/size，构建工具编译完成后写入/更新 marker 即立即结束防抖并 flush 当前 pending 变更（含 class 与资源）；若 marker 先于文件事件到达，则在防抖窗口内记住该信号，后续收到的变更若 marker 更新且晚于变更文件则立即 flush
- **JDK 缓存清理**：类重定义后清理 `java.beans.Introspector`（公开 API `flushFromCaches`）、`java.io.ObjectStreamClass` 序列化描述符缓存与 `java.lang.reflect.Proxy` 代理类缓存（后两者反射访问 + 类存在守卫，需 `--add-opens java.base/java.io`、`java.base/java.lang`，不可用时安全降级为日志）
- **Spring Boot fat-jar 适配**：检测 `java -jar` 场景（`java.class.path` 中 jar 含 `BOOT-INF/classes/`，或 `-Dhotreload.fatjar=<jar>` 显式指定）→ 启动时把 `BOOT-INF/classes/` 解压到临时目录并加入监听根，后台监听原 jar 重建后 diff 回放新增/修改/删除条目，复用现有类重定义与资源事件链路；`BOOT-INF/lib/*.jar` 内依赖类不支持热重载
- **本地控制接口（MCP / CLI 联动）**：配置 `-Dhotreload.control-port=<port>` 后在 `127.0.0.1` 开启 HTTP 控制接口：`GET /status`（版本 / 模式 / 监听根 / 最近重载概要）、`GET /last-failure`（最近失败与建议）、`POST /trigger`（立即对监听根全量 rescan 触发检测）；`hotreload-dev` 提供 CLI `HotReloadCtl <status|trigger|last-failure> [port]` 与基于 stdio JSON-RPC 的 MCP server（工具 `hotreload_status` / `hotreload_trigger` / `hotreload_last_failure`）
- **应用内快速重启（Fast Restart）**：类重定义失败且属于「需重启」类（改父类/接口被拒、标准 JDK 结构变更被拒、不可重定义等）时自动执行进程内快速重启：关闭活跃 Spring 上下文 → 用 `RestartClassLoader`（对输出目录 child-first）重新调用 main，JVM 进程不退出；默认开启（`hotreload.fast-restart=false` 关闭），连续最多 3 次防循环；支持 `java -cp ... MainClass` 与 `java -jar app.jar`（fat-jar 解析 MANIFEST `Main-Class` 重跑 Launcher）启动
- **新增依赖热加载**：配置 `-Dhotreload.deps-dir=<dir>` 后监听该目录，新出现的 `.jar` 与清单文件 `hotreload-deps.txt`（每行一个 jar 绝对路径）声明的 jar 通过 `Instrumentation.appendToSystemClassLoaderSearch` 追加到 system class loader 搜索路径（同路径去重、损坏/半成品自动重试；IDEA 插件保存构建文件后自动导出新增依赖到清单；fat-jar/自定义 ClassLoader 不支持时降级告警）
- **插件开关**：`-Dhotreload.disabled-plugins=spring,ecosystem` 禁用指定插件（按插件 `name()` 匹配，大小写不敏感；被禁用插件不初始化、不接收任何事件回调）
- **目录被删除后重建的监听恢复**：被监听子目录删除再同名重建后自动重新注册监听（并修复 Windows 下「先注册新 key 再取消旧 key」会导致新注册失效丢事件的问题）
- 标准 JDK 可修改方法体；在 JetBrains Runtime（JBR）上配合 `-XX:+AllowEnhancedClassRedefinition` 可增删方法/字段
- 整批重定义失败时自动降级为逐个重定义：坏类保留旧字节码并输出告警，不影响同批其它类
- 相同字节码去重；监听目录中的资源文件（xml / yml / properties 等）与新增类文件都会作为事件分发给插件
- **静态字段初始值提取**：类重定义后解析新类 `<clinit>`，与上次字节码初始值基线比较，只更新初始值真正变化的字段（未变更字段保留运行期修改值），不重跑整个 `<clinit>`（避免静态块副作用）；`resetStatics` 开关控制是否连未变更字段也重置；final static 字段通过 Unsafe 写入；支持方法调用/构造器/静态工厂/字符串拼接等初始化表达式（无法安全求值则跳过并记录日志）
- **枚举常量刷新**：支持带构造参数的枚举（解析 `<clinit>` 实参并匹配构造器实例化新增常量），用 Unsafe 写入 final 常量字段与 `$VALUES`；已有常量的构造参数/业务字段（如 code/desc）变更时同步到原实例且保持对象身份与 ordinal 不变，新增常量排在最后；按 ordinal 持久化时重排需慎用
- 插件 SPI：`lab.watt.hotreload.api.ReloadPlugin`，通过 `ServiceLoader` 自动发现（`init` / `onClassesRedefined` / `onResourceChanged` / `onClassFilesAdded`）

### Spring 插件（hotreload-plugin-spring）

- 自动发现运行中的 `ApplicationContext`（通过 ByteBuddy 给 `AbstractApplicationContext#refresh` 与 `ClassPathBeanDefinitionScanner#doScan` 织入钩子）
- **Bean 刷新**：类重定义后定位使用该类的 Bean，销毁并重建单例（连带依赖它们的 Bean）；`@Configuration` 类变化时其 `@Bean` 产物一并重建
- **配置刷新**：监听 `properties / yml / yaml` 变更，解析成最高优先级的属性源，再只重建真正绑定了变更键的 `@Value` / `@ConfigurationProperties` Bean（占位符 `${key}` 与配置前缀匹配），避免误伤无关 Bean
- **新 Bean 注册**：监听目录中新增的 `@Component` 类（含元注解，如 `@Service`、`@RestController`），注册到容器并立即初始化
- **@Bean 定义增删**：`@Configuration` 类重定义后对比 `@Bean` 方法：新增方法注册 Bean 定义并实例化，删除方法注销定义并销毁单例（类重定义需 JBR）
- **Spring bean XML 修改**：`<beans>` 定义 XML 变更后移除该 XML 的旧 Bean 定义并重新解析，解析失败回滚旧定义
- **@Scheduled 任务**：Bean 重建时只取消当前 Bean 的旧定时任务并按新类重新注册（其它 Bean 的任务不受影响；改 interval、新增 @Scheduled 方法实测生效，类重定义需 JBR）
- **@EventListener**：Bean 重建时摘除旧监听器并重新扫描注册 @EventListener 方法
- **MVC 路由热注册**：新增或删除 Controller 时同步路由；修改已有方法的 @RequestMapping 路径后重新扫描，注册失败时恢复原映射。Agent 启动后通过 Spring API 手动注册的路由会保留。动态附加到已有 Web 应用时，首次后续请求用于发现 Web 上下文并识别已有手动路由；应在首次请求完成后再修改类。与注解生成结果完全相同的手动路由无法可靠区分；非 Web 上下文不适用此发现方式。
- **Bean 注销**：删除类文件或类不再标注 @Component 时，销毁单例并注销 Bean 定义（连带清理路由与监听器）
- **Lifecycle / SmartLifecycle 停启**：刷新/销毁 Bean 时先按 phase 从高到低停止正在运行的 `Lifecycle` / `SmartLifecycle` 旧实例（与容器关闭一致的停止顺序），重建后按 phase 从低到高启动原本运行中的新实例及运行中容器下新增的 autoStartup SmartLifecycle；单个 Bean 失败只告警不影响其它 Bean
- **Spring AOP JDK 动态代理可刷新包装**：识别 InvocationHandler 为 `JdkDynamicAopProxy` 的单例 JDK 代理并原地包装，Bean 重建后更新目标，应用已持有的旧引用继续调用新 Bean 且 `getBean` 返回同一包装对象；实现 `InfrastructureProxy`（存在时）保持事务资源 key 跨重载不变
- **MVC 参数解析缓存清理**：新增/修改 `@RequestParam` / `@RequestBody` / `@ModelAttribute` 等参数相关注解时清理 MVC 参数解析缓存（HandlerMethodArgumentResolver 组合与模型属性等方法级参数元数据缓存），使参数解析改动即时生效
- **Spring 内部缓存清理**（类重定义后清理「按 Class/Method 缓存一次、运行期不刷新」的元数据，按 Spring Framework 7 / Spring Security 7 / Hibernate Validator 9 真实字段访问，使新增/修改的注解即时生效）：
  - 新增 `@Autowired` / `@Resource` 字段、`@PostConstruct` / `@PreDestroy` 方法：清理 `AutowiredAnnotationBeanPostProcessor` 注入点缓存（按变更类移除条目）
  - 修改 `@Transactional` / `@Cacheable` / `@CacheEvict` / `@Async` 注解：清理事务（`attributeCache`）/缓存（`metadataCache`）/异步（`executors`）的方法级解析缓存
  - 修改 `@Aspect` 切面：清理 `BeanFactoryAspectJAdvisorsBuilder` 的 advisor 缓存，就地重建代理链
  - 修改 Security 规则 / 新增 `@PreAuthorize`：清理 Spring Security 7 方法安全表达式/授权管理器缓存
  - 新增 `@ExceptionHandler` / `@InitBinder` / `@ModelAttribute`：清理 `ExceptionHandlerExceptionResolver` 与 `RequestMappingHandlerAdapter` 的方法映射缓存
  - 修改 Hibernate Validator（Jakarta Validation）约束：清理 `ValidatorImpl.beanMetaDataManager` 下的 Bean 元数据缓存
  - 清理 `@Cacheable` / `@CacheEvict` 类缓存：重建受影响 Bean 时主动清空其引用的 `CacheManager` 缓存
  - 清理 `MessageSource` 与 JDK `ResourceBundle` 双层缓存：类重定义与消息资源文件变更（资源变更事件）两条路径均触发清理，修改 `messages.properties` 后即时生效
- **@Scheduled / @TransactionalEventListener 重注册**：类重定义后仅取消当前 Bean 的旧调度任务并按其全部 `@Scheduled`/`@Schedules` 方法重新注册（`@TransactionalEventListener` 随 `@EventListener` 一并重扫）
- **消息监听器重注册**（`@KafkaListener` / `@RabbitListener` / `@JmsListener`）：只停止/移除当前 Bean 的旧 consumer 容器，按各中间件真实注册入口（Kafka `processKafkaListener`/`processMultiMethodListeners`、Rabbit `processAmqpListener`/`processMultiMethodListeners`、JMS 反射对应入口）重新注册；JMS 因本地仓库缺少 spring-jms 依赖仅以类存在守卫的反射路径实现并验证跳过行为
- **配置刷新增强**：`@Value` 原地重绑；删除配置键后回退默认值（跟踪上一版键集合，删除键也触发引用 Bean 重建）；非法值重建失败时保留旧单例并告警
- **dynamic-datasource `@DS` 热刷新**：类重定义后清理 resolver 的 `dsCache` / `dsTransactionalCache` 等解析缓存，`@DS` / `@DSTransactional` 变更下次调用生效；未引入该库的应用安全跳过
- **Security 过滤链完整形态**：兼容混合普通 `@Bean` 的配置类（普通 Bean 仍正常刷新）、链方法首参 `HttpSecurity` 之外的可注入参数（按标准依赖解析）、多配置类各自贡献链、继承父类 `@Bean` 链方法；**全量重建**：链定义增删、顺序变化、自定义排序器、依赖旧链的 Bean 均支持（重建全部 `SecurityFilterChain`，按 `@Order`/`Ordered`/自定义 comparator 排序后原地替换 `FilterChainProxy` 链列表）；仅参数无法解析时告警并提示重启
- **静态资源热更新**：资源变更命中静态资源（`.html .htm .js .css .png .jpg .jpeg .gif .svg .ico .woff .woff2 .ttf .map`，大小写不敏感）时，清理 Spring Web 资源链缓存（`CachingResourceResolver` / `CachingResourceTransformer` 共享的 `spring-resource-chain-cache`）；非静态资源不触发
- **XXL-JOB 任务热注册**：类重定义后按 `@XxlJob` 重新注册 `MethodJobHandler` 并移除旧的同名 handler（只影响当前重定义类，其它任务不受影响）；无 xxl-job 依赖安全跳过（反射访问）
- **RocketMQ 监听器重注册**：`@RocketMQMessageListener` Bean 类重定义后停掉并移除其旧 `DefaultRocketMQListenerContainer`（按监听器实例归属当前 Bean），经 `RocketMQMessageListenerContainerRegistrar#registerContainer` 按新注解重注册；其它 Bean 容器不受影响
- **OpenFeign 客户端热刷新**：`@FeignClient` 接口重定义后，销毁并重建对应 `FeignClientFactoryBean` 代理（顺带清理 Feign 契约 / 子上下文缓存），方法 / 注解变化随新代理生效
- **Dubbo 服务/引用热刷新**：`@DubboService` 重定义后先 `unexport` 旧 `ServiceBean` 再销毁重建（重新 export），`@DubboReference` 对应 `ReferenceBean` 销毁重建；无 Dubbo 依赖安全跳过（反射访问）
- **Spring Cloud Gateway 路由热刷新**：配置文件中的 gateway 属性（4.x 旧前缀 `spring.cloud.gateway.*` / 5.x 新前缀 `spring.cloud.gateway.server.webflux.*`）变更时，原地重绑 `GatewayProperties`（不销毁 Bean，避免运行中的 WebFlux 路由链被替换为孤立实例）并发布 `RefreshRoutesEvent`，让 `CachingRouteLocator` 重新拉取路由；旧前缀键自动镜像一份新前缀供 Gateway 5 绑定

### MyBatis-Plus 插件（hotreload-plugin-mybatis-plus）

- 自动记录运行中的 MyBatis `Configuration`（`org.apache.ibatis.session.Configuration` 构造器钩子），兼容 MyBatis-Plus 的 `MybatisConfiguration`
- **Mapper XML 修改 / 恢复**：监听 mapper XML 变更，移除该 XML 旧映射后在原 `Configuration` 上重解析；解析失败自动回滚并保留旧映射继续服务
- **Mapper XML 新增 / 删除**：新增 XML 自动解析挂载（单 Configuration 时直接生效）；删除 XML 时清理对应映射
- **保护 MyBatis-Plus 注入语句**：只移除 `MappedStatement.resource` 归属该 XML 的语句，`BaseMapper` 注入的 CRUD 语句（`selectById`、`insert` 等）保持不动
- 同步清理该 namespace 的 resultMap / parameterMap / keyGenerator / sqlFragment / cache 缓存，支持重命名与删除语句
- **Mapper 注解 SQL**：`@Select` / `@Insert` 等注解 SQL 随接口类重定义即时重解析（需 JBR，改注解值属结构变更），`BaseMapper` CRUD 语句一并重建
- **实体字段刷新 TableInfo**：改实体字段后重建 MP 表映射（`TableInfoHelper`），并同步重建引用该实体的 `BaseMapper` CRUD 列
- **typeHandler / Interceptor**：`typeHandler` 重定义后在 `TypeHandlerRegistry` 重新注册；`Interceptor` 实例随类热替换自动生效
- **多数据源路由**：按已加载资源 / namespace 归属定位 `Configuration`，单数据源直接挂载，多数据源按归属路由（全新 XML 多数据源无法判定归属时跳过并告警）
- **新增 Mapper 接口 / Entity 自动注册**：新增类文件事件自动识别 `@Mapper` / `BaseMapper` 子接口与 MyBatis-Plus `@TableName` 实体并注册（同批实体先于 Mapper；非目标类安全跳过）

### 生态插件（hotreload-plugin-ecosystem）

- **Logback / Log4j2 配置重载**：资源变更事件匹配 `logback.xml` / `logback-spring.xml` / `log4j2.xml` / `log4j2.properties` 等配置后重配置当前 LoggerContext；Logback 先临时上下文预校验，非法配置保留旧配置并告警；Log4j2 通过反射重配（本地仓库无 `log4j-core`，仅类存在守卫与跳过路径验证）
- **第三方库缓存清理**：类重定义后按类存在守卫清理 Jackson（全局 `TypeFactory` / `DeserializerCache` 与跟踪的 `ObjectMapper` 实例）、Fastjson2 provider、Gson 跟踪实例 `typeTokenCache`、HuTool `BeanDescCache` / `BeanInfoCache`、EasyExcel `ClassUtils` 静态 Map 与线程缓存；缺库或单库失败安全跳过；Gson/ObjectMapper 存活实例通过 ByteBuddy 构造器钩子跟踪（`InstanceTracker`）
- **Thymeleaf / FreeMarker 模板热重载**：资源变更命中 `.html` / `.htm` / `.ftl` 模板文件时，遍历活跃 Spring 上下文清理 Thymeleaf `TemplateEngine`（`ICacheManager.clearAllCaches()`）与 FreeMarker `Configuration` / `FreeMarkerConfigurer` / `FreeMarkerConfigurationFactoryBean` 的模板缓存，修改模板后无需重启；非模板资源不触发清理；模板库与 Spring 均以类存在守卫 + 反射访问（不引入编译期模板依赖），缺库/无活跃上下文安全跳过，单 Bean 清理失败隔离并告警
- **Web 端口变更热切**：配置文件中的 `server.port` 变更时，对 Spring Boot 内嵌 Tomcat 通过 `Connector` 热切（stop → setPort → start），新端口生效、旧端口释放，失败自动回滚旧端口并告警；Tomcat 不可用或非 Tomcat（Jetty/Undertow 等）时回退方案 B：反射重建 `WebServer`（创建/启动新 server → 停旧 → 替换字段 → 发布初始化事件，失败回滚旧 server 并告警）
- **作用域代理刷新修正**：`@Bean` / `@Component` 的 scoped proxy（`@Scope(proxyMode=...)`）刷新时不再被误注销或重建，代理单例保持稳定；`@Lookup` 方法注入、`@Bean` 上的 `@Qualifier` / `@Order` 元数据经测试确认刷新后仍生效
- **Quartz 任务热注册**：重定义类为 Quartz `Job`（或对应 JobDetail/Trigger Bean）时，对活跃 `Scheduler` 中匹配 JobKey 的 Trigger 执行 `rescheduleJob` 重新调度；失败隔离、无 Quartz 安全跳过
- **Sa-Token 注解热刷新**：审计 sa-token-core 1.45（注解策略 `SaAnnotationStrategy` 实时委托 `element.getAnnotation`，无按类/方法缓存）→ 类重定义 + Bean 刷新即可生效；提供类存在守卫的 no-op 刷新入口
- **PowerJob 处理器热注册**：重定义类为 PowerJob `BasicProcessor` 时清理 Worker / ProcessorLoader 中该类缓存条目（含方法处理器静态登记冲突清理），下次加载按新类重建；反射守卫、无 PowerJob 安全跳过
- **配置中心变更联动（Nacos/Apollo）**：为活跃上下文安装 `EnvironmentChangeEvent` 监听，收到变更键后复用配置刷新逻辑（按变更键重建 `@Value` / `@ConfigurationProperties` Bean 与 Gateway 路由）
- **Hibernate 实体缓存清理**：重定义类为 `@Entity` / `@MappedSuperclass` / `@Embeddable` / `@Converter` 时清理 `SessionFactory` 二级缓存与查询解释/计划缓存；完整实体结构或映射变更仍需重启或 Fast Restart

### IDEA 插件（hotreload-idea-plugin）

- **自动挂载**：普通 Run / Debug Java 配置启动前自动追加 `-javaagent:hotreload-agent.jar`（通过 `RunConfigurationExtension`）；检测到 JetBrains Runtime 时自动追加 `-XX:+AllowEnhancedClassRedefinition`，无需按钮、无需手动改 VM 参数
- **保存任意文件自动同步**：保存 Java 源码自动增量编译；保存 yml / properties / xml 等资源自动复制到模块输出目录
- **新增依赖自动导出**：保存 `pom.xml` / `build.gradle(.kts)` 后延迟同步项目模型中的新增依赖 jar 到 `<depsDir>/hotreload-deps.txt` 清单（运行配置自动注入 `-Dhotreload.deps-dir`），agent 侧监听清单并热追加
- **JBR 状态与语义提示**：状态栏 / 工具窗口「增强模式（JBR）/标准 JDK」tooltip 与提示说明 JBR 语义（新增实例字段对已有对象为默认值、类层级变更受 JBR 构建与 GC 影响、再次改父类仍需重启）
- **编译期常量联动重编译**：保存含 `static final` 编译期常量的 Java 文件时，通过 PSI 引用搜索精确找出同项目中真正引用这些常量的 Java 源文件，等待常规编译完成后串行联动编译（不并发发起两次编译）；同名常量 / 注释 / 字符串不误判
- **状态与通知**：状态栏显示「已挂载 / 已热重载 N 个类 / 热重载失败」；失败时弹窗提示并附带原因诊断（需 JBR、再次改父类需重启、不可重定义等）；运行 JDK 非 JetBrains Runtime 时一次性提示
- **工具窗口**：底部 HotReload 窗口显示当前状态、最近 200 条热重载历史（时间 / 状态 / 模式 / 重载或资源 / 失败与建议）、需重启改动清单与「手动重载」按钮（遍历源码根同步资源 + 编译 Java 源文件 + 触发热重载检测，不阻塞 EDT）
- **动态 Attach 兜底**：启动时漏挂 agent 的 Java 进程，在运行期用 Attach API 自动挂载（支持方法体热替换）
- **设置开关**：Settings > Tools > HotReload 提供三个开关：启用 HotReload（总开关）、保存 Java 自动编译、常量联动重编译；总开关关闭时统一禁止自动挂载、保存编译/资源同步、动态 Attach、状态轮询与失败通知及手动重载
- 打包内置 `hotreload-agent.jar`；当前适配 IntelliJ IDEA 2026.3 (build 263.*)
- 构建：先在仓库根 `mvn -q -DskipTests package` 产出 agent，再在插件目录执行 `gradle buildPlugin`（Dev 环境需本机安装 IntelliJ IDEA 2026.3）

## 快速开始

### 构建

需要 JDK 17+ 与 Maven 3.9+：

```bash
mvn -q -DskipTests package
```

产物：`hotreload-agent/target/hotreload-agent.jar`

### 使用

启动时挂上 javaagent，并把要监听的 class 输出目录指给 `hotreload.watch`：

```bash
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=your-app/target/classes \
     -cp "your-app/target/classes:..." com.example.Main
```

之后每次编译（IDE Build / `mvn compile`）产生新的 `.class` 文件，HotReload 会自动热替换，无需重启 JVM。

### 内置示例

纯 Java 示例：

```bash
mvn -q -DskipTests package
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=hotreload-example/target/classes \
     -cp hotreload-example/target/classes \
     lab.watt.hotreload.example.DemoApp
```

Spring Boot 示例（`hotreload-example-spring`）：

```bash
mvn -q -DskipTests package
mvn -q -pl hotreload-example-spring dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=hotreload-example-spring/target/classes \
     -cp "hotreload-example-spring/target/classes;$(cat hotreload-example-spring/target/classpath.txt)" \
     lab.watt.hotreload.examplespring.SpringDemoApp
```

保持进程运行，依次尝试：

1. 改 `DemoService.java` 里 `" v1"` 为 `" v2"` 并重新编译 → 控制台从 `greet=hello v1` 变为 `greet=hello v2`（进程 PID 不变）
2. 改 `target/classes/application.properties` 中 `demo.greeting=hello` 为 `demo.greeting=hi` → `greet=hi v2`
3. 在 `examplespring` 包下新增一个 `@Component` 类并编译 → 日志出现 `new bean registered`，控制台 `newService=off` 变为 `newService=NewService`

MyBatis-Plus 示例（`hotreload-example-mybatis-plus`，H2 内存库）：

```bash
mvn -q -DskipTests package
mvn -q -pl hotreload-example-mybatis-plus dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=hotreload-example-mybatis-plus/target/classes \
     -cp "hotreload-example-mybatis-plus/target/classes;$(cat hotreload-example-mybatis-plus/target/classpath.txt)" \
     lab.watt.hotreload.examplemp.MyBatisPlusDemoApp
```

保持进程运行，把 `target/classes/mapper/UserMapper.xml` 里的 `select 'v1'` 改为 `select 'v2'`：

- 日志出现 `[mybatis] mapper xml reloaded: mapper/UserMapper.xml (...)`，控制台 `tag=v1` 变为 `tag=v2`
- `selectById=alice` 保持正常（BaseMapper CRUD 语句未被误删）
- 把 XML 改坏（例如去掉闭合标签）会看到 `reload failed ... old mappings restored`，服务继续用旧 SQL 工作

## 配置

优先级：内置默认值 < classpath 下的 `hotreload.properties` < `-Dhotreload.*` 系统属性。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `hotreload.watch` | 空 | 监听目录，逗号或分号分隔；不配时依赖 classpath 自动探测 |
| `hotreload.auto-watch-classpath` | `true` | 自动监听 `java.class.path` 中的所有目录 |
| `hotreload.debounce` | `400` | 文件事件合并窗口（毫秒），最小 50 |
| `hotreload.log-level` | `INFO` | DEBUG / INFO / WARN / ERROR |
| `hotreload.log-file` | 空 | 追加写入的日志文件路径 |
| `hotreload.reset-statics` | `false` | 类重定义后是否连未变更的静态字段也一并重置为初始值（默认只更新变更字段） |
| `hotreload.fatjar` | 空 | 显式指定要监听的 Spring Boot fat-jar 路径；不配时自动从 `java.class.path` 探测 |
| `hotreload.control-port` | `0` | 本地 HTTP 控制接口端口（仅绑定 127.0.0.1）；0 表示关闭；供 CLI / MCP 联动使用 |
| `hotreload.status-file` | 空 | 热重载状态 Properties 输出文件路径（供 IDEA 插件与控制接口读取）；为空不输出 |
| `hotreload.build-marker` | 空 | 构建完成 marker 文件路径；为空表示关闭。构建工具写入/更新该文件（mtime 或大小变化）时立即结束防抖并 flush 当前 pending 变更 |
| `hotreload.fast-restart` | `true` | 热重载失败且属于「需重启」类时是否自动执行应用内快速重启（false 关闭） |
| `hotreload.deps-dir` | 空 | 新依赖 jar 投递目录：目录中新出现的 `.jar` 与 `hotreload-deps.txt` 清单声明的 jar 热追加到 system class loader 搜索路径；为空关闭 |
| `hotreload.disabled-plugins` | 空 | 禁用指定插件（逗号/分号分隔，按插件名匹配，如 `spring,ecosystem`）；禁用后不初始化、不收事件 |
| `hotreload.live-reload-port` | `0` | LiveReload（SSE）端口（仅 127.0.0.1）；0 关闭；页面引入 `<script src="http://127.0.0.1:<port>/livereload.js">` 后，资源/模板变更自动刷新浏览器 |
| `hotreload.control-token` | 空 | 控制接口写操作鉴权 token；非空时 `/reload`、`/invoke`、`/groovy`、`/sql/clear` 需带 `X-HotReload-Token` 请求头 |

### 结果报告（outcomes）

状态文件（`hotreload.status-file`）在原有字段（`time` / `seq` / `status` / `mode` / `pid` / `redefined` / `resources` / `failed` / `hints`）基础上新增 `outcomes`，记录最近一次 flush 中每个涉及类的处理结果，单行格式为 `className|status|reason`，多项以 `; ` 分隔：

```
outcomes=a.B|applied|redefined; c.D|rejected|boom；需要 JBR; e.F|skipped|unchanged or not loaded
```

- `status` 取值为 `applied`（重定义成功）、`skipped`（字节码未变、类未加载、漂移无法迁移等）、`rejected`（重定义被拒绝/失败）
- `reason` 为失败原因与重启提示（`rejected` 会合并 `hints` 中对应类的建议），不含换行
- `GET /status` 的 `lastReload.outcomes` 与 `GET /last-failure` 的 `outcomes` 返回结构化数组：`[{"className":"a.B","status":"applied","reason":"redefined"}]`；无状态文件时为 `[]`
- `status` 判定规则保持不变：存在失败为 `failed`，否则 `reloaded`，IDEA 插件既有失败通知不受影响

### 远程热部署与调试接口

`hotreload.control-port` 开启的本地控制接口（仅绑定 `127.0.0.1`）新增：

| 接口 | 说明 |
| --- | --- |
| `POST /reload` | 接收 JSON `{"classes":[{"name":"com.Foo","bytes":"<base64>"}],"resources":[{"path":"mapper/UserMapper.xml","bytes":"<base64>"}]}`，写入首个监听目录后触发 rescan；路径穿越/绝对路径/非法 base64/超大文件返回 400，无监听根返回 503 |
| `POST /invoke` | 调用任意方法：`{"className":"com.Foo","method":"bar","args":["1","x"]}` 或 `{"bean":"beanName","method":"bar","args":[...]}`；支持静态方法、无参构造实例、Spring Bean（反射 SpringContextRegistry）；参数支持 String/基本类型/枚举/null/数组 |
| `POST /groovy` | 反射执行 Groovy 脚本 `{"script":"..."}`；应用 classpath 没有 Groovy 时返回 501 |
| `GET /sql` | 查看最近 SQL 记录（`capacity` 默认 200，新→旧，含 `sql` / `elapsedMs` / `time`） |
| `POST /sql/clear` | 清空 SQL 记录 |

- 鉴权：配置 `hotreload.control-token` 后，上述 POST 写操作需带 `X-HotReload-Token` 请求头，否则 401。
- SQL 监控由 `hotreload-plugin-ecosystem` 的 `SqlMonitorPlugin` 通过 ByteBuddy 织入 JDBC `Connection.prepareStatement/prepareCall` 与 `Statement.execute*` 实现，驱动/代理类差异下可能重复记录，异常静默隔离。
- `hotreload-dev` CLI 新增：`push <路径> [--port p] [--ports p1,p2,...] [--token t]`（支持单文件/目录与多端口集群广播）、`invoke`、`groovy`、`sql [--clear]`、`find-url <url> [源码目录]`（Spring MVC / JAX-RS 路由定位，轻量文本扫描，不支持常量拼接/组合注解）。
- MCP 新增工具：`hotreload_push`、`hotreload_invoke`、`hotreload_groovy`、`hotreload_sql`、`hotreload_find_url`（旧 `hotreload_status` / `hotreload_trigger` / `hotreload_last_failure` 保持兼容）。

## 支持清单

| 类型 | 改动 | 状态 |
| --- | --- | --- |
| 类 | 修改方法体 | 支持 |
| 类 | 增删方法 / 新增字段 | 支持（需 JBR） |
| 类 | 接口增删、首次修改父类（JBR 增强模式） | 支持 |
| 类 | 再次修改父类、标准 JDK 下改父类/接口、删除类文件 | 不支持热替换；触发应用内快速重启（Fast Restart，默认开启）重建上下文 |
| 类 | 静态字段初始值提取（按初始值基线只更新变更字段，不重跑 <clinit>） | 支持（保留运行期值、final static 用 Unsafe、支持方法调用/构造器初始化表达式；resetStatics 开关控制是否重置全部） |
| 类 | 枚举常量刷新（带构造参数新增 / 已有常量字段同步 / $VALUES） | 支持（保留已有常量身份与 ordinal，新增排最后；ordinal 持久化时慎用重排） |
| 类 | 编译期常量联动重编译 | 支持（IDEA 插件通过 PSI 引用搜索确定引用方并与首次编译串行联动编译） |
| 类 | 匿名内部类序号漂移（迁移映射 + 字节码改名 + 宿主类引用改写） | 支持（结构一致正常重定义；序号平移按旧/新结构唯一匹配自动迁移；插入新匿名类/映射有歧义时跳过并提示重启） |
| 类 | JDK 动态代理重生成 | 支持（接口重定义后按同接口集重新生成 `$Proxy` 字节并重定义；接口集变化跳过并提示重启） |
| 类 | JDK 缓存清理（Introspector / ObjectStreamClass / Proxy 代理类缓存） | 支持（Introspector 走公开 API；其余反射 + 类存在守卫，需 `--add-opens java.base/java.io`、`java.base/java.lang`，不可用安全降级） |
| 类 | SHA-256 字节码摘要跳过未变类 | 支持（类加载基线 + 重定义后更新；失败/外部重定义忘记基线） |
| 类 | 危险结构安全门 / Lambda 对齐 | 支持（危险场景拒绝并保留旧字节码 + 重启提示；Lambda 匿名类结构对齐迁移） |
| 类 | 存量实例新字段初始化 | 支持（构造器插桩跟踪实例 + 重定义后常量初值写回；仅跟踪 agent 挂载后创建且仍存活的实例，复杂初始化表达式保守跳过） |
| 类 | 标准 JDK 上增删方法/字段（companion class 伴生类方案） | 规划中（高难度，需字节码级调用方重写 + 框架适配器；调研结论建议观望） |
| Spring | Bean 方法体改动（自动刷新 Bean） | 支持 |
| Spring | @Value / @ConfigurationProperties / properties / yml 修改 | 支持（已测试简单 YAML 的 @Value 更新及已跟踪键或文件删除） |
| Spring | 新增 @Component / @Service 类 | 支持 |
| Spring | @Bean 方法增删、bean XML 修改 | 支持（@Bean 增删需 JBR） |
| Spring | @Scheduled 改间隔 / 新增任务、@EventListener 增改 | 支持（仅重注册当前 Bean，需 JBR 的类重定义） |
| Spring | MVC Controller 新增、删除及已有 @RequestMapping 路径修改 | 支持（路径修改已使用 JBR 验证） |
| Spring | Lifecycle / SmartLifecycle 停止与重启 | 支持（按 phase 排序停启，仅当前刷新 Bean） |
| Spring | Spring AOP JDK 动态代理可刷新包装 | 支持（原地更新目标，旧引用继续有效；保持 InfrastructureProxy 资源 key） |
| Spring | MVC 参数解析缓存清理（参数相关注解改动） | 支持（参数解析器组合与模型属性元数据缓存） |
| Spring | 删除类或去掉 @Component 时 Bean 注销 | 支持 |
| Spring | 新增 @Autowired/@Resource、@PostConstruct/@PreDestroy、@Transactional/@Cacheable/@Async 注解改动 | 支持（Spring 7 真实字段缓存清理） |
| Spring | 修改 @Aspect 切面、@PreAuthorize 安全规则 | 支持（Spring 7 / Security 7 缓存清理） |
| Spring | 新增 @ExceptionHandler/@InitBinder/@ModelAttribute | 支持（缓存清理） |
| Spring | 修改 Hibernate Validator 约束 | 支持（jakarta.validation 与 Spring 7 字段缓存清理） |
| Spring | 清理 @Cacheable/@CacheEvict 类缓存 | 支持 |
| Spring | 修改 messages.properties（MessageSource + ResourceBundle 双层缓存） | 支持（类重定义 + 资源变更事件触发，Spring 7 字段适配） |
| Spring | @Scheduled / @TransactionalEventListener 重注册 | 支持（仅当前 Bean 取消重注册，三参 processScheduled，需 JBR 的类重定义） |
| Spring | @KafkaListener / @RabbitListener / @JmsListener 重注册 | 支持（Kafka/Rabbit 真实注册入口，仅停当前 Bean 旧容器；JMS 反射路径按类存在守卫） |
| Spring | 配置刷新增强（@Value 重绑 / 删除键回退默认值 / 非法值保留旧值） | 支持 |
| MyBatis-Plus | Mapper XML 修改 / 语句增删（失败自动回滚） | 支持 |
| MyBatis-Plus | 新增 / 删除 Mapper XML 文件 | 支持（多数据源按归属路由） |
| MyBatis-Plus | Mapper 注解 SQL（@Select/@Insert 等，改注解值需 JBR） | 支持 |
| MyBatis-Plus | 实体字段刷新 TableInfo + BaseMapper CRUD 列同步 | 支持（需 JBR 改字段） |
| MyBatis-Plus | typeHandler / Interceptor Configuration 级注册热更新 | 支持 |
| MyBatis-Plus | BaseMapper CRUD 注入语句 | 保留 |
| IDEA 插件 | 普通 Run/Debug 自动挂载 agent（漏挂时动态 Attach 兜底） | 支持（无按钮） |
| IDEA 插件 | 保存 Java 自动编译；保存 yml / properties / xml 自动同步到输出目录 | 支持 |
| Spring | dynamic-datasource `@DS` / `@DSTransactional` 变更 | 支持（清理 resolver dsCache / dsTransactionalCache） |
| Spring | Security 过滤链：混合 Bean 配置类 / 链方法额外可注入参数 / 多配置类与继承 / 链定义增删与顺序变化 | 支持（全量重建：定义增删、顺序变化、自定义排序器均支持，普通 Bean 仍刷新；仅参数无法解析提示重启） |
| Spring | 静态资源热更新（html / js / css 等资源变更清理资源链缓存） | 支持（清理 CachingResourceResolver / CachingResourceTransformer 共享缓存） |
| Spring | XXL-JOB `@XxlJob` 任务热注册 | 支持（反射守卫，无 xxl-job 依赖安全跳过） |
| Spring | RocketMQ `@RocketMQMessageListener` 监听器重注册 | 支持（停旧容器并按新注解重注册，仅当前 Bean） |
| Spring | OpenFeign `@FeignClient` 客户端热刷新 | 支持（重建 FeignClientFactoryBean 代理） |
| Spring | Dubbo `@DubboService` / `@DubboReference` 热刷新 | 支持（反射守卫，无 Dubbo 依赖安全跳过；仅桩验证未真机实测） |
| Spring | Spring Cloud Gateway 路由配置热刷新（`spring.cloud.gateway.routes` 等） | 支持（原地重绑 GatewayProperties + 发布 RefreshRoutesEvent；兼容 4.x/5.x 前缀） |
| 工具 | CLI / MCP 联动（status / trigger / last-failure） | 支持（`hotreload.control-port` 开启本地 HTTP 控制接口） |
| 工具 | 远程热部署（class/资源推送） | 支持（`POST /reload` + CLI `push`/`--ports` 集群广播 + MCP `hotreload_push`；可选 `hotreload.control-token` 鉴权） |
| 工具 | 调试工具链（方法直调 / Groovy / SQL 监控 / HTTP URL 定位） | 支持（`/invoke`、`/groovy`（需 classpath 有 Groovy）、`/sql`（SqlMonitorPlugin JDBC 钩子）、CLI `invoke/groovy/sql/find-url`、MCP 对应工具） |
| 工具 | 单次重载结果报告 outcomes（状态文件 + 控制接口） | 支持（applied / skipped / rejected + 原因/重启提示，兼容旧字段与 IDEA 通知） |
| 工具 | 构建完成 marker 立即触发 flush | 支持（`hotreload.build-marker` 轮询 mtime/size；marker 先到则在防抖窗口内记住信号） |
| MyBatis-Plus | 新增 `@Mapper` / `BaseMapper` 子接口 / `@TableName` 实体自动注册 | 支持（新增类文件事件，同批实体先于 Mapper） |
| 生态 | Logback 配置重载（logback.xml / logback-spring.xml） | 支持（坏配置保留旧配置并告警） |
| 生态 | Log4j2 配置重载（log4j2.xml / properties 等） | 支持（反射守卫；本地无 log4j-core 依赖未实测） |
| 生态 | 第三方库缓存清理（Jackson / Fastjson2 / Gson / HuTool / EasyExcel） | 支持（类存在守卫，缺库安全跳过；Gson/ObjectMapper 实例跟踪） |
| 生态 | Thymeleaf / FreeMarker 模板热重载（`.html` / `.htm` / `.ftl` 资源变更清理模板缓存） | 支持（反射守卫；非模板资源不触发，缺库/无上下文安全跳过） |
| 生态 | SQL 监控（JDBC 执行耗时与 SQL 记录，`GET /sql`） | 支持（ByteBuddy 反射/织入 JDBC Statement；驱动差异或代理类可能重复记录，失败安全跳过） |
| 生态 | Solon / Grails / Quarkus / SAP Commerce 适配 | 支持（反射最佳努力：Solon Bean/类型缓存清理、Grails MetaClass 与 GrailsApplication 缓存清理、Quarkus Arc/ConfigUtils 缓存清理、SAP Registry/typeSystem 缓存清理；缺库或版本差异安全跳过） |
| 监听 | WatchService OVERFLOW 事件队列满溢恢复 | 支持（全量快照 diff 补发 CREATE/MODIFY/DELETE，新子目录自动注册监听） |
| IDEA 插件 | 状态栏、失败通知、原因诊断、底部工具窗口、需重启清单、手动重载 | 支持 |
| IDEA 插件 | Settings > Tools > HotReload 三开关（启用 / 保存自动编译 / 常量联动） | 支持（总开关关闭时所有自动化路径短路） |
| IDEA 插件 | 非 JBR 运行 JDK 提示 | 支持（按项目/JDK 去重，一次性提示） |
| Spring | Web 端口热切（`server.port` 变更） | 支持（Tomcat 用 Connector 热切，失败回滚旧端口；非 Tomcat 回退重建 WebServer） |
| Spring | Quartz `Job` 重调度 | 支持（对活跃 Scheduler 中匹配 JobKey 的 Trigger 执行 `rescheduleJob`） |
| Spring | Sa-Token 注解刷新 | 支持（审计无缓存，类重定义 + Bean 刷新即生效；带类存在守卫 no-op 入口） |
| Spring | PowerJob `BasicProcessor` 处理器热注册 | 支持（反射守卫清理 Worker/ProcessorLoader 缓存条目） |
| Spring | 配置中心（Nacos/Apollo）变更联动 | 支持（监听 `EnvironmentChangeEvent`，按变更键重建受影响 Bean 与 Gateway 路由） |
| Spring | Hibernate 实体缓存清理（`@Entity` 等重定义） | 支持（二级缓存 + 查询解释/计划缓存；实体结构/映射变更仍需重启） |
| 其它 | 新增依赖热加载（`hotreload.deps-dir` 投递 jar / `hotreload-deps.txt` 清单） | 支持（`appendToSystemClassLoaderSearch`；IDEA 插件保存构建文件后自动导出新增依赖；fat-jar/自定义 ClassLoader 不支持） |
| 工具 | LiveReload（SSE：`/livereload.js` + `/livereload/events`） | 支持（`hotreload.live-reload-port` 开启；资源/模板变更后浏览器自动刷新） |
| 工具 | CLI `compile`（先构建再触发重载）/ `invoke`（方法直调验证） | 支持（`HotReloadCtl compile [-- <cmd>]`、`invoke <bean> <method> [args]`） |
| 其它 | 启动期配置 | 不支持 |
| 其它 | Spring Boot 可执行 fat-jar（`java -jar`）热重载 | 支持（`BOOT-INF/classes` 解压到临时目录监听 + 原 jar 重建 diff 回放；`BOOT-INF/lib` 内依赖类不支持） |
| 其它 | 应用内快速重启（Fast Restart） | 支持（默认开启；需重启类失败时自动关闭 Spring 上下文并用 RestartClassLoader 重跑 main；支持 `java -cp` 与 `java -jar`；最多连续 3 次） |

说明：

- 需 JBR：JetBrains Runtime + `-XX:+AllowEnhancedClassRedefinition`（IDEA 插件检测到 JBR 会自动加）；标准 JDK 只能改方法体，被拒绝时保留旧类并告警。
- Spring Security 过滤链热重建支持默认 `@Configuration` 和 `@Configuration(proxyBeanMethods = false)` 中声明的 `SecurityFilterChain(HttpSecurity)` 方法；配置类可同时声明普通 `@Bean`（普通 Bean 仍按 Bean 刷新机制更新）；链方法首参 `HttpSecurity` 之外支持额外可注入参数（按 BeanFactory 标准依赖解析，唯一可解析才重建）；支持多配置类各自贡献链及继承父类 `@Bean` 链方法。请求先经过过滤器一次后，才可热更新；多条过滤链仅在启动时的链定义与排序元数据可验证且未变化时，支持更新已有链的规则并保持原顺序；新增、删除、顺序变更、额外参数无法解析及自定义依赖排序器需重启。Agent 会让更新后通过 Spring `getBean` 获取过滤链的调用返回当前生效的链，但不会替换 Spring 单例注册表中的原对象或迁移其生命周期；之前保存的引用仍指向原对象。发现其他应用 Bean 依赖该链时，跳过更新并提示重启。动态附加时必须在修改配置类之前先处理一次 Web 请求，才能捕获基准。其他配置形式提示重启。类本身可能已经被 JVM 重定义，因此重建失败保留过滤链引用不等于完整回滚安全策略。
- Spring Boot 可执行 fat-jar（`java -jar`）通过解压 `BOOT-INF/classes/` 到临时目录监听、并在原 jar 重建后 diff 回放实现热重载（也可用 `-Dhotreload.fatjar=<jar路径>` 显式指定）；`BOOT-INF/lib/*.jar` 依赖 jar 内的类不支持热重载。
- Fast Restart 支持 `java -cp ... MainClass` 与 `java -jar app.jar`（fat-jar 解析 `Main-Class` 重跑 Launcher，前提是原 jar 已重建）；旧非 daemon 线程、静态状态、旧 ClassLoader 引用可能残留；连续重启超过 3 次后需手动重启进程。
- 存量实例新字段初始化仅覆盖 agent 挂载后通过构造器插桩跟踪到的存活实例，且只回放可静态求值的常量初值；复杂构造器/方法调用/分支初始化保守跳过（新字段保持 JVM 默认值）；动态 attach 之前创建的对象、未跟踪类的对象不会补初值。
- Groovy 脚本执行依赖应用 classpath 已引入 Groovy（否则 `/groovy` 返回 501）；SQL 监控依赖驱动类被 ByteBuddy 成功织入，失败只记录 debug 日志不影响应用；Solon/Grails/Quarkus/SAP 适配均为反射最佳努力实现，框架内部字段变化时可能跳过。
- AI 编码代理接入流程（编译 → 等重载 → 用 MCP / CLI 查状态与失败）见仓库根 [AGENTS.md](AGENTS.md)。
- 已实测：方法体、Spring Bean 刷新、@Value properties、新 @Component 注册、Mapper XML 修改与回滚、IDEA 插件自动挂载与保存即编译；未实测项见上表标注。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `hotreload-core` | agent 引导、配置/日志、目录监听、重定义引擎、插件 API |
| `hotreload-plugin-spring` | Spring 插件：Bean 刷新、配置刷新、新 Bean 注册 |
| `hotreload-plugin-mybatis-plus` | MyBatis-Plus 插件：Mapper XML 修改 / 新增 / 删除热重载与回滚 |
| `hotreload-plugin-ecosystem` | 生态插件：Logback/Log4j2 配置重载、第三方库缓存清理、SQL 监控插件、Solon/Grails/Quarkus/SAP 适配 |
| `hotreload-dev` | 命令行工具：开发启动器（HotReloadDev：监听源码 → 增量编译/资源同步 → 带 agent 启动应用）、本地控制 CLI（HotReloadCtl）、MCP stdio server（HotReloadMcpServer） |
| `hotreload-agent` | shade 打包的 fat-jar，`Premain-Class: lab.watt.hotreload.agent.HotReloadAgent` |
| `hotreload-example` | 纯 Java 冒烟示例 |
| `hotreload-example-spring` | Spring Boot 4 冒烟示例（Bean 刷新 / 配置刷新 / 新 Bean） |
| `hotreload-example-mybatis-plus` | Spring Boot 4 + MyBatis-Plus 3.5.17 + H2 冒烟示例（Mapper XML 热重载） |
| `hotreload-example-web` | Spring Boot 4 Web 冒烟示例（MVC 路由、@EventListener、Bean 注销） |
| `hotreload-idea-plugin` | IntelliJ IDEA 插件（自动挂载 agent、保存自动编译、设置页） |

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

在 `META-INF/services/lab.watt.hotreload.api.ReloadPlugin` 中登记实现类即可被自动加载。

## 路线图

已完成：

- [x] 核心 agent：类/资源监听 + 类重定义 + 插件 SPI + `hotreload-dev` 命令行
- [x] Spring 插件：Bean 刷新、配置刷新、新 Bean 注册、Bean 注销、事件/定时/MQ 监听、MVC 路由（含改路径）、Security 过滤链（受限配置）、内部缓存清理
- [x] MyBatis-Plus 插件：Mapper XML / 注解 SQL、实体 TableInfo、typeHandler、多数据源路由
- [x] IDEA 插件：自动挂载、保存即编译、资源同步、状态与历史、常量联动重编译（PSI 引用搜索 + 串行编译）
- [x] IDEA 插件完善：三开关与统一禁用短路、需重启清单、非 JBR 提示、手动重载
- [x] 引擎增强：静态字段、枚举常量
- [x] 0.5 热重载补齐：Security 过滤链完整形态、新增 Mapper/Entity 自动注册、dynamic-datasource @DS
- [x] 0.6 生态资源热重载：Logback/Log4j2、Jackson/Fastjson2/Gson/HuTool/EasyExcel 缓存清理
- [x] 0.5 后续（P0 部分）：WatchService OVERFLOW 全量恢复、Thymeleaf/FreeMarker 模板热重载
- [x] 0.5 后续：代理类与匿名内部类（序号漂移迁移 + JDK 动态代理重生成）、JDK 缓存清理（Introspector / ObjectStreamClass / Proxy）
- [x] 0.8 Spring Boot fat-jar 适配（BOOT-INF/classes 解压监听 + jar 重建 diff 回放）
- [x] 0.9 发布 JetBrains Marketplace（已上架）
- [x] 0.10 候选项热重载：静态资源热更新、XXL-JOB 任务热注册、RocketMQ 监听器重注册、OpenFeign 客户端热刷新、Dubbo 服务/引用热刷新、MCP/CLI 联动、Spring Cloud Gateway 路由热刷新
- [x] 需重启项补齐：应用内快速重启（Fast Restart）、Web 端口变更热切、新增依赖热加载（deps-dir）、目录被删重建监听恢复、scoped proxy 刷新修正
- [x] 观察项与借鉴项：Fast Restart `-jar`、非 Tomcat 端口兜底（重建 WebServer）、IDEA 新增依赖自动导出、agent 插件开关（disabled-plugins）、Quartz/Sa-Token/PowerJob/Hibernate 缓存清理、Nacos/Apollo 配置中心联动、LiveReload、CLI compile，以及 JBR 语义提示
- [x] 0.11 重载体验增强：outcomes 逐类结果报告、build marker 立即 flush、SHA-256 字节码摘要跳过未变类、Spring Lifecycle/SmartLifecycle 停启、AOP JDK 代理可刷新包装、MVC 参数解析缓存清理
- [x] 0.12 底层与工具链补齐：存量实例新字段初始化、危险结构安全门、Lambda 槽位对齐、远程热部署（/reload + CLI/MCP push）、调试工具链（invoke / groovy / SQL 监控 / find-url）、Solon/Grails/Quarkus/SAP 适配、IDEA 插件 VM 参数与配置模板

规划中：

- [ ] 远期：标准 JDK 结构热替换（companion class）——调研结论建议长期观望、暂不投入自研（需编译器协同改写调用方且反射不可见）

## License

[Apache License 2.0](LICENSE)

> AI生成
