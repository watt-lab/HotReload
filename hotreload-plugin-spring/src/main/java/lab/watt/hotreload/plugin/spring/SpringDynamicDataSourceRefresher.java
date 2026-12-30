package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * dynamic-datasource {@code @DS} / {@code @DSTransactional} 元数据缓存清理器（包内私有）。
 *
 * <p>dynamic-datasource 通过 {@code DataSourceClassResolver} 缓存「方法 + 类 → 数据源 key」与事务信息
 * （{@code dsCache} / {@code dsTransactionalCache}）。类重定义后注解可能变化，这里从 Spring 上下文里
 * 已实例化的 Bean / AOP 代理的 Advisor 链 / Advisor / 拦截器对象图中定位 resolver 并清空这些 Map，
 * 使下次调用重新解析注解（配合 {@link SpringBeanRefresher} 重建受影响 Bean）。</p>
 *
 * <p>dynamic-datasource 是可选依赖：所有定位均走类名反射守卫，类不存在时安静跳过；
 * 单个 Bean/字段访问或清理失败只记 debug 日志，不影响其它 resolver 与 Spring/MyBatis 流程。</p>
 */
final class SpringDynamicDataSourceRefresher {

    private static final String RESOLVER =
            "com.baomidou.dynamic.datasource.support.DataSourceClassResolver";
    private static final String DYNAMIC_DATASOURCE_PREFIX = "com.baomidou.dynamic.datasource.";
    private static final String SINGLETON_SUPPLIER = "org.springframework.util.function.SingletonSupplier";
    private static final String[] KNOWN_CACHE_FIELDS = {"dsCache", "dsTransactionalCache"};
    private static final String[] CANDIDATE_FIELD_NAMES = {
            "dataSourceClassResolver", "resolver", "advice", "advisor"
    };
    private static final int MAX_DEPTH = 3;

    private SpringDynamicDataSourceRefresher() {
    }

    /**
     * 类重定义后清理活动上下文中所有可定位的 dynamic-datasource resolver 缓存。
     * resolver 缓存是全局的（按方法/类 key），因此清理不区分具体变更类；
     * {@code classes} 参数保留与其它刷新器一致的调用契约。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                Class<?> resolverType = findResolverType(context);
                if (resolverType == null) {
                    HotReloadLog.debug("[spring] dynamic-datasource is not on the classpath, @DS cache refresh skipped");
                    continue;
                }
                clearContext(context, resolverType);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] dynamic-datasource cache refresh skipped for "
                        + safeName(context) + ": " + t);
            }
        }
    }

    private static Class<?> findResolverType(ConfigurableApplicationContext context) {
        ClassLoader loader = context.getClassLoader();
        if (loader == null) {
            loader = SpringDynamicDataSourceRefresher.class.getClassLoader();
        }
        try {
            return Class.forName(RESOLVER, false, loader);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static void clearContext(ConfigurableApplicationContext context, Class<?> resolverType) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> clearedResolvers = Collections.newSetFromMap(new IdentityHashMap<>());
        String contextName = safeName(context);

        // 只遍历已实例化单例，避免提前初始化懒加载 Bean
        Set<String> names = new LinkedHashSet<>();
        try {
            Collections.addAll(names, factory.getSingletonNames());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] dynamic-datasource singleton scan skipped: " + t);
        }
        try {
            Collections.addAll(names, factory.getBeanDefinitionNames());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] dynamic-datasource bean definition scan skipped: " + t);
        }
        for (String name : names) {
            try {
                if (!factory.containsSingleton(name)) {
                    continue;
                }
                Object bean = factory.getSingleton(name);
                if (bean != null) {
                    scan(bean, resolverType, visited, clearedResolvers, 0, contextName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] dynamic-datasource scan skipped for bean '" + name + "': " + t);
            }
        }
    }

    private static void scan(Object target, Class<?> resolverType, Set<Object> visited,
                             Set<Object> clearedResolvers, int depth, String contextName) {
        if (target == null || depth > MAX_DEPTH || !visited.add(target)) {
            return;
        }
        try {
            if (resolverType.isInstance(target)) {
                clearResolverCaches(target, clearedResolvers, contextName);
                return;
            }
            if (target instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    scan(item, resolverType, visited, clearedResolvers, depth + 1, contextName);
                }
                return;
            }
            if (target instanceof Object[] array) {
                for (Object item : array) {
                    scan(item, resolverType, visited, clearedResolvers, depth + 1, contextName);
                }
                return;
            }
            if (SINGLETON_SUPPLIER.equals(target.getClass().getName())) {
                // 只读取已缓存的 singletonInstance，避免触发未使用的懒加载 Bean
                Object instance = SpringFieldSupport.readField(target, "singletonInstance");
                if (instance != null) {
                    scan(instance, resolverType, visited, clearedResolvers, depth + 1, contextName);
                }
            }
            if (target instanceof Advised advised) {
                for (Advisor advisor : advised.getAdvisors()) {
                    scan(advisor, resolverType, visited, clearedResolvers, depth + 1, contextName);
                }
            }
            if (target instanceof Advisor advisor) {
                try {
                    Object advice = advisor.getAdvice();
                    if (advice != null && advice != target) {
                        scan(advice, resolverType, visited, clearedResolvers, depth + 1, contextName);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] dynamic-datasource advisor advice skipped: " + t);
                }
            }
            for (Class<?> current = target.getClass();
                 current != null && current != Object.class;
                 current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    try {
                        if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                            continue;
                        }
                        if (!isCandidateField(field, resolverType)) {
                            continue;
                        }
                        field.setAccessible(true);
                        Object value = field.get(target);
                        if (value == null) {
                            continue;
                        }
                        if (resolverType.isInstance(value)) {
                            clearResolverCaches(value, clearedResolvers, contextName);
                        } else if (isTraversable(value, resolverType)) {
                            scan(value, resolverType, visited, clearedResolvers, depth + 1, contextName);
                        }
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] dynamic-datasource field skipped on "
                                + current.getName() + "." + field.getName() + ": " + t);
                    }
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] dynamic-datasource object scan skipped for "
                    + target.getClass().getName() + ": " + t);
        }
    }

    private static boolean isCandidateField(Field field, Class<?> resolverType) {
        Class<?> fieldType = field.getType();
        if (resolverType.isAssignableFrom(fieldType)) {
            return true;
        }
        if (fieldType.getName().startsWith(DYNAMIC_DATASOURCE_PREFIX)) {
            return true;
        }
        String name = field.getName();
        for (String candidate : CANDIDATE_FIELD_NAMES) {
            if (candidate.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTraversable(Object value, Class<?> resolverType) {
        if (value == null) {
            return false;
        }
        if (resolverType.isInstance(value)) {
            return true;
        }
        if (value instanceof Advised || value instanceof Advisor) {
            return true;
        }
        if (value instanceof Iterable<?> || value instanceof Object[]) {
            return true;
        }
        String className = value.getClass().getName();
        return className.startsWith(DYNAMIC_DATASOURCE_PREFIX)
                || SINGLETON_SUPPLIER.equals(className);
    }

    private static void clearResolverCaches(Object resolver, Set<Object> clearedResolvers, String contextName) {
        if (resolver == null || !clearedResolvers.add(resolver)) {
            return;
        }
        Set<String> clearedFields = new LinkedHashSet<>();
        for (Class<?> current = resolver.getClass();
             current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    if (!isCacheFieldName(field.getName())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(resolver);
                    if (!(value instanceof Map<?, ?> map)) {
                        continue;
                    }
                    if (!map.isEmpty()) {
                        map.clear();
                        clearedFields.add(field.getName());
                    }
                } catch (Throwable t) {
                    // 单项字段失败隔离，继续清理同一 resolver 的其它缓存字段
                    HotReloadLog.debug("[spring] dynamic-datasource cache clear skipped ("
                            + current.getName() + "." + field.getName() + "): " + t);
                }
            }
        }
        if (!clearedFields.isEmpty()) {
            HotReloadLog.debug("[spring] cleared dynamic-datasource resolver caches "
                    + clearedFields + " in " + contextName);
        }
    }

    private static boolean isCacheFieldName(String name) {
        if (name == null) {
            return false;
        }
        for (String known : KNOWN_CACHE_FIELDS) {
            if (known.equals(name)) {
                return true;
            }
        }
        // 兼容不同版本 resolver 的其它 *Cache Map 字段
        return name.toLowerCase(Locale.ROOT).contains("cache");
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            return context.getDisplayName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
