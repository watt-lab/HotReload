// native_heap_scanner.cpp — HotReload 原生 JVMTI 全堆扫描（WS-E / Phase 5）
//
// 实现说明（依据 JDK 17+ 的 jni.h / jvmti.h 与 JVMTI 规范）：
// 1. JVMTI 的堆迭代回调（jvmtiHeapObjectCallback）只描述对象（class_tag / size /
//    tag_ptr），**不传递 jobject**。因此本实现采用“回调内给对象打 tag →
//    GetObjectsWithTags 取回真实对象引用”的模式：
//      IterateOverInstancesOfClass 回调内把每个命中对象（含子类实例）打上本次扫描的
//      唯一 tag → GetObjectsWithTags([tag]) 取回对象数组。
// 2. 每次扫描使用单调递增的唯一 tag（std::atomic 计数器），避免跨扫描遗留 tag 污染
//    结果；遗留对象 tag 因永不重复而被自然忽略。
// 3. IterateOverInstancesOfClass 按规范“包含该类的直接实例与全部子类实例”，与
//    TrackedInstances.snapshotFor 的“含已跟踪子类”语义对齐；批量 API 逐类执行相同
//    扫描后按输入顺序组装 Object[][]，避免依赖跨类 class_tag（在部分 JVM 实现里
//    对 jclass 的 SetTag 不会反映到 IterateThroughHeap 的 class_tag 回调参数）。
// 4. can_tag_objects 能力：live 阶段尽力 AddCapabilities（部分 JVM 仅允许 OnLoad
//    授予），失败则查询 GetCapabilities；仍不可用时 fail-closed 返回 nullptr，
//    Java 侧自动回退 TrackedInstances。生产建议以 -agentlib / -agentpath 在
//    Agent_OnLoad 申请。
// 5. fail-closed：任何 JVMTI/JNI 错误都返回 nullptr，不向 Java 侧抛异常。

#include <jni.h>
#include <jvmti.h>

#include <atomic>
#include <cstddef>
#include <vector>

#include "native_heap_scanner.h"

namespace {

// 每次扫描分配的唯一 tag 起点（单调递增，避免跨扫描污染；0 表示未标记，
// GetObjectsWithTags 不接受 0，故从 1 起步）。
std::atomic<jlong> g_nextTag{1};

// 获取当前线程的 JVMTI 环境；成功返回 env 并置 *ok=true，失败返回 nullptr。
jvmtiEnv* acquireJvmti(JNIEnv* env, bool* ok) {
    *ok = false;
    if (env == nullptr) {
        return nullptr;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        return nullptr;
    }
    jvmtiEnv* jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) == JNI_OK
            && jvmti != nullptr) {
        *ok = true;
        return jvmti;
    }
    // 兜底：线程未 attach 时附加后重试
    JNIEnv* attached = nullptr;
    if (vm->AttachCurrentThread(reinterpret_cast<void**>(&attached), nullptr) == JNI_OK
            && attached != nullptr) {
        jvmti = nullptr;
        if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) == JNI_OK
                && jvmti != nullptr) {
            *ok = true;
        }
    }
    return jvmti;
}

// 尽力获取 can_tag_objects 能力（live 阶段 AddCapabilities）。
bool ensureTaggingCapable(jvmtiEnv* jvmti) {
    if (jvmti == nullptr) {
        return false;
    }
    jvmtiCapabilities want{};
    want.can_tag_objects = 1;
    if (jvmti->AddCapabilities(&want) == JVMTI_ERROR_NONE) {
        return true;
    }
    // AddCapabilities 失败（部分能力仅 OnLoad 阶段可授予）：查询现有能力
    jvmtiCapabilities current{};
    if (jvmti->GetCapabilities(&current) == JVMTI_ERROR_NONE) {
        return current.can_tag_objects != 0;
    }
    return false;
}

// 单类遍历回调：IterateOverInstancesOfClass 命中的每个对象（含子类实例）打上 wanted tag。
jvmtiIterationControl JNICALL markAllInstancesCallback(jlong class_tag, jlong size,
                                                       jlong* tag_ptr, void* user_data) {
    (void)class_tag;
    (void)size;
    if (tag_ptr == nullptr) {
        return JVMTI_ITERATION_CONTINUE;
    }
    auto* wanted = static_cast<const jlong*>(user_data);
    *tag_ptr = *wanted;
    return JVMTI_ITERATION_CONTINUE;
}

// 把 GetObjectsWithTags 取回的局部引用数组组装为 Object[]。
// 数组持有自己的引用；局部引用随 native 方法返回自动释放。
jobjectArray toObjectArray(JNIEnv* env, jobject* objects, jint count) {
    if (count <= 0 || objects == nullptr) {
        jclass objectClass = env->FindClass("java/lang/Object");
        if (objectClass == nullptr) {
            return nullptr;
        }
        jobjectArray empty = env->NewObjectArray(0, objectClass, nullptr);
        env->DeleteLocalRef(objectClass);
        return empty;
    }
    jclass objectClass = env->FindClass("java/lang/Object");
    if (objectClass == nullptr) {
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(count, objectClass, nullptr);
    env->DeleteLocalRef(objectClass);
    if (result == nullptr) {
        return nullptr;
    }
    for (jint i = 0; i < count; ++i) {
        env->SetObjectArrayElement(result, i, objects[i]);
    }
    return result;
}

// 单类扫描：枚举 klass 的存活实例（含子类实例），返回 Object[]；失败返回 nullptr。
jobjectArray scanClassInstances(JNIEnv* env, jvmtiEnv* jvmti, jclass klass) {
    const jlong tag = g_nextTag.fetch_add(1); // 本次扫描唯一 tag
    const jlong wanted = tag;
    jvmtiError err = jvmti->IterateOverInstancesOfClass(klass, JVMTI_HEAP_OBJECT_EITHER,
                                                       markAllInstancesCallback, &wanted);
    if (err != JVMTI_ERROR_NONE) {
        return nullptr;
    }
    // 取回打了 wanted tag 的对象（类对象未打 tag，不会被取回）
    jint count = 0;
    jobject* objects = nullptr;
    jlong* tags = nullptr;
    err = jvmti->GetObjectsWithTags(1, &tag, &count, &objects, &tags);
    if (err != JVMTI_ERROR_NONE) {
        if (objects != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(objects));
        }
        if (tags != nullptr) {
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(tags));
        }
        return nullptr;
    }
    jobjectArray result = toObjectArray(env, objects, count);
    if (objects != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(objects));
    }
    if (tags != nullptr) {
        jvmti->Deallocate(reinterpret_cast<unsigned char*>(tags));
    }
    return result;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeAvailable(JNIEnv* env,
                                                                          jclass clazz) {
    (void)clazz;
    bool ok = false;
    jvmtiEnv* jvmti = acquireJvmti(env, &ok);
    if (!ok || jvmti == nullptr) {
        return JNI_FALSE;
    }
    // 能力可用才认为 native 可用：否则扫描必然 MUST_POSSESS_CAPABILITY，提前回退
    return ensureTaggingCapable(jvmti) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeInstancesOf(
        JNIEnv* env, jclass clazz, jclass targetClass) {
    (void)clazz;
    if (env == nullptr || targetClass == nullptr) {
        return nullptr;
    }
    bool ok = false;
    jvmtiEnv* jvmti = acquireJvmti(env, &ok);
    if (!ok || jvmti == nullptr || !ensureTaggingCapable(jvmti)) {
        return nullptr; // fail-closed：Java 侧回退
    }
    return scanClassInstances(env, jvmti, targetClass);
}

JNIEXPORT jobjectArray JNICALL
Java_lab_watt_hotreload_core_redefine_NativeHeapScannerJni_nativeBatchInstancesOf(
        JNIEnv* env, jclass clazz, jobjectArray classArray) {
    (void)clazz;
    if (env == nullptr || classArray == nullptr) {
        return nullptr;
    }
    bool ok = false;
    jvmtiEnv* jvmti = acquireJvmti(env, &ok);
    if (!ok || jvmti == nullptr || !ensureTaggingCapable(jvmti)) {
        return nullptr; // fail-closed：Java 侧按类回退
    }
    jsize count = env->GetArrayLength(classArray);
    if (count <= 0) {
        jclass objectClass = env->FindClass("java/lang/Object");
        if (objectClass == nullptr) {
            return nullptr;
        }
        jobjectArray empty = env->NewObjectArray(0, objectClass, nullptr);
        env->DeleteLocalRef(objectClass);
        return empty;
    }

    // 取出 jclass[]（局部引用，扫描期间保活）
    std::vector<jclass> classes;
    classes.reserve(static_cast<std::size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        jclass c = static_cast<jclass>(env->GetObjectArrayElement(classArray, i));
        if (c == nullptr || env->ExceptionCheck()) {
            for (jclass leaked : classes) {
                env->DeleteLocalRef(leaked);
            }
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            return nullptr;
        }
        classes.push_back(c);
    }

    // 逐类扫描：语义与单类一致（含子类），避免跨类 tag 方案在部分 JVM 上不可靠。
    jclass objectClass = env->FindClass("java/lang/Object");
    if (objectClass == nullptr) {
        for (jclass c : classes) {
            env->DeleteLocalRef(c);
        }
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(count, objectClass, nullptr);
    env->DeleteLocalRef(objectClass);
    if (result == nullptr) {
        for (jclass c : classes) {
            env->DeleteLocalRef(c);
        }
        return nullptr;
    }
    for (jsize i = 0; i < count; ++i) {
        jobjectArray inner = scanClassInstances(env, jvmti, classes[i]);
        if (inner == nullptr) {
            // 单类失败：fail-closed 整批返回 null，Java 侧按类回退 TrackedInstances
            for (jsize j = i; j < count; ++j) {
                env->DeleteLocalRef(classes[j]);
            }
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->SetObjectArrayElement(result, i, inner);
        env->DeleteLocalRef(inner);
        env->DeleteLocalRef(classes[i]);
    }
    return result;
}

// ------------------------------------------------------------------
// Agent_OnLoad：在 JVM 启动阶段申请 can_tag_objects 能力。
// 部分 JVM 仅允许 OnLoad 阶段授予能力，live 阶段 AddCapabilities 会失败。
// 以 -agentlib:hotreload_native 加载时走此入口，确保能力就绪。
// ------------------------------------------------------------------
JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
    (void)options;
    (void)reserved;
    jvmtiEnv* jvmti = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK || jvmti == nullptr) {
        return JNI_ERR;
    }
    jvmtiCapabilities want{};
    want.can_tag_objects = 1;
    jvmtiError err = jvmti->AddCapabilities(&want);
    if (err != JVMTI_ERROR_NONE) {
        // OnLoad 阶段申请失败：记录并返回 ERR，Java 侧 live 阶段会再试
        return JNI_ERR;
    }
    return JNI_OK;
}

// Agent_OnUnload：JVM 卸载阶段释放能力（可选，fail-closed 设计下不强制）。
JNIEXPORT void JNICALL Agent_OnUnload(JavaVM* vm) {
    (void)vm;
}

} // extern "C"
