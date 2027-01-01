# HotReload 原生 JVMTI 堆扫描构建脚本（WS-E / Phase 5）
#
# 产物：hotreload_native（Windows: hotreload_native.dll / Linux: libhotreload_native.so / macOS: libhotreload_native.dylib）
# 对应 Java 侧 System.loadLibrary("hotreload_native")。
#
# 前置条件：
#   - 设置 JAVA_HOME 环境变量（JDK 17+，提供 jni.h / jvmti.h 头文件）
#   - 平台 C++ 编译器（MSVC / GCC / Clang）
#
# 用法：
#   cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
#   cmake --build build --config Release
# 产物位于 build/lib/ 目录。

cmake_minimum_required(VERSION 3.15)
project(hotreload_native CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED ENV{JAVA_HOME})
    message(FATAL_ERROR "JAVA_HOME environment variable is required (JNI/JVMTI headers come from the JDK)")
endif()

set(JAVA_HOME "$ENV{JAVA_HOME}")

if(NOT EXISTS "${JAVA_HOME}/include/jni.h")
    message(FATAL_ERROR "jni.h not found under JAVA_HOME=${JAVA_HOME}; check JAVA_HOME")
endif()

# JDK 平台相关头文件目录（win32 / linux / darwin）
if(WIN32)
    list(APPEND JNI_PLATFORM_INCLUDE "${JAVA_HOME}/include/win32")
elseif(APPLE)
    list(APPEND JNI_PLATFORM_INCLUDE "${JAVA_HOME}/include/darwin")
else()
    list(APPEND JNI_PLATFORM_INCLUDE "${JAVA_HOME}/include/linux")
endif()

include_directories("${JAVA_HOME}/include" ${JNI_PLATFORM_INCLUDE})

add_library(hotreload_native SHARED
    src/main/cpp/native_heap_scanner.cpp
)
set_target_properties(hotreload_native PROPERTIES
    OUTPUT_NAME "hotreload_native"
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib"
    ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib"
)
# Windows 下不生成 lib 前缀：MSVC 默认无前缀，MinGW 默认会输出 libhotreload_native.dll；
# 统一为 hotreload_native.dll，匹配 Java System.loadLibrary("hotreload_native") 与 CI 查找逻辑。
if(WIN32)
    set_target_properties(hotreload_native PROPERTIES PREFIX "")
endif()

# 编译警告（非 MSVC）：帮助在 CI 中尽早发现签名/调用约定问题
if(NOT MSVC)
    target_compile_options(hotreload_native PRIVATE -Wall -Wextra)
endif()

# Windows DLL 导出：JNI 函数由 JNICALL/extern "C" 保证导出，无需额外开关。
# 如需符号可见性控制（Linux/macOS 默认导出全部符号），可按需添加
# -Wl,--export-dynamic 或 CXX_VISIBILITY_PRESET。
