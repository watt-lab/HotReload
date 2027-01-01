---
name: hotreload
description: 在不重启 JVM 的前提下热替换 Java 类与资源，配合 hotreload-ctl / MCP 工具完成编译、触发与诊断。
---

# HotReload 热重载

HotReload 通过 javaagent + Instrumentation 在运行中的 JVM 内热替换类字节码与资源，
全程不重启进程。本 Skill 指导 AI 编码代理正确使用 hotreload-ctl 与 MCP 工具完成「改代码 → 编译 → 触发 → 验证」闭环。

## 使用原则

- **优先用 `hotreload-ctl apply` 或 MCP `hotreload_apply`**：不要靠猜状态（不要直接 curl / 手写 JSON / 反复 trigger）来判断重载是否成功，统一走 apply 流程拿结构化结果。
- **只读诊断优先**：排查问题先调 `hotreload_check_stale` / `hotreload_diagnose` / `hotreload_inspect`，再决定是否 apply。
- **被拒绝不反复重试**：`refused` 时不要对同一改动反复 apply，JVM 不会因重试而放行，直接走重启路径。

## 何时使用

- 用户改完 Java 源码 / 资源后希望立即生效，而不想重启应用。
- 需要查询运行中 agent 的状态、最近一次重载结果或失败原因。
- 需要诊断「为什么这次热重载没生效 / 被拒绝」。
- 需要只读检视已加载类与 tracked 实例字段。

## 环境要求

- 运行中的应用已通过 `-javaagent:<hotreload-agent.jar>` 启动，并配置
  `-Dhotreload.control-port=<port>`（默认 17865）。
- JBR（JetBrains Runtime）增强模式：结构改动（增删方法/字段、改父类/接口）需要 JBR 并开启
  `-XX:+AllowEnhancedClassRedefinition`；标准 JDK 仅支持方法体级热替换。
- hotreload-ctl / MCP 工具可达控制接口 `http://127.0.0.1:<port>`。

## apply 流程

1. 编译：`hotreload-ctl compile [port] [-- <build command>]`（默认 `mvn -q -DskipTests compile`）。
2. 触发 + 等待：`hotreload-ctl apply [port] [--timeout <ms>] [--json]` 或 MCP `hotreload_apply`。
3. 判定结果：依据 `apply_method` 与退出码决定下一步。

## 退出码 / apply_method 语义

- `hot-swap`（退出码 0）：成功热替换，无需额外操作。
- `no-change`（退出码 0）：无需变更（字节码未变或类未加载），无需操作。
- `fast-restart`（退出码 0）：触发应用内快速重启，等待其完成即可。
- `refused`（退出码 2）：被拒绝需重启（结构改动超出现有能力 / 安全门拒绝）。
- `timeout`（退出码 3）：超时或连接失败，先确认应用在线与控制端口可达。

## 被拒绝不反复重试

- `refused` / 结构改动被拒绝时，**不要**对同一改动反复 apply：JVM 不会因重试而放行，
  应直接走「重启应用」路径。
- `compile-failed`（退出码 1）：先修编译错误，再 apply。
- `timeout`：确认应用进程与控制端口后重试一次；仍超时则排查 agent 是否在线。

## 何时重启

- `refused` 且 hint 含「重启」：停止重试，重启应用。
- 修改父类/接口、增删字段等结构改动在标准 JDK 下：重启应用。
- 热重载多次失败且 ledger 持续记录失败：重启应用并复查改动。

## 只读诊断工具

- `hotreload_check_stale`：检查已加载类与磁盘/override 字节是否一致。
- `hotreload_diagnose`：last failure、rejected outcomes、failure hints、InitFix ledger。
- `hotreload_inspect`：类加载信息、tracked 实例数量、可选字段值。
- 只读模式（`--read-only` / `HOTRELOAD_MCP_READONLY=1`）下写工具被拒绝，仅允许只读工具。

## 构建集成（Maven / Gradle）

HotReload 不强制引入构建插件依赖；优先用 `hotreload-ctl apply` 作为构建后的触发步骤，
可按需复制以下可直接使用的配置（不引入额外 Maven/Gradle 依赖，离线可用）。

### Maven（exec-maven-plugin 触发 apply）

在 `pom.xml` 的 `<build><plugins>` 中加入（仅复用已有插件，不新增 HotReload 专属依赖）：

```xml
<plugin>
  <groupId>org.codehaus.mojo</groupId>
  <artifactId>exec-maven-plugin</artifactId>
  <version>3.1.0</version>
  <executions>
    <execution>
      <id>hotreload-apply</id>
      <phase>compile</phase>
      <goals><goal>exec</goal></goals>
      <configuration>
        <executable>java</executable>
        <arguments>
          <argument>-cp</argument>
          <argument>${settings.localRepository}/lab/watt/hotreload/hotreload-dev/${project.version}/hotreload-dev-${project.version}.jar</argument>
          <argument>lab.watt.hotreload.dev.HotReloadCtl</argument>
          <argument>apply</argument>
          <argument>--port</argument>
          <argument>${hotreload.port}</argument>
        </arguments>
      </configuration>
    </execution>
  </executions>
</plugin>
```

属性 `hotreload.port` 在 `<properties>` 中定义（默认 17865）。运行 `mvn compile` 即编译后触发 apply。
若离线环境缺少 exec-maven-plugin，可直接用命令行：`java -cp hotreload-dev.jar lab.watt.hotreload.dev.HotReloadCtl apply`。

### Gradle（afterEvaluate 触发 apply）

在 `build.gradle` 中加入（仅调用已构建的 jar，不新增依赖）：

```groovy
tasks.named('compileJava') { finalizedBy 'hotreloadApply' }

task hotreloadApply(type: JavaExec) {
  description = '编译后触发 HotReload apply'
  classpath = files(rootProject.layout.buildDirectory.dir('libs/hotreload-dev.jar'))
  mainClass = 'lab.watt.hotreload.dev.HotReloadCtl'
  args = ['apply', '--port', (project.findProperty('hotreload.port') ?: '17865')]
}
```

### 说明

- 插件 goal（如 `hotreload:apply` / `hotreload:install`）需要 `maven-plugin-api` / `maven-plugin-annotations` 等依赖；
  离线环境若缺少这些依赖则不强行引入，避免构建失败。此时以上「命令行 / exec-maven-plugin / Gradle task」方式已覆盖
  编译后触发 apply 的需求，且不破坏既有构建。
- 安装官方 Skill 与 MCP 配置统一用：`java -cp hotreload-dev.jar lab.watt.hotreload.dev.HotReloadCtl setup --project <dir>`。
