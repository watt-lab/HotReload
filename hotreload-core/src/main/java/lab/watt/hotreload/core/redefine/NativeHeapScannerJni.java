package lab.watt.hotreload.core.redefine;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * JNI 绑定类（WS-E / Phase 5）：由 {@code native/src/main/cpp/native_heap_scanner.cpp} 提供实现。
 *
 * <p>本类位于 Maven 编译路径内（{@code hotreload-core/src/main/java}），随 agent jar 打包。
 * native 库通过 {@code -Dhotreload.native.library=<path>} 指定，或从 {@code java.library.path}
 * / 默认库名 {@code hotreload_native} 加载。加载失败时 {@link #available()} 返回 false，
 * {@link NativeHeapScanner.Holder} 自动回退 {@link TrackedInstances#snapshotFor(Class)}。</p>
 *
 * <p>fail-closed 约定：native 侧任何失败（库缺失、JVMTI 不可用、迭代错误）都表现为返回
 * null / available()=false，本类自动回退，绝不向上抛出导致主流程失败。</p>
 */
final class NativeHeapScannerJni implements NativeHeapScanner {

    static {
        try {
            String explicit = System.getProperty("hotreload.native.library");
            if (explicit != null && !explicit.isBlank()) {
                System.load(explicit);
            } else {
                System.loadLibrary("hotreload_native");
            }
        } catch (Throwable ignored) {
            // native 库缺失：available() 返回 false，调用方回退 TrackedInstances
        }
    }

    @Override
    public boolean available() {
        try {
            return nativeAvailable();
        } catch (Throwable t) {
            return false; // 符号未解析（库缺失）等情况兜底
        }
    }

    @Override
    public Set<Object> instancesOf(Class<?> type) {
        if (type == null || !available()) {
            return fallbackFor(type);
        }
        Object[] raw = nativeInstancesOf(type);
        if (raw == null) {
            return fallbackFor(type); // native 迭代失败：fail-closed 回退
        }
        return toIdentitySet(raw);
    }

    @Override
    public Map<Class<?>, Set<Object>> batchInstancesOf(Collection<Class<?>> types) {
        Map<Class<?>, Set<Object>> result = new LinkedHashMap<>();
        if (types == null || types.isEmpty() || !available()) {
            for (Class<?> type : types == null ? java.util.List.<Class<?>>of() : types) {
                if (type != null) {
                    result.put(type, fallbackFor(type));
                }
            }
            return result;
        }
        Class<?>[] array = types.toArray(new Class<?>[0]);
        Object[][] raw = nativeBatchInstancesOf(array);
        if (raw == null || raw.length != array.length) {
            // native 批量失败：逐类回退，保证部分结果可用
            for (int i = 0; i < array.length; i++) {
                result.put(array[i], fallbackFor(array[i]));
            }
            return result;
        }
        for (int i = 0; i < array.length; i++) {
            result.put(array[i], raw[i] == null
                    ? Collections.emptySet()
                    : toIdentitySet(raw[i]));
        }
        return result;
    }

    private static Set<Object> fallbackFor(Class<?> type) {
        Set<Object> set = Collections.newSetFromMap(new IdentityHashMap<>());
        if (type != null) {
            set.addAll(TrackedInstances.snapshotFor(type));
        }
        return set;
    }

    private static Set<Object> toIdentitySet(Object[] raw) {
        Set<Object> set = Collections.newSetFromMap(new IdentityHashMap<>());
        Collections.addAll(set, raw);
        return set;
    }

    private static native boolean nativeAvailable();

    private static native Object[] nativeInstancesOf(Class<?> type);

    private static native Object[][] nativeBatchInstancesOf(Class<?>[] types);
}
