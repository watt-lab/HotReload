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
 * Quarkus 框架适配器：
 * <ul>
 *     <li>反射尝试 {@code io.quarkus.arc.Arc.container()}（不可用时回退 {@code ArcContainerImpl} 的静态入口/字段），
 *     获取 ArC 容器后只清理字段名含 {@code cache} 的 Map/Set/缓存对象，避免触碰保存所有 Bean 实例的核心表；</li>
 *     <li>清理 {@code io.quarkus.runtime.configuration.ConfigUtils} 等类中名称含 {@code cache} 的静态 Map/Set。</li>
 * </ul>
 *
 * <p>递归限制深度并用引用去重防环；单个字段/缓存对象异常隔离。Quarkus 不在 classpath 时安静跳过。</p>
 */
final class QuarkusFrameworkAdapter {

    private static final String ARC_CLASS = "io.quarkus.arc.Arc";
    private static final String ARC_CONTAINER_IMPL = "io.quarkus.arc.impl.ArcContainerImpl";
    private static final String CONFIG_UTILS = "io.quarkus.runtime.configuration.ConfigUtils";
    private static final int MAX_DEPTH = 2;

    private QuarkusFrameworkAdapter() {
    }

    static void refresh(Collection<Class<?>> classes) throws Exception {
        Class<?> arcClass = FrameworkReflection.loadClass(ARC_CLASS);
        Class<?> containerImplClass = FrameworkReflection.loadClass(ARC_CONTAINER_IMPL);
        Class<?> configUtilsClass = FrameworkReflection.loadClass(CONFIG_UTILS);
        if (arcClass == null && containerImplClass == null && configUtilsClass == null) {
            HotReloadLog.debug("[ecosystem] Quarkus is not on the classpath, cache cleanup skipped");
            return;
        }
        int cleared = 0;
        Object container = null;
        if (arcClass != null) {
            container = FrameworkReflection.invokeStaticNoArg(arcClass, "container");
        }
        if (container == null && containerImplClass != null) {
            container = containerFromImpl(containerImplClass);
        }
        if (container != null) {
            cleared += clearCacheFields(container, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        }
        if (configUtilsClass != null) {
            cleared += clearStaticCacheFields(configUtilsClass);
        }
        if (cleared > 0) {
            HotReloadLog.info("[ecosystem] cleared Quarkus caches (" + cleared + " entries)");
        } else {
            HotReloadLog.debug("[ecosystem] Quarkus cache cleanup found nothing to clear");
        }
    }

    private static Object containerFromImpl(Class<?> implClass) {
        for (String methodName : new String[]{"getInstance", "instance", "container"}) {
            try {
                Object value = FrameworkReflection.invokeStaticNoArg(implClass, methodName);
                if (value != null) {
                    return value;
                }
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] Quarkus ArcContainerImpl." + methodName + "() skipped: " + cause);
            }
        }
        for (String fieldName : new String[]{"INSTANCE", "instance"}) {
            try {
                Field field = FrameworkReflection.findField(implClass, fieldName);
                if (field == null || !Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(null);
                if (value != null) {
                    return value;
                }
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] Quarkus ArcContainerImpl." + fieldName + " field skipped: " + cause);
            }
        }
        return null;
    }

    private static int clearCacheFields(Object target, int depth, Set<Object> visited) {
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
                HotReloadLog.debug("[ecosystem] Quarkus field " + type.getSimpleName() + "."
                        + field.getName() + " skipped: " + t);
                continue;
            }
            if (value == null) {
                continue;
            }
            if (lowerName.contains("cache")) {
                cleared += clearCacheValue(value, lowerName, depth, visited);
            } else if (depth < MAX_DEPTH && shouldDescend(field, lowerName)) {
                cleared += clearCacheFields(value, depth + 1, visited);
            }
        }
        return cleared;
    }

    private static int clearCacheValue(Object value, String lowerName, int depth, Set<Object> visited) {
        if (value instanceof Map<?, ?> map) {
            try {
                int size = map.size();
                map.clear();
                return size;
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Quarkus cache field '" + lowerName + "' cleanup skipped: " + t);
                return 0;
            }
        }
        if (value instanceof Collection<?> collection) {
            try {
                int size = collection.size();
                collection.clear();
                return size;
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Quarkus cache field '" + lowerName + "' cleanup skipped: " + t);
                return 0;
            }
        }
        if (FrameworkReflection.isJdkType(value.getClass())) {
            return 0;
        }
        if (depth < MAX_DEPTH) {
            return clearCacheFields(value, depth + 1, visited);
        }
        return 0;
    }

    private static boolean shouldDescend(Field field, String lowerName) {
        if (lowerName.contains("config") || lowerName.contains("resolver") || lowerName.contains("holder")
                || lowerName.contains("container") || lowerName.contains("cache")) {
            return true;
        }
        return field.getType().getName().startsWith("io.quarkus.arc");
    }

    private static int clearStaticCacheFields(Class<?> type) {
        int cleared = 0;
        for (Field field : FrameworkReflection.allFields(type)) {
            if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            String lowerName = field.getName().toLowerCase(Locale.ROOT);
            if (!lowerName.contains("cache")) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof Map<?, ?> map) {
                    int size = map.size();
                    map.clear();
                    cleared += size;
                } else if (value instanceof Collection<?> collection) {
                    int size = collection.size();
                    collection.clear();
                    cleared += size;
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Quarkus static cache field " + type.getSimpleName() + "."
                        + field.getName() + " cleanup skipped: " + t);
            }
        }
        return cleared;
    }
}
