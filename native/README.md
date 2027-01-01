# native/ — 原生 JVMTI 全堆扫描（WS-E / Phase 5）

`NativeHeapScanner` 的 JNI/JVMTI C++ 实现。**JNI 绑定类（`NativeHeapScannerJni`）已移入
Maven 编译路径**（`hotreload-core/src/main/java/lab/watt/hotreload/core/redefine/`），随 agent jar
打包；本目录仅保留 C++ 源码，**默认 Maven 构建不编译 C++**，离线 `mvn -o test` 不依赖它。
无 native 库时 Java 侧自动回退 `TrackedInstances`。

## 目录结构

```
native/
├── CMakeLists.txt                                  # 跨平台构建脚本
├── README.md                                       # 本文件
└── src/main/cpp/
    ├── native_heap_scanner.cpp                     # JNI/JVMTI 实现
    └── native_heap_scanner.h                      # JNI 导出声明
```

## 实现状态

| 项 | 状态 |
|---|---|
| `NativeHeapScanner` 接口 + 回退实现（core） | 已交付，进入默认测试链路 |
| JNI 绑定类 + C++ 实现 | 已交付（回调打 tag + `GetObjectsWithTags` 取回对象） |
| C++ 编译验证 | Linux x86_64 + OpenJDK 17 + g++ 10.2 已实测通过（`ALL CHECKS PASSED`，含 8 类批量）；Windows x86_64 已通过 MinGW-w64 GCC 12 交叉编译（导出符号齐全，仅依赖 `KERNEL32.dll`/`msvcrt.dll`），并在 Wine + Windows Temurin JRE 17.0.21.1 下运行 `NativeHeapScannerNativeCheck` 输出 `ALL CHECKS PASSED`；MSVC 真实 Windows 构建仍可由 CI 补充验证 |
| Agent_OnLoad 能力申请 | 以 `-agentpath` / `-agentlib` 加载时在 OnLoad 阶段申请 `can_tag_objects`；live 阶段兜底 `AddCapabilities` + `GetCapabilities` |
| Native 验证 | `NativeHeapScannerNativeCheck`（CI 专用，断言 JVMTI 枚举到未被 TrackedInstances 追踪的存活实例；Linux 实测单类/批量/8 类批量，Windows DLL 在 Wine + Windows JRE 17 下单类/批量通过） |

## 前置条件：JDK 头文件（JDK 17+）

JNI/JVMTI 实现依赖 JDK 自带的 `jni.h` / `jvmti.h`，**不随仓库分发**：

- 设置 `JAVA_HOME` 指向 JDK 17 或更高版本（`include/jni.h`、`include/jvmti.h`、
  以及平台子目录 `include/win32` / `include/linux` / `include/darwin`）；
- CMake 脚本会校验 `JAVA_HOME/include/jni.h` 存在，缺失直接报错；
- JDK 8 及以下没有 `jvmti.h` 的完整能力集，不建议用于构建本库。

## 构建（跨平台）

通用命令（三平台一致）：

```bash
export JAVA_HOME=/path/to/jdk-17+        # Windows 用 set JAVA_HOME=...
cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build --config Release
```

各平台工具链要求与产物：

| 平台 | 编译器 | 产物 |
|---|---|---|
| Windows | MSVC（VS Developer Command Prompt）或 MinGW-w64 GCC | `build/lib/hotreload_native.dll` |
| Linux | GCC / Clang（`build-essential` / `gcc`） | `build/lib/libhotreload_native.so` |
| macOS | Xcode Command Line Tools（Clang） | `build/lib/libhotreload_native.dylib` |

Windows 提示：

- 用 MSVC 时请在 “x64 Native Tools Command Prompt for VS” 中执行，保证 `cl` 在 PATH；
- 用 MinGW 时把 GCC 的 `bin` 加入 PATH 即可（CMake 会自动选 MinGW 生成器）；
- 产物目录固定为 `build/lib/`，与 `java.library.path` 对齐。

## Java 24+ 注意事项：`--enable-native-access`

Java 24 起（JEP 472，strongly encapsulate JNI internal APIs）默认禁止 JNI 代码反射访问
JDK 内部 API。本库**只使用公开入口**：`JNIEnv`/`JavaVM` 标准函数、`GetEnv` 获取
`jvmtiEnv`、`jvmti.h` 公开 API，因此默认封装下即可加载运行。

但以下场景需要在启动参数追加 `--enable-native-access=ALL-UNNAMED`：

- agent 或宿主代码通过 `sun.misc.Unsafe`、内部 JDK API 等方式被 native 层反射访问；
- 未来版本若需访问 `jdk.internal` 等内部 API（当前实现不需要）；
- 以 `-agentlib` 加载本库且 agent 代码涉及内部 API 时。

示例：

```bash
java --enable-native-access=ALL-UNNAMED \
     -Dhotreload.native.scan=true \
     -Djava.library.path=build/lib \
     -agentlib:hotreload_native ...
```

## 集成到 agent

JNI 绑定类已在 Maven 编译路径内（`hotreload-core/src/main/java`），随 agent jar 打包。
构建 C++ 产物后只需：

1. 把构建产物（`hotreload_native.dll` / `libhotreload_native.so` / `libhotreload_native.dylib`）
   放到 JVM 可加载路径（`-Dhotreload.native.library=<path>`、`java.library.path`、agent jar 同级目录，
   或按 OS 命名放入 `Windows/x64`、`Linux/x64`、`Mac` 等专用目录后由加载代码定位）；
2. 运行时开启：`-Dhotreload.native.scan=true`（默认关闭，走回退）。

## 回退与 fail-closed

- 库缺失 / JVMTI 不可用 / `can_tag_objects` 能力缺失 / 迭代或取回失败 →
  native 侧返回 null 或 `available()=false`，Java 侧自动回退
  `TrackedInstances.snapshotFor` 并记录一次日志；
- 回退路径与 WS-B 行为完全一致，**无 native 环境启动不会失败**；
- 批量扫描失败时按类回退，保证部分结果可用；
- native 失败不向上抛异常，绝不影响主流程。

## 设计说明

- **堆回调不传对象**：JVMTI 的 `IterateOverInstancesOfClass` 回调只给 `class_tag` /
  `size` / `tag_ptr`，不给 `jobject`。因此实现统一采用“回调内给对象打 tag →
  `GetObjectsWithTags` 取回真实对象引用”，回调内零 JNI 调用，无局部引用表溢出风险；
- 单类扫描：`IterateOverInstancesOfClass`（规范语义：**含直接实例与全部子类实例**，
  与 `TrackedInstances.snapshotFor` 的“含已跟踪子类”对齐）；
- 批量 API：逐类执行 `IterateOverInstancesOfClass` 后按输入顺序组装 `Object[][]`；
  不使用跨类 class_tag 合并遍历（实测 JDK 17 上 `SetTag(jclass)` 不会反映到
  `IterateThroughHeap` 回调的 `class_tag`，合并路径会误返回空结果）；
- **能力申请**：`SetTag` / `GetObjectsWithTags` / 堆迭代均需 `can_tag_objects`。
  live 阶段会尽力 `AddCapabilities`（部分 JVM 仅允许 OnLoad 授予），失败则查询
  `GetCapabilities`；仍不可用即 fail-closed。生产部署建议以 `-agentpath` / `-agentlib`
  方式在 `Agent_OnLoad` 中申请 `can_tag_objects`；
- **资源释放**：`GetObjectsWithTags` 返回的数组用 `Deallocate` 释放；对象 tag 遗留无害
  （下次扫描会覆写）。

## 验证（不进入默认测试链路）

默认 `mvn -o test` 只覆盖回退路径（见 core 侧 `NativeHeapScannerTest`）。

构建 native 库后，用 `NativeHeapScannerNativeCheck` 验证 JVMTI 真正可用（断言枚举到未被
TrackedInstances 追踪的存活实例，证明不是回退路径）。用 `-agentpath` 加载 native 库以触发
`Agent_OnLoad` 申请 `can_tag_objects` 能力：

```bash
# 编译 core 测试类
mvn -B -pl hotreload-core -am -DskipTests test-compile

# Windows（PowerShell）：$dll 为构建出的 hotreload_native.dll 绝对路径
$dll = Get-ChildItem native/build -Recurse -Filter hotreload_native.dll | Select-Object -First 1
java "-agentpath:$($dll.FullName)" "-Dhotreload.native.scan=true" "-Djava.library.path=$($dll.Directory.FullName)" `
     -cp "hotreload-core/target/classes;hotreload-core/target/test-classes" `
     lab.watt.hotreload.core.redefine.NativeHeapScannerNativeCheck

# Linux（bash）：$so 为构建出的 libhotreload_native.so 绝对路径
so=$(find native/build -name 'libhotreload_native.so' | head -n 1)
java "-agentpath:$so" -Dhotreload.native.scan=true -Djava.library.path="$(dirname "$so")" \
     -cp "hotreload-core/target/classes:hotreload-core/target/test-classes" \
     lab.watt.hotreload.core.redefine.NativeHeapScannerNativeCheck
```

native 不可用时退出码非 0。CI 工作流见 `.github/workflows/native-build.yml`。

> AI生成
