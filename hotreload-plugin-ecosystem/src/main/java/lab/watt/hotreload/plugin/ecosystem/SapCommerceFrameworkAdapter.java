package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SAP Commerce（Hybris）框架适配器：
 * <ul>
 *     <li>反射 {@code de.hybris.platform.core.Registry} 的静态缓存字段与
 *     {@code getApplicationContext()}/{@code getCurrentTenant()}；</li>
 *     <li>对返回的 Spring 上下文 / tenant 递归清理字段名含 {@code cache}/{@code typeSystem}/
 *     {@code typeMap}/{@code flexibleSearch}/{@code metamodel} 等 Map/Collection 缓存，其余 Map 按
 *     changed class 键匹配移除；</li>
 *     <li>若 {@code SpringContextRegistry} 可用，遍历活跃 Spring 上下文中名称或类型与
 *     type/model/flexibleSearch/cache 相关的 Bean，清理其缓存字段；</li>
 *     <li>资源变更命中 {@code items.xml} 时同样触发缓存清理。</li>
 * </ul>
 *
 * <p>递归限制深度并引用去重防环，单个字段/Bean 异常隔离；Hybris 不在 classpath 时安静跳过。</p>
 */
final class SapCommerceFrameworkAdapter {

    private static final String REGISTRY_CLASS = "de.hybris.platform.core.Registry";
    private static final int MAX_DEPTH = 3;

    private SapCommerceFrameworkAdapter() {
    }

    static void refresh(Collection<Class<?>> classes) throws Exception {
        Class<?> registryClass = FrameworkReflection.loadClass(REGISTRY_CLASS);
        if (registryClass == null) {
            HotReloadLog.debug("[ecosystem] SAP Commerce (Hybris) is not on the classpath, cache cleanup skipped");
            return;
        }
        int cleared = 0;
        cleared += clearRegistryStaticCaches(registryClass);
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Object applicationContext = null;
        try {
            applicationContext = FrameworkReflection.invokeStaticNoArg(registryClass, "getApplicationContext");
        } catch (Throwable t) {
            Throwable cause = FrameworkReflection.unwrap(t);
            HotReloadLog.debug("[ecosystem] SAP Registry.getApplicationContext() skipped: " + cause);
        }
        if (applicationContext != null) {
            cleared += clearCaches(applicationContext, classes, 0, visited);
        }
        Object tenant = null;
        try {
            tenant = FrameworkReflection.invokeStaticNoArg(registryClass, "getCurrentTenant");
        } catch (Throwable t) {
            Throwable cause = FrameworkReflection.unwrap(t);
            HotReloadLog.debug("[ecosystem] SAP Registry.getCurrentTenant() skipped: " + cause);
        }
        if (tenant != null) {
            cleared += clearCaches(tenant, classes, 0, visited);
        }
        cleared += clearSapSpringBeans(classes);
        if (cleared > 0) {
            HotReloadLog.info("[ecosystem] cleared SAP Commerce caches (" + cleared + " entries)");
        } else {
            HotReloadLog.debug("[ecosystem] SAP Commerce cache cleanup found nothing to clear");
        }
    }

    /**
     * 资源变更命中 {@code items.xml}（Hybris 类型系统定义）时清理 SAP 缓存。
     */
    static void onResourceChanged(Collection<Path> paths) throws Exception {
        if (!containsItemsXml(paths)) {
            return;
        }
        refresh(Collections.emptyList());
    }

    static boolean containsItemsXml(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (Path path : paths) {
            if (path == null) {
                continue;
            }
            Path fileName = path.getFileName();
            if (fileName == null) {
                continue;
            }
            String name = fileName.toString().toLowerCase(Locale.ROOT);
            if (name.endsWith("items.xml")) {
                return true;
            }
        }
        return false;
    }

    private static int clearRegistryStaticCaches(Class<?> registryClass) {
        int cleared = 0;
        for (Field field : FrameworkReflection.allFields(registryClass)) {
            if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            if (!isSapCacheFieldName(field.getName())) {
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
                HotReloadLog.debug("[ecosystem] SAP Registry field " + field.getName()
                        + " cleanup skipped: " + t);
            }
        }
        return cleared;
    }

    private static int clearCaches(Object target, Collection<Class<?>> classes, int depth, Set<Object> visited) {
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
            String fieldName = field.getName();
            String lowerName = fieldName.toLowerCase(Locale.ROOT);
            Object value;
            try {
                field.setAccessible(true);
                value = field.get(target);
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] SAP field " + type.getSimpleName() + "."
                        + fieldName + " skipped: " + t);
                continue;
            }
            if (value == null) {
                continue;
            }
            if (isSapCacheFieldName(fieldName)) {
                if (value instanceof Map<?, ?> map) {
                    try {
                        int size = map.size();
                        map.clear();
                        cleared += size;
                    } catch (Throwable t) {
                        HotReloadLog.debug("[ecosystem] SAP cache field '" + fieldName
                                + "' cleanup skipped: " + t);
                    }
                } else if (value instanceof Collection<?> collection) {
                    try {
                        int size = collection.size();
                        collection.clear();
                        cleared += size;
                    } catch (Throwable t) {
                        HotReloadLog.debug("[ecosystem] SAP cache field '" + fieldName
                                + "' cleanup skipped: " + t);
                    }
                } else if (depth < MAX_DEPTH) {
                    cleared += clearCaches(value, classes, depth + 1, visited);
                }
            } else if (value instanceof Map<?, ?> map) {
                cleared += FrameworkReflection.removeChangedKeys(map, classes);
            } else if (depth < MAX_DEPTH && shouldDescendSap(field, lowerName)) {
                cleared += clearCaches(value, classes, depth + 1, visited);
            }
        }
        return cleared;
    }

    /**
     * 判断字段名是否属于 SAP 缓存/类型系统相关字段（避免误伤 prototype 等无关字段）。
     */
    private static boolean isSapCacheFieldName(String fieldName) {
        String lower = fieldName.toLowerCase(Locale.ROOT);
        if (lower.contains("cache") || lower.contains("typesystem") || lower.contains("typemap")
                || lower.contains("typeinfo") || lower.contains("metamodel")
                || lower.contains("flexiblesearch") || lower.contains("typecode")) {
            return true;
        }
        if (lower.equals("type") || lower.startsWith("type")) {
            return true;
        }
        return lower.endsWith("type") && !lower.endsWith("prototype");
    }

    private static boolean shouldDescendSap(Field field, String lowerName) {
        if (lowerName.contains("cache") || lowerName.contains("type") || lowerName.contains("model")
                || lowerName.contains("flexiblesearch") || lowerName.contains("registry")
                || lowerName.contains("tenant") || lowerName.contains("context") || lowerName.contains("bean")
                || lowerName.contains("container") || lowerName.contains("config")) {
            return true;
        }
        return field.getType().getName().startsWith("de.hybris");
    }

    private static int clearSapSpringBeans(Collection<Class<?>> classes) {
        List<Object> contexts = FrameworkReflection.activeSpringContexts();
        if (contexts.isEmpty()) {
            return 0;
        }
        int cleared = 0;
        for (Object context : contexts) {
            Object namesResult;
            try {
                namesResult = FrameworkReflection.invokeNoArg(context, "getBeanDefinitionNames");
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] SAP Spring context bean scan skipped: " + cause);
                continue;
            }
            if (!(namesResult instanceof String[] names)) {
                continue;
            }
            for (String name : names) {
                if (name == null) {
                    continue;
                }
                try {
                    if (!isSapRelatedBean(context, name)) {
                        continue;
                    }
                    Object bean = FrameworkReflection.invokeWithArg(context, "getBean", String.class, name);
                    if (bean == null) {
                        continue;
                    }
                    Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                    int count = clearCaches(bean, classes, 0, visited);
                    if (count > 0) {
                        cleared += count;
                        HotReloadLog.debug("[ecosystem] cleared SAP cache fields for bean '" + name + "'");
                    }
                } catch (Throwable t) {
                    Throwable cause = FrameworkReflection.unwrap(t);
                    HotReloadLog.debug("[ecosystem] SAP bean '" + name + "' cache cleanup skipped: " + cause);
                }
            }
        }
        return cleared;
    }

    private static boolean isSapRelatedBean(Object context, String name) {
        if (matchesSapBeanName(name)) {
            return true;
        }
        try {
            Object type = FrameworkReflection.invokeWithArg(context, "getType", String.class, name);
            if (type instanceof Class<?> clazz && matchesSapBeanName(clazz.getSimpleName())) {
                return true;
            }
        } catch (Throwable ignored) {
            // 类型不可读时按 bean 名判断
        }
        return false;
    }

    private static boolean matchesSapBeanName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("type") || lower.contains("model")
                || lower.contains("flexiblesearch") || lower.contains("cache");
    }
}
