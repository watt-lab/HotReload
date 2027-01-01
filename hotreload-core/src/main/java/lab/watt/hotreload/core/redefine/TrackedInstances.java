package lab.watt.hotreload.core.redefine;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 已构造实例的弱引用跟踪表（供实例字段初始化使用）。
 *
 * <p>构造器插桩会在类 {@code <init>} 返回前调用 {@link #register(Object)}。内部按实例的运行时
 * {@link Class} 分桶，每个桶用引用队列 + 弱引用保存实例，不依赖 {@code equals}/{@code hashCode}
 * （按对象身份去重），既避免强引用导致内存泄漏，也避免重写 equals 的类被误判为同一实例。</p>
 *
 * <p>{@link #snapshotFor(Class)} 返回目标类自身及其已跟踪子类的实例快照：维护弱引用类索引
 * （不持有 Class 强引用，类卸载时索引随 GC 清理），线程安全。</p>
 */
public final class TrackedInstances {

    private static final ClassValue<Bucket> BUCKETS = new ClassValue<>() {
        @Override
        protected Bucket computeValue(Class<?> type) {
            return new Bucket();
        }
    };

    /** 已跟踪运行时类的弱引用索引（供 snapshotFor 枚举子类实例）。 */
    private static final List<TrackedClassRef> TRACKED_CLASS_REFS = new ArrayList<>();
    private static final ReferenceQueue<Class<?>> CLASS_QUEUE = new ReferenceQueue<>();
    private static final Object CLASS_LOCK = new Object();

    private TrackedInstances() {
    }

    /**
     * 登记一个已创建的实例（由构造器钩子调用）。
     */
    public static void register(Object instance) {
        if (instance == null) {
            return;
        }
        try {
            Class<?> runtimeClass = instance.getClass();
            Bucket bucket = BUCKETS.get(runtimeClass);
            synchronized (bucket) {
                bucket.drain();
                bucket.instances.add(new InstanceRef(instance, bucket.queue));
            }
            rememberTrackedClass(runtimeClass);
        } catch (Throwable ignored) {
            // 异常隔离：跟踪失败绝不影响构造器
        }
    }

    /**
     * 该类是否存在仍存活的已跟踪实例（会顺带清理已被 GC 的引用）。
     */
    public static boolean hasTracked(Class<?> type) {
        if (type == null) {
            return false;
        }
        try {
            Bucket bucket = BUCKETS.get(type);
            synchronized (bucket) {
                bucket.drain();
                return !bucket.instances.isEmpty();
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 返回该类仍存活的已跟踪实例快照（按登记顺序，按对象身份去重）。
     */
    public static List<Object> snapshot(Class<?> type) {
        if (type == null) {
            return List.of();
        }
        try {
            Bucket bucket = BUCKETS.get(type);
            synchronized (bucket) {
                bucket.drain();
                if (bucket.instances.isEmpty()) {
                    return List.of();
                }
                List<Object> live = new ArrayList<>(bucket.instances.size());
                for (InstanceRef ref : bucket.instances) {
                    Object value = ref.get();
                    if (value != null) {
                        live.add(value);
                    }
                }
                return Collections.unmodifiableList(live);
            }
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    /**
     * 返回目标类自身及其已跟踪子类的实例快照（父类新增字段需补齐子类实例）。
     * 维护弱引用类索引 + 引用队列清理，线程安全，不持有 Class 强引用。
     */
    public static List<Object> snapshotFor(Class<?> target) {
        if (target == null) {
            return List.of();
        }
        try {
            synchronized (CLASS_LOCK) {
                drainClassQueue();
                if (TRACKED_CLASS_REFS.isEmpty()) {
                    return List.of();
                }
                List<Object> live = new ArrayList<>();
                for (TrackedClassRef ref : TRACKED_CLASS_REFS) {
                    Class<?> runtimeClass = ref.get();
                    if (runtimeClass == null || runtimeClass == target) {
                        continue;
                    }
                    if (target.isAssignableFrom(runtimeClass)) {
                        live.addAll(snapshot(runtimeClass));
                    }
                }
                // 目标类自身实例
                live.addAll(snapshot(target));
                return Collections.unmodifiableList(live);
            }
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    /**
     * 该类仍存活的已跟踪实例数量。
     */
    public static int count(Class<?> type) {
        return snapshot(type).size();
    }

    /**
     * 清空某个类的跟踪记录（测试或类重载清理用）。
     */
    public static void clear(Class<?> type) {
        if (type == null) {
            return;
        }
        try {
            Bucket bucket = BUCKETS.get(type);
            synchronized (bucket) {
                bucket.instances.clear();
                while (bucket.queue.poll() != null) {
                    // 丢弃队列中残留引用
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    /** 登记一个已跟踪运行时类到弱引用索引（幂等，按身份去重）。 */
    private static void rememberTrackedClass(Class<?> runtimeClass) {
        synchronized (CLASS_LOCK) {
            drainClassQueue();
            for (TrackedClassRef ref : TRACKED_CLASS_REFS) {
                if (ref.get() == runtimeClass) {
                    return;
                }
            }
            TRACKED_CLASS_REFS.add(new TrackedClassRef(runtimeClass));
        }
    }

    private static void drainClassQueue() {
        Reference<?> ref;
        while ((ref = CLASS_QUEUE.poll()) != null) {
            TRACKED_CLASS_REFS.remove(ref);
        }
    }

    private static final class Bucket {
        private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        private final Set<InstanceRef> instances = new LinkedHashSet<>();

        private void drain() {
            Reference<?> ref;
            while ((ref = queue.poll()) != null) {
                instances.remove(ref);
            }
        }
    }

    /**
     * 按对象身份比较的弱引用：哈希在创建时按身份哈希固定，引用被清理后仍可从集合中移除。
     */
    private static final class InstanceRef extends WeakReference<Object> {
        private final int identityHash;

        private InstanceRef(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof InstanceRef that)) {
                return false;
            }
            Object mine = get();
            return mine != null && mine == that.get();
        }
    }

    /** 已跟踪类的弱引用（按身份比较，类卸载时进入 CLASS_QUEUE 清理）。 */
    private static final class TrackedClassRef extends WeakReference<Class<?>> {
        private final int identityHash;

        private TrackedClassRef(Class<?> referent) {
            super(referent, CLASS_QUEUE);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof TrackedClassRef that)) {
                return false;
            }
            Class<?> mine = get();
            return mine != null && mine == that.get();
        }
    }
}
