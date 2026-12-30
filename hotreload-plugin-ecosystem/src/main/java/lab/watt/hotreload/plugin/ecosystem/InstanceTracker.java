package lab.watt.hotreload.plugin.ecosystem;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 存活实例弱引用跟踪器：记录运行期创建且尚未被 GC 的 Gson / ObjectMapper 实例，
 * 供类重定义后清理实例级缓存（{@code Gson.typeTokenCache}、{@code ObjectMapper} 内部缓存）。
 *
 * <p>使用 {@link WeakReference} + 引用相等去重，不会阻止实例被回收；当目标类尚未安装构造钩子
 * 或无实例存活时读取结果为空。所有方法线程安全。</p>
 *
 * <p>该类会被 ByteBuddy Advice 内联后的代码直接调用，因此必须是 {@code public} 且注册方法为
 * {@code public static}，保证应用 ClassLoader 可访问。</p>
 */
public final class InstanceTracker {

    private static final Bucket GSONS = new Bucket();
    private static final Bucket OBJECT_MAPPERS = new Bucket();

    private InstanceTracker() {
    }

    /**
     * 登记一个存活的 Gson 实例（null 忽略，重复登记按引用相等去重）。
     */
    public static void registerGson(Object instance) {
        GSONS.add(instance);
    }

    /**
     * 登记一个存活的 Jackson ObjectMapper 实例（null 忽略，重复登记按引用相等去重）。
     */
    public static void registerObjectMapper(Object instance) {
        OBJECT_MAPPERS.add(instance);
    }

    /**
     * 当前存活的 Gson 实例快照（已清理被 GC 的弱引用）。
     */
    public static List<Object> gsons() {
        return GSONS.snapshot();
    }

    /**
     * 当前存活的 ObjectMapper 实例快照（已清理被 GC 的弱引用）。
     */
    public static List<Object> objectMappers() {
        return OBJECT_MAPPERS.snapshot();
    }

    /**
     * 所有 tracked 实例的存活快照（Gson 与 ObjectMapper 合并、按引用去重）。
     */
    public static List<Object> snapshot() {
        List<Object> gsons = GSONS.snapshot();
        List<Object> mappers = OBJECT_MAPPERS.snapshot();
        if (mappers.isEmpty()) {
            return gsons;
        }
        Set<Object> identities = Collections.newSetFromMap(new IdentityHashMap<>());
        identities.addAll(gsons);
        List<Object> all = new ArrayList<>(gsons.size() + mappers.size());
        all.addAll(gsons);
        for (Object mapper : mappers) {
            if (identities.add(mapper)) {
                all.add(mapper);
            }
        }
        return all;
    }

    /**
     * 清空全部跟踪记录（测试用）。
     */
    public static void clear() {
        GSONS.clear();
        OBJECT_MAPPERS.clear();
    }

    private static final class Bucket {

        private final List<WeakReference<Object>> references = new ArrayList<>();

        synchronized void add(Object instance) {
            if (instance == null) {
                return;
            }
            Iterator<WeakReference<Object>> iterator = references.iterator();
            while (iterator.hasNext()) {
                Object existing = iterator.next().get();
                if (existing == null) {
                    iterator.remove();
                } else if (existing == instance) {
                    return;
                }
            }
            references.add(new WeakReference<>(instance));
        }

        synchronized List<Object> snapshot() {
            if (references.isEmpty()) {
                return Collections.emptyList();
            }
            List<Object> alive = new ArrayList<>(references.size());
            Iterator<WeakReference<Object>> iterator = references.iterator();
            while (iterator.hasNext()) {
                Object instance = iterator.next().get();
                if (instance == null) {
                    iterator.remove();
                } else {
                    alive.add(instance);
                }
            }
            return alive;
        }

        synchronized void clear() {
            references.clear();
        }
    }
}
