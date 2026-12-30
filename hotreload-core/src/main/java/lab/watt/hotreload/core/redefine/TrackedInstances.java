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
 * <p>按 {@link ClassValue} 存储分桶，类卸载时桶随之释放；所有操作异常隔离，不影响业务构造器。</p>
 */
public final class TrackedInstances {

    private static final ClassValue<Bucket> BUCKETS = new ClassValue<>() {
        @Override
        protected Bucket computeValue(Class<?> type) {
            return new Bucket();
        }
    };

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
            Bucket bucket = BUCKETS.get(instance.getClass());
            synchronized (bucket) {
                bucket.drain();
                bucket.instances.add(new InstanceRef(instance, bucket.queue));
            }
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
}
