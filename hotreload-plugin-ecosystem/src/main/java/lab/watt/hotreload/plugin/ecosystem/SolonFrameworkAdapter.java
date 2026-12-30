package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Solon 框架适配器：类重定义后清理活跃 {@code org.noear.solon.Solon.context()} 的 AppContext /
 * BeanContainer 缓存。
 *
 * <p>只做缓存字段清理（不调用 {@code refresh}/{@code reload} 等启动级方法）：从 AppContext 及其
 * {@code beanContainer} 等字段递归清理 Map/Set：字段名含 {@code cache}/{@code bean}/{@code map}
 * 的缓存整体清空，其余 Map 按 changed class 键（{@code Class}/{@code Method}/{@code String}）匹配移除。
 * 递归限制深度并用引用去重防环，单个字段失败隔离。Solon 不在 classpath 或上下文未启动时安静跳过。</p>
 */
final class SolonFrameworkAdapter {

    private static final String SOLON_CLASS = "org.noear.solon.Solon";
    private static final int MAX_DEPTH = 3;

    private SolonFrameworkAdapter() {
    }

    static void refresh(Collection<Class<?>> classes) throws Exception {
        Class<?> solonClass = FrameworkReflection.loadClass(SOLON_CLASS);
        if (solonClass == null) {
            HotReloadLog.debug("[ecosystem] Solon is not on the classpath, cache cleanup skipped");
            return;
        }
        Object context = FrameworkReflection.invokeStaticNoArg(solonClass, "context");
        if (context == null) {
            HotReloadLog.debug("[ecosystem] Solon AppContext is not available, cache cleanup skipped");
            return;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int cleared = clearRecursive(context, classes, 0, visited);
        for (String methodName : new String[]{"beanContainer", "getBeanContainer"}) {
            Object beanContainer;
            try {
                beanContainer = FrameworkReflection.invokeNoArg(context, methodName);
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] Solon " + methodName + "() skipped: " + cause);
                continue;
            }
            if (beanContainer != null) {
                cleared += clearRecursive(beanContainer, classes, 1, visited);
            }
        }
        if (cleared > 0) {
            HotReloadLog.info("[ecosystem] cleared Solon caches (" + cleared + " entries)");
        } else {
            HotReloadLog.debug("[ecosystem] Solon cache cleanup found nothing to clear");
        }
    }

    private static int clearRecursive(Object target, Collection<Class<?>> classes, int depth, Set<Object> visited) {
        if (target == null || depth > MAX_DEPTH || !visited.add(target)) {
            return 0;
        }
        Class<?> type = target.getClass();
        if (FrameworkReflection.isJdkType(type)) {
            return 0;
        }
        int cleared = 0;
        for (Field field : FrameworkReflection.allFields(type)) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            String lowerName = field.getName().toLowerCase(Locale.ROOT);
            Object value;
            try {
                field.setAccessible(true);
                value = field.get(target);
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Solon field " + type.getSimpleName() + "."
                        + field.getName() + " skipped: " + t);
                continue;
            }
            if (value == null) {
                continue;
            }
            if (value instanceof Map<?, ?> map) {
                boolean cacheLike = lowerName.contains("cache") || lowerName.contains("bean")
                        || lowerName.contains("map");
                cleared += clearSolonMap(map, lowerName, cacheLike, classes);
            } else if (value instanceof Collection<?> collection) {
                if (lowerName.contains("cache") || lowerName.contains("bean")) {
                    try {
                        int size = collection.size();
                        collection.clear();
                        cleared += size;
                    } catch (Throwable t) {
                        HotReloadLog.debug("[ecosystem] Solon cache field '" + lowerName
                                + "' cleanup skipped: " + t);
                    }
                }
            } else if (depth < MAX_DEPTH && shouldDescend(field, lowerName, depth)) {
                cleared += clearRecursive(value, classes, depth + 1, visited);
            }
        }
        return cleared;
    }

    private static int clearSolonMap(Map<?, ?> map, String lowerName, boolean cacheLike,
                                     Collection<Class<?>> classes) {
        if (map.isEmpty()) {
            return 0;
        }
        try {
            if (cacheLike) {
                int size = map.size();
                map.clear();
                return size;
            }
            return FrameworkReflection.removeChangedKeys(map, classes);
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Solon map field '" + lowerName + "' cleanup skipped: " + t);
            return 0;
        }
    }

    private static boolean shouldDescend(Field field, String lowerName, int depth) {
        if (lowerName.contains("bean") || lowerName.contains("container") || lowerName.contains("cache")
                || lowerName.contains("type") || lowerName.contains("method") || lowerName.contains("resolver")
                || lowerName.contains("factory") || lowerName.contains("holder") || lowerName.contains("map")) {
            return true;
        }
        return depth == 0 && field.getType().getName().startsWith("org.noear.solon");
    }
}
