# HotReload

Java 热重载套件：不重启 JVM，改完编译即生效。

- 许可证：Apache-2.0
- 当前版本：0.2.0-SNAPSHOT

## 特性（0.2.0）

### 核心 agent（hotreload-core）

- 监听 class 输出目录，`.class` 文件变化后通过 `Instrumentation.redefineClasses` 自动热替换
- 标准 JDK 可修改方法体；在 JetBrains Runtime（JBR）上配合 `-XX:+AllowEnhancedClassRedefinition` 可增删方法/字段
- 整批重定义失败时自动降级为逐个重定义：坏类保留旧字节码并输出告警，不影响同批其它类
- 相同字节码去重；监听目录中的资源文件（xml / yml / properties 等）与新增类文件都会作为事件分发给插件
- 插件 SPI：`lab.watt.hotreload.api.ReloadPlugin`，通过 `ServiceLoader` 自动发现（`init` / `onClassesRedefined` / `onResourceChanged` / `onClassFilesAdded`）

### Spring 插件（hotreload-plugin-spring）

- 自动发现运行中的 `ApplicationContext`（通过 ByteBuddy 给 `AbstractApplicationContext#refresh` 与 `ClassPathBeanDefinitionScanner#doScan` 织入钩子）
- **Bean 刷新**：类重定义后定位使用该类的 Bean，销毁并重建单例（连带依赖它们的 Bean）；`@Configuration` 类变化时其 `@Bean` 产物一并重建
- **配置刷新**：监听 `properties / yml / yaml` 变更，解析成最高优先级的属性源，再只重建真正绑定了变更键的 `@Value` / `@ConfigurationProperties` Bean（占位符 `${key}` 与配置前缀匹配），避免误伤无关 Bean
- **新 Bean 注册**：监听目录中新增的 `@Component` 类（含元注解，如 `@Service`、`@RestController`），注册到容器并立即初始化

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
mvn -q -pl hotreload-example-spring dependency:build-classpath -Dmdep.outputFile=hotreload-example-spring/target/classpath.txt
java -javaagent:hotreload-agent/target/hotreload-agent.jar \
     -Dhotreload.watch=hotreload-example-spring/target/classes \
     -cp "hotreload-example-spring/target/classes;$(cat hotreload-example-spring/target/classpath.txt)" \
     lab.watt.hotreload.examplespring.SpringDemoApp
```

保持进程运行，依次尝试：

1. 改 `DemoService.java` 里 `" v1"` 为 `" v2"` 并重新编译 → 控制台从 `greet=hello v1` 变为 `greet=hello v2`（进程 PID 不变）
2. 改 `target/classes/application.properties` 中 `demo.greeting=hello` 为 `demo.greeting=hi` → `greet=hi v2`
3. 在 `examplespring` 包下新增一个 `@Component` 类并编译 → 日志出现 `new bean registered`，控制台 `newService=off` 变为 `newService=NewService`

## 配置

优先级：内置默认值 < classpath 下的 `hotreload.properties` < `-Dhotreload.*` 系统属性。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `hotreload.watch` | 空 | 监听目录，逗号或分号分隔；不配时依赖 classpath 自动探测 |
| `hotreload.auto-watch-classpath` | `true` | 自动监听 `java.class.path` 中的所有目录 |
| `hotreload.debounce` | `400` | 文件事件合并窗口（毫秒），最小 50 |
| `hotreload.log-level` | `INFO` | DEBUG / INFO / WARN / ERROR |
| `hotreload.log-file` | 空 | 追加写入的日志文件路径 |

## 能力边界

| 场景 | 是否支持 |
| --- | --- |
| 修改已有方法的方法体 | 支持（标准 JDK 即可） |
| 新增/删除方法、新增字段 | 需要 JBR + `-XX:+AllowEnhancedClassRedefinition`；标准 JDK 会被 JVM 拒绝并告警保留旧类 |
| 修改父类 / 接口（超类变化） | JVM 不支持，需重启 |
| `.class` 删除 | JVM 无法卸载已加载类，忽略 |
| 启动期配置（数据源、端口、Flyway 等） | 需重启 |
| Spring Bean 方法体变化 | 支持（类重定义 + Bean 刷新） |
| Spring `@Value` / `@ConfigurationProperties` 配置变更（properties / yml / yaml） | 支持；通过最高优先级属性源 + 只重建绑定键匹配的 Bean |
| 新增 `@Component` / `@Service` 等 Bean 类 | 支持（需在组件扫描包内） |
| Spring `@Bean` 方法定义增删、Spring bean XML 增删 | 暂不支持（后续版本） |
| Spring Boot 可执行 fat-jar（LaunchedClassLoader 运行） | 暂不支持，当前要求应用类与 Spring 在同一个 classpath（IDE 运行 / `java -cp`） |
| 资源文件热生效（Mapper XML 等） | 插件 SPI 已就绪，MyBatis-Plus 插件在 0.3.0 |

提示：JDK 17 可选用 JetBrains Runtime（JBR），启动参数加上 `-XX:+AllowEnhancedClassRedefinition`；agent 启动日志会打印当前处于 `enhanced (JetBrains Runtime)` 还是 `standard JDK` 模式。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `hotreload-core` | agent 引导、配置/日志、目录监听、重定义引擎、插件 API |
| `hotreload-plugin-spring` | Spring 插件：Bean 刷新、配置刷新、新 Bean 注册 |
| `hotreload-agent` | shade 打包的 fat-jar，`Premain-Class: lab.watt.hotreload.agent.HotReloadAgent` |
| `hotreload-example` | 纯 Java 冒烟示例 |
| `hotreload-example-spring` | Spring Boot 4 冒烟示例（Bean 刷新 / 配置刷新 / 新 Bean） |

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

- [x] 0.1.0 核心 agent：类/资源监听 + 类重定义 + 插件 SPI
- [x] 0.2.0 Spring 插件：Bean 刷新、`@Value` / `@ConfigurationProperties` 配置刷新、新 Bean 注册
- [ ] 0.3.0 MyBatis-Plus 插件：Mapper XML 修改 / 新增 / 删除热重载
- [ ] `hotreload-dev`：源码监听 + 增量编译 + 运行快照
- [ ] Spring Boot 可执行 fat-jar 适配

## License

[Apache License 2.0](LICENSE)

> AI生成
