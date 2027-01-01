package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 原生 JVMTI 全堆扫描器接口（WS-E / Phase 5）。
 *
 * <p>用 JVMTI {@code IterateOverInstancesOfClass}/{@code IterateThroughHeap} 枚举堆上实例，
 * 覆盖 {@link TrackedInstances} 构造器插桩无法覆盖的挂载前/未跟踪实例（多 ClassLoader
 * 同名类实例归属等场景）。</p>
 *
 * <p>回退策略：native 不可用时自动回退 {@link TrackedInstances#snapshotFor(Class)}，
 * 绝不导致无 native 环境启动失败。默认（未设置 {@link #PROPERTY_NATIVE_SCAN}）即回退路径，
 * 离线 {@code mvn -o test} 不依赖 native。native 库通过 {@code -Dhotreload.native.library=<path>}
 * 指定，或从 {@code java.library.path} / 默认库名 {@code hotreload_native} 加载。</p>
 *
 * <p>Phase 5 实现状态：接口 + 回退实现 + JNI 绑定类（{@code NativeHeapScannerJni}，Maven 编译路径内）
 * 已交付并进入默认测试链路；C++/JVMTI 实现位于 {@code native/src/main/cpp}，需按
 * {@code native/README.md} 构建后通过 {@code -Dhotreload.native.scan=true} 开启。</p>
 */
public interface NativeHeapScanner {

    /** 开启原生扫描的系统属性：{@code -Dhotreload.native.scan=true}（默认关闭，回退 TrackedInstances）。 */
    String PROPERTY_NATIVE_SCAN = "hotreload.native.scan";

    /**
     * JNI 实现类全名。类位于 Maven 编译路径内（{@code hotreload-core/src/main/java}），
     * 随 agent jar 打包；native 库通过 {@code -Dhotreload.native.library} 或
     * {@code java.library.path} 加载，加载失败自动回退。
     */
    String JNI_CLASS_NAME = NativeHeapScanner.class.getPackageName() + ".NativeHeapScannerJni";

    /**
     * @return native 扫描器是否可用（JVMTI 环境可用且库已加载）；false 表示将走回退路径。
     */
    boolean available();

    /**
     * 枚举该类在堆上的全部实例（按对象身份去重）。
     *
     * <p>回退实现委托 {@link TrackedInstances#snapshotFor(Class)}；native 实现用 JVMTI
     * {@code IterateOverInstancesOfClass}（仅枚举该类精确匹配实例，子类实例需另行遍历，
     * 见 native 骨架注释）。</p>
     */
    Set<Object> instancesOf(Class<?> type);

    /**
     * 批量枚举多个类的实例（保持入参顺序）。native 实现在 K≥8 时合并为一次
     * {@code IterateThroughHeap} 遍历（class tag 分桶），减少 K 次独立堆遍历。
     */
    Map<Class<?>, Set<Object>> batchInstancesOf(Collection<Class<?>> types);

    /**
     * 当前生效的扫描器：默认（无 {@link #PROPERTY_NATIVE_SCAN} 属性或属性非 true）返回回退实现；
     * 属性为 true 时尝试 reflective 加载 JNI 实现（{@link #JNI_CLASS_NAME}），失败自动回退
     * 并记录一次日志。native 加载成功结果缓存，避免重复探测。
     */
    static NativeHeapScanner current() {
        return Holder.current();
    }

    /** 无 native 环境时的回退实现：委托 TrackedInstances.snapshotFor。 */
    final class FallbackScanner implements NativeHeapScanner {

        private static final NativeHeapScanner INSTANCE = new FallbackScanner();

        private FallbackScanner() {
        }

        static NativeHeapScanner instance() {
            return INSTANCE;
        }

        @Override
        public boolean available() {
            return false;
        }

        @Override
        public Set<Object> instancesOf(Class<?> type) {
            return identitySet(TrackedInstances.snapshotFor(type));
        }

        @Override
        public Map<Class<?>, Set<Object>> batchInstancesOf(Collection<Class<?>> types) {
            Map<Class<?>, Set<Object>> result = new LinkedHashMap<>();
            if (types == null) {
                return result;
            }
            for (Class<?> type : types) {
                if (type != null) {
                    result.put(type, instancesOf(type));
                }
            }
            return result;
        }
    }

    /** 持有可变静态状态（接口字段必须不可变）与 native 探测结果。 */
    final class Holder {

        private static volatile NativeHeapScanner active;
        private static volatile boolean nativeLoadFailed;
        private static final java.util.concurrent.atomic.AtomicBoolean FALLBACK_LOGGED =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        /**
         * 测试钩子（生产默认 null，不生效）：开启 native 扫描后、实例化 JNI 类前调用。
         * 用于离线测试“库缺失回退 + 一次性日志”路径：钩子抛异常即模拟 native 不可用。
         * 生产代码不得设置此项。
         */
        private static volatile Runnable nativeLoadFailureHook;

        /**
         * 设置/清除 native 加载失败模拟钩子（仅测试使用）。
         *
         * @param hook 抛异常的 Runnable 模拟库缺失；null 清除钩子
         */
        static void setNativeLoadFailureHook(Runnable hook) {
            nativeLoadFailureHook = hook;
        }

        /**
         * 测试专用：重置探测缓存（active / nativeLoadFailed / FALLBACK_LOGGED / 钩子），
         * 使各测试相互独立。生产代码不得调用。
         */
        static void resetForTesting() {
            active = null;
            nativeLoadFailed = false;
            FALLBACK_LOGGED.set(false);
            nativeLoadFailureHook = null;
        }

        private Holder() {
        }

        static NativeHeapScanner current() {
            if (!isNativeScanEnabled()) {
                return FallbackScanner.instance();
            }
            NativeHeapScanner cached = active;
            if (cached != null) {
                return cached;
            }
            synchronized (Holder.class) {
                if (active == null && !nativeLoadFailed) {
                    try {
                        Class<?> jniClass = Class.forName(JNI_CLASS_NAME);
                        Runnable hook = nativeLoadFailureHook;
                        if (hook != null) {
                            hook.run(); // 测试：模拟 native 库缺失（抛异常走回退）
                        }
                        Object instance = jniClass.getDeclaredConstructor().newInstance();
                        active = (NativeHeapScanner) instance;
                        HotReloadLog.info("[HOTRELOAD] native heap scanner activated: " + JNI_CLASS_NAME);
                    } catch (Throwable t) {
                        // native 库/类不可用：记录一次日志并永久回退（本 JVM 内不再重试）
                        nativeLoadFailed = true;
                        if (FALLBACK_LOGGED.compareAndSet(false, true)) {
                            HotReloadLog.warn("[HOTRELOAD] native heap scanner unavailable, "
                                    + "falling back to TrackedInstances: " + describe(t));
                        }
                    }
                }
                NativeHeapScanner current = active;
                return current != null ? current : FallbackScanner.instance();
            }
        }

        private static boolean isNativeScanEnabled() {
            return "true".equalsIgnoreCase(System.getProperty(PROPERTY_NATIVE_SCAN, "false"));
        }

        private static String describe(Throwable t) {
            String message = t.getMessage();
            String text = message == null ? t.getClass().getSimpleName() : message;
            text = text.replace('\n', ' ').replace('\r', ' ').trim();
            return text.length() > 160 ? text.substring(0, 160) + "..." : text;
        }
    }

    /** 身份语义集合：避免两个 equals 相等但身份不同的实例被误去重。 */
    private static Set<Object> identitySet(java.util.List<Object> instances) {
        Set<Object> set = Collections.newSetFromMap(new IdentityHashMap<>());
        if (instances != null) {
            set.addAll(instances);
        }
        return set;
    }
}
