package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
 * Grails / Groovy 框架适配器：
 * <ul>
 *     <li>存在 {@code groovy.lang.GroovySystem} 时，通过 {@code getMetaClassRegistry().removeMetaClass(Class)}
 *     清除每个 changed class 的旧 MetaClass，避免 Groovy 方法/属性缓存命中旧类元数据；</li>
 *     <li>存在 Groovy/Grails 且 Spring {@code SpringContextRegistry} 可用时，遍历活跃 Spring 上下文，
 *     对 bean 名含 {@code grailsApplication} 或类型名含 {@code GrailsApplication} 的 Bean 清理
 *     字段名含 {@code cache}/{@code artefact}/{@code converter} 的 Map/Collection 缓存。</li>
 * </ul>
 *
 * <p>Groovy/Grails 不在 classpath 时安静跳过；单个类/Bean/字段异常隔离。</p>
 */
final class GrailsFrameworkAdapter {

    private static final String GROOVY_SYSTEM = "groovy.lang.GroovySystem";
    private static final String[] GRAILS_APPLICATION_CLASSES = {
            "grails.core.GrailsApplication",
            "org.grails.core.DefaultGrailsApplication",
            "org.codehaus.groovy.grails.commons.GrailsApplication"
    };
    private static final int MAX_DEPTH = 2;

    private GrailsFrameworkAdapter() {
    }

    static void refresh(Collection<Class<?>> classes) throws Exception {
        Class<?> groovySystem = FrameworkReflection.loadClass(GROOVY_SYSTEM);
        boolean grailsPresent = groovySystem != null;
        if (!grailsPresent) {
            for (String className : GRAILS_APPLICATION_CLASSES) {
                if (FrameworkReflection.loadClass(className) != null) {
                    grailsPresent = true;
                    break;
                }
            }
        }
        if (!grailsPresent) {
            HotReloadLog.debug("[ecosystem] Groovy/Grails is not on the classpath, cache cleanup skipped");
            return;
        }
        int metaClassesRemoved = 0;
        if (groovySystem != null) {
            try {
                metaClassesRemoved = removeMetaClasses(groovySystem, classes);
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] Groovy MetaClass cleanup skipped: " + cause);
            }
        }
        int beanCacheEntriesCleared = clearGrailsApplicationBeans(classes);
        if (metaClassesRemoved > 0 || beanCacheEntriesCleared > 0) {
            HotReloadLog.info("[ecosystem] cleared Grails caches (metaClass=" + metaClassesRemoved
                    + ", beanCacheEntries=" + beanCacheEntriesCleared + ")");
        } else {
            HotReloadLog.debug("[ecosystem] Grails cache cleanup found nothing to clear");
        }
    }

    /**
     * 资源变更命中 Grails 资源（{@code grails-app/} 下的文件、{@code resources.groovy}、{@code *.gsp} 等）时
     * 清理 GrailsApplication Bean 缓存。
     */
    static void onResourceChanged(Collection<Path> paths) throws Exception {
        if (!containsGrailsResource(paths)) {
            return;
        }
        refresh(Collections.emptyList());
    }

    static boolean containsGrailsResource(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (Path path : paths) {
            if (path == null) {
                continue;
            }
            Path fileName = path.getFileName();
            if (fileName != null) {
                String name = fileName.toString().toLowerCase(Locale.ROOT);
                if (name.equals("resources.groovy") || name.equals("application.groovy")
                        || name.endsWith(".gsp") || name.endsWith(".taglib.groovy")) {
                    return true;
                }
            }
            String normalized = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (normalized.contains("grails-app/")) {
                return true;
            }
        }
        return false;
    }

    private static int removeMetaClasses(Class<?> groovySystem, Collection<Class<?>> classes) throws Exception {
        if (classes == null || classes.isEmpty()) {
            return 0;
        }
        Object registry = FrameworkReflection.invokeStaticNoArg(groovySystem, "getMetaClassRegistry");
        if (registry == null) {
            HotReloadLog.debug("[ecosystem] Groovy MetaClassRegistry unavailable, skipped");
            return 0;
        }
        Method removeMetaClass = FrameworkReflection.findMethod(
                registry.getClass(), "removeMetaClass", Class.class);
        if (removeMetaClass == null) {
            HotReloadLog.debug("[ecosystem] Groovy removeMetaClass unavailable, skipped");
            return 0;
        }
        FrameworkReflection.makeAccessible(removeMetaClass);
        int removed = 0;
        for (Class<?> clazz : classes) {
            if (clazz == null) {
                continue;
            }
            try {
                removeMetaClass.invoke(registry, clazz);
                removed++;
            } catch (Throwable t) {
                Throwable cause = FrameworkReflection.unwrap(t);
                HotReloadLog.debug("[ecosystem] Groovy removeMetaClass skipped for " + clazz.getName()
                        + ": " + cause);
            }
        }
        if (removed > 0) {
            HotReloadLog.debug("[ecosystem] removed Groovy MetaClass for " + removed + " changed class(es)");
        }
        return removed;
    }

    private static int clearGrailsApplicationBeans(Collection<Class<?>> classes) {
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
                HotReloadLog.debug("[ecosystem] Grails Spring context bean scan skipped: " + cause);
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
                    if (!isGrailsApplicationBean(context, name)) {
                        continue;
                    }
                    Object bean = FrameworkReflection.invokeWithArg(context, "getBean", String.class, name);
                    if (bean == null) {
                        continue;
                    }
                    Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                    int count = clearBeanCaches(bean, 0, visited);
                    if (count > 0) {
                        cleared += count;
                        HotReloadLog.debug("[ecosystem] cleared Grails cache fields for bean '" + name + "'");
                    }
                } catch (Throwable t) {
                    Throwable cause = FrameworkReflection.unwrap(t);
                    HotReloadLog.debug("[ecosystem] Grails bean '" + name + "' cache cleanup skipped: " + cause);
                }
            }
        }
        return cleared;
    }

    private static boolean isGrailsApplicationBean(Object context, String name) {
        if (name.toLowerCase(Locale.ROOT).contains("grailsapplication")) {
            return true;
        }
        try {
            Object type = FrameworkReflection.invokeWithArg(context, "getType", String.class, name);
            if (type instanceof Class<?> clazz && clazz.getName().contains("GrailsApplication")) {
                return true;
            }
        } catch (Throwable ignored) {
            // 类型不可读时按 bean 名判断
        }
        return false;
    }

    private static int clearBeanCaches(Object target, int depth, Set<Object> visited) {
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
            boolean cacheNamed = lowerName.contains("cache") || lowerName.contains("artefact")
                    || lowerName.contains("artifact") || lowerName.contains("converter");
            Object value;
            try {
                field.setAccessible(true);
                value = field.get(target);
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Grails field " + type.getSimpleName() + "."
                        + field.getName() + " skipped: " + t);
                continue;
            }
            if (value == null) {
                continue;
            }
            if (cacheNamed && value instanceof Map<?, ?> map) {
                try {
                    int size = map.size();
                    map.clear();
                    cleared += size;
                } catch (Throwable t) {
                    HotReloadLog.debug("[ecosystem] Grails cache field '" + lowerName
                            + "' cleanup skipped: " + t);
                }
            } else if (cacheNamed && value instanceof Collection<?> collection) {
                try {
                    int size = collection.size();
                    collection.clear();
                    cleared += size;
                } catch (Throwable t) {
                    HotReloadLog.debug("[ecosystem] Grails cache field '" + lowerName
                            + "' cleanup skipped: " + t);
                }
            } else if (depth < MAX_DEPTH && shouldDescendGrailsBean(field, lowerName, depth)) {
                cleared += clearBeanCaches(value, depth + 1, visited);
            }
        }
        return cleared;
    }

    private static boolean shouldDescendGrailsBean(Field field, String lowerName, int depth) {
        if (lowerName.contains("cache") || lowerName.contains("artefact") || lowerName.contains("artifact")
                || lowerName.contains("converter") || lowerName.contains("grails")
                || lowerName.contains("domain") || lowerName.contains("registry")) {
            return true;
        }
        return depth == 0 && field.getType().getName().startsWith("org.grails");
    }
}
