# HotReload IDEA Plugin

HotReload 热重载套件的 IntelliJ IDEA 插件（0.4.3，MVP）。

仓库地址：[Gitee](https://gitee.com/watt-lab/hotreload) ｜ [GitHub](https://github.com/watt-lab/HotReload)

## 功能

- 自动挂载 agent：普通 Run / Debug Java 配置启动前自动追加 `-javaagent:hotreload-agent.jar`，无需按钮或手动改 VM 参数
- JBR 自动开启增强类重定义：检测到 JetBrains Runtime 时追加 `-XX:+AllowEnhancedClassRedefinition`；非 JBR 一次性提示，并展示 JBR / 标准 JDK 状态与语义提示；设置页与工具窗口提供「一键启用 JBR 增强模式」，自动使用 IDEA 自带 JBR 运行，无需手动选择项目 SDK 或修改启动参数
- 保存任意文件自动同步：保存 Java 源码自动增量编译；保存 yml / properties / xml 等资源自动复制到模块输出目录
- 新增依赖自动导出：保存 `pom.xml` / `build.gradle(.kts)` 后同步新增依赖 jar 到 deps 清单（运行配置自动注入 `-Dhotreload.deps-dir`）
- 编译期常量联动重编译：通过 PSI 引用搜索定位引用方并与首次编译串行联动
- 状态与通知：状态栏图标 + 重载数量；失败时弹窗提示并附带原因诊断（需 JBR、再次改父类需重启、不可重定义等）
- 工具窗口：底部 HotReload 窗口显示当前状态、最近 200 条热重载历史（时间 / 状态 / 模式 / 重载或资源 / 逐类 outcomes / 失败与建议）、需重启改动清单与「手动重载」按钮
- 动态 Attach 兜底：启动时漏挂 agent 的 Java 进程，运行期用 Attach API 自动挂载（支持方法体热替换）
- 配置模板：生成 `hotreload.properties` 配置模板与 VM 参数模板
- 设置开关：Settings > Tools > HotReload，启用 HotReload（总开关）、保存 Java 自动编译、常量联动重编译

## 支持的改动

| 类型 | 改动 | 状态 |
| --- | --- | --- |
| 类 | 修改方法体 | 支持 |
| 类 | 增删方法 / 字段、改注解值 | 支持（需 JBR） |
| 类 | 接口增删、首次修改父类（JBR 增强模式） | 支持 |
| 类 | 再次修改父类、标准 JDK 下改父类/接口、删除类文件 | 不支持热替换；自动触发应用内快速重启（Fast Restart，默认开启） |
| Spring | Bean 方法体改动（自动刷新 Bean） | 支持 |
| Spring | @Value / @ConfigurationProperties / properties / yml 修改 | 支持 |
| Spring | 新增 @Component / @Service 类 | 支持 |
| Spring | @Bean 方法增删、bean XML 修改、@Scheduled、@EventListener、MVC 路由、Bean 注销、Security 过滤链、Gateway 路由 | 支持 |
| MyBatis-Plus | Mapper XML 修改 / 语句增删 / 增删文件（失败自动回滚） | 支持 |
| 其它 | 启动期配置 | 不支持 |
| 其它 | 端口变更（`server.port`） | 支持热切（Tomcat Connector，非 Tomcat 重建 WebServer 兜底） |
| 其它 | 新增依赖 | 支持（`hotreload.deps-dir` + deps 清单热追加到 system class loader） |
| 其它 | Spring Boot fat-jar（`java -jar`） | 支持（`BOOT-INF/classes` 解压监听 + jar 重建回放） |
| 其它 | 应用内快速重启（Fast Restart） | 支持（默认开启，支持 `java -cp`、`java -jar`、`java -m module/Main` 与 `@argfile`） |

## 构建

先构建 agent（仓库根目录）：

```bash
mvn -q -DskipTests package
```

再到本目录构建插件（需要本机安装 IntelliJ IDEA 2026.3，Gradle 9.x，JDK 25）：

```bash
gradle buildPlugin
```

产物：`build/distributions/hotreload-idea-plugin-0.4.3.zip`

## 开发环境并运行

```bash
gradle runIde
```

## 兼容性

- 当前仅适配 IntelliJ IDEA 2026.3 (build 263.*)
- 插件内打包 `agent/hotreload-agent.jar`，随 agent 版本更新需要重新构建

> AI生成
