// native_heap_scanner.h — HotReload 原生 JVMTI 全堆扫描（WS-E / Phase 5）
//
// JNI 导出函数声明（与 NativeHeapScannerJni.java 的 native 方法一一对应）。
// 实现见 native_heap_scanner.cpp。
//
// 实现约定（JDK 17+ 的 jni.h / jvmti.h）：
// - JVMTI 堆回调不传 jobject，统一“回调内打对象 tag + GetObjectsWithTags 取回”；
// - 需要 can_tag_objects 能力（live 阶段尽力 AddCapabilities，失败 fail-closed）；
// - 单类 IterateOverInstancesOfClass（含子类实例），批量 K≥8 合并为一次
//   IterateThroughHeap（目标类及已加载子类打桶 tag，按 class_tag 分桶）。
#ifndef HOTRELOAD_NATIVE_HEAP_SCANNER_H
#define HOTRELOAD_NATIVE_HEAP_SCANNER_H

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

// nativeAvailable：JVMTI 环境可用且 can_tag_objects 能力就绪；false 表示 Java 侧回退。
JNIEXPORT jboolean JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeAvailable(JNIEnv *env, jclass clazz);

// nativeInstancesOf：枚举 clazz（含子类）的堆实例，返回 Object[]；失败返回 nullptr。
JNIEXPORT jobjectArray JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeInstancesOf(
        JNIEnv *env, jclass clazz, jclass targetClass);

// nativeBatchInstancesOf：批量枚举，返回 Object[][]（每类一个 Object[]）；失败返回 nullptr。
JNIEXPORT jobjectArray JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeBatchInstancesOf(
        JNIEnv *env, jclass clazz, jobjectArray classArray);

// Agent_OnLoad：JVM 启动阶段申请 can_tag_objects 能力（以 -agentlib:hotreload_native 加载时走此入口）。
JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved);

// Agent_OnUnload：JVM 卸载阶段释放能力（可选，fail-closed 设计下不强制）。
JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *vm);

#ifdef __cplusplus
}
#endif

#endif // HOTRELOAD_NATIVE_HEAP_SCANNER_H
