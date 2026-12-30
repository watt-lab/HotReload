package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.MergedAnnotations.SearchStrategy;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OpenFeign 客户端热刷新器（包内私有）。
 *
 * <p>{@code @FeignClient} 接口在启动期由 {@code FeignClientFactoryBean} 生成代理并缓存为单例，接口上的
 * 方法/注解修改不会触发重建。类重定义后这里遍历活跃 Spring 上下文：识别带 {@code @FeignClient} 的
 * 重定义接口对应的 {@code FeignClientFactoryBean} Bean，清理 Feign 命名子上下文/契约解析缓存，
 * 再 {@code destroySingleton(beanName)} + {@code getBean(beanName)} 重新触发代理创建。</p>
 *
 * <p>Spring Cloud OpenFeign 属于可选依赖：全部通过类存在守卫 + 反射访问，类缺失时安全跳过；
 * 非接口 / 非 {@code @FeignClient} 类不改；逐上下文、逐 Bean 隔离异常，不影响其它 Bean 与插件主流程。</p>
 */
final class SpringOpenFeignRefresher {

    private static final String FEIGN_CLIENT_ANNOTATION = "org.springframework.cloud.openfeign.FeignClient";
    private static final String FEIGN_CLIENT_FACTORY_BEAN = "FeignClientFactoryBean";
    private static final String FEIGN_CLIENT_FACTORY_CLASS =
            "org.springframework.cloud.openfeign.FeignClientFactory";
    private static final String FEIGN_CONTRACT_CLASS = "feign.Contract";
    private static final String[] FEIGN_STATIC_CACHE_CLASSES = {
            "org.springframework.cloud.openfeign.support.SpringMvcContract",
            "feign.Contract$BaseContract",
            "feign.Contract"
    };

    private SpringOpenFeignRefresher() {
    }

    /**
     * 对被重定义的类，若为带 {@code @FeignClient} 的接口则重建其在各活跃上下文中的 Feign 客户端代理。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> cls : classes) {
            if (cls != null) {
                targets.add(cls);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            if (context == null) {
                continue;
            }
            try {
                refreshContext(context, targets);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] OpenFeign refresh failed for context "
                        + SpringFieldSupport.safeName(context) + ": " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, Collection<Class<?>> classes) {
        ClassLoader loader = beanClassLoader(context);
        Class<?> annotationType = loadClass(FEIGN_CLIENT_ANNOTATION, loader);
        if (annotationType == null || !annotationType.isAnnotation()) {
            HotReloadLog.debug("[spring] OpenFeign is not on the classpath, @FeignClient refresh skipped");
            return;
        }
        ConfigurableListableBeanFactory beanFactory = context.getBeanFactory();
        for (Class<?> cls : classes) {
            try {
                if (!cls.isInterface()) {
                    continue;
                }
                if (!hasFeignClientAnnotation(cls, annotationType)) {
                    continue;
                }
                refreshClient(beanFactory, cls);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] OpenFeign client refresh failed for " + cls.getName()
                        + " in context " + SpringFieldSupport.safeName(context) + ": " + t, t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean hasFeignClientAnnotation(Class<?> cls, Class<?> annotationType) {
        try {
            if (AnnotatedElementUtils.hasAnnotation(cls, (Class<? extends Annotation>) annotationType)) {
                return true;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @FeignClient on " + cls.getName() + ": " + t);
        }
        try {
            return MergedAnnotations.from(cls, SearchStrategy.TYPE_HIERARCHY).stream()
                    .anyMatch(merged -> FEIGN_CLIENT_ANNOTATION.equals(merged.getType().getName()));
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 定位 FeignClientFactoryBean 并重建
    // ------------------------------------------------------------------

    private static void refreshClient(ConfigurableListableBeanFactory beanFactory, Class<?> iface) {
        List<String> beanNames = findClientFactoryBeanNames(beanFactory, iface);
        if (beanNames.isEmpty()) {
            HotReloadLog.debug("[spring] no FeignClientFactoryBean found for " + iface.getName());
            return;
        }
        for (String beanName : beanNames) {
            try {
                refreshClientBean(beanFactory, beanName, iface);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] OpenFeign client refresh failed for bean '" + beanName
                        + "' (" + iface.getName() + "): " + t, t);
            }
        }
    }

    private static List<String> findClientFactoryBeanNames(ConfigurableListableBeanFactory beanFactory,
                                                           Class<?> iface) {
        Set<String> candidates = new LinkedHashSet<>();
        String[] definitionNames;
        try {
            definitionNames = beanFactory.getBeanDefinitionNames();
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot list bean definitions for OpenFeign refresh: " + t);
            definitionNames = new String[0];
        }
        for (String beanName : definitionNames) {
            try {
                String beanClassName = SpringFieldSupport.resolveBeanClassName(beanFactory, beanName);
                boolean looksLikeFactory = beanClassName != null && beanClassName.contains(FEIGN_CLIENT_FACTORY_BEAN);
                boolean productMatches = sameClass(safeGetType(beanFactory, beanName), iface);
                if (!looksLikeFactory && !productMatches) {
                    Class<?> factoryType = safeGetType(beanFactory,
                            BeanFactory.FACTORY_BEAN_PREFIX + beanName);
                    looksLikeFactory = factoryType != null
                            && factoryType.getName().contains(FEIGN_CLIENT_FACTORY_BEAN);
                }
                if (!looksLikeFactory && !productMatches) {
                    continue;
                }
                if (matchesFactoryBean(beanFactory, beanName, iface, looksLikeFactory, productMatches)) {
                    candidates.add(beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] OpenFeign candidate scan skipped for bean '" + beanName + "': " + t);
            }
        }
        return new ArrayList<>(candidates);
    }

    private static boolean matchesFactoryBean(ConfigurableListableBeanFactory beanFactory,
                                              String beanName,
                                              Class<?> iface,
                                              boolean looksLikeFactory,
                                              boolean productMatches) {
        Object factoryBean = resolveFactoryBeanInstance(beanFactory, beanName);
        boolean instanceLooksFactory = false;
        Class<?> declaredType = null;
        if (factoryBean != null) {
            instanceLooksFactory = factoryBean.getClass().getName().contains(FEIGN_CLIENT_FACTORY_BEAN);
            Object typeValue = SpringFieldSupport.readField(factoryBean, "type");
            if (typeValue instanceof Class<?> type) {
                declaredType = type;
            }
        }
        boolean factoryLike = looksLikeFactory || instanceLooksFactory;
        if (declaredType != null) {
            return sameClass(declaredType, iface) && (factoryLike || factoryBean instanceof FactoryBean<?>);
        }
        if (factoryBean != null && !(factoryBean instanceof FactoryBean<?>)) {
            return false;
        }
        if (!factoryLike) {
            return false;
        }
        if (productMatches) {
            return true;
        }
        return sameClass(safeGetType(beanFactory, beanName), iface);
    }

    private static Object resolveFactoryBeanInstance(ConfigurableListableBeanFactory beanFactory,
                                                     String beanName) {
        try {
            return beanFactory.getBean(BeanFactory.FACTORY_BEAN_PREFIX + beanName);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot resolve FeignClientFactoryBean instance for bean '"
                    + beanName + "': " + t);
            return null;
        }
    }

    private static void refreshClientBean(ConfigurableListableBeanFactory beanFactory,
                                          String beanName,
                                          Class<?> iface) {
        boolean instantiated;
        try {
            instantiated = beanFactory.containsSingleton(beanName);
        } catch (Throwable t) {
            instantiated = false;
        }
        if (!instantiated) {
            HotReloadLog.debug("[spring] Feign client bean '" + beanName
                    + "' is not instantiated yet, rebuild not needed");
            return;
        }
        Object factoryBean = resolveFactoryBeanInstance(beanFactory, beanName);
        try {
            clearFeignCaches(beanFactory, factoryBean, iface);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] OpenFeign cache cleanup skipped for bean '" + beanName
                    + "': " + t);
        }
        if (!destroySingleton(beanFactory, beanName)) {
            HotReloadLog.warn("[spring] OpenFeign destroySingleton failed for bean '" + beanName
                    + "' (" + iface.getName() + "): singleton destroy method unavailable");
            return;
        }
        try {
            Object rebuilt = beanFactory.getBean(beanName);
            if (rebuilt == null) {
                HotReloadLog.warn("[spring] OpenFeign client rebuild returned null for bean '"
                        + beanName + "' (" + iface.getName() + ")");
                return;
            }
            HotReloadLog.info("[spring] OpenFeign client rebuilt for bean '" + beanName
                    + "' (" + iface.getName() + ")");
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] OpenFeign client rebuild failed for bean '" + beanName
                    + "' (" + iface.getName() + "): " + t, t);
        }
    }

    // ------------------------------------------------------------------
    // Feign 缓存尽力清理
    // ------------------------------------------------------------------

    private static void clearFeignCaches(ConfigurableListableBeanFactory beanFactory,
                                         Object factoryBean,
                                         Class<?> iface) {
        clearFeignNamedContexts(beanFactory, factoryBean, iface);
        clearFeignContractCaches(beanFactory, iface);
        clearFeignStaticCaches(beanFactory, iface);
    }

    /**
     * 清理 {@code FeignClientFactory}（NamedContextFactory）里当前客户端对应的子上下文缓存，
     * 使重建时按新接口/新配置重新创建 Feign 子上下文。
     */
    private static void clearFeignNamedContexts(ConfigurableListableBeanFactory beanFactory,
                                                Object factoryBean,
                                                Class<?> iface) {
        String[] holderNames;
        try {
            holderNames = SpringFieldSupport.findBeansOfType(beanFactory, FEIGN_CLIENT_FACTORY_CLASS);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot look up FeignClientFactory beans: " + t);
            return;
        }
        if (holderNames == null || holderNames.length == 0) {
            return;
        }
        Set<String> keys = new LinkedHashSet<>();
        addIfNotBlank(keys, stringField(factoryBean, "contextId"));
        addIfNotBlank(keys, stringField(factoryBean, "name"));
        addIfNotBlank(keys, iface.getName());
        for (String holderName : holderNames) {
            try {
                Object holder = beanFactory.getBean(holderName);
                Object contextsValue = SpringFieldSupport.readField(holder, "contexts");
                if (!(contextsValue instanceof Map<?, ?> contexts)) {
                    continue;
                }
                List<Object> matchingKeys = new ArrayList<>();
                try {
                    for (Object key : contexts.keySet()) {
                        if (key instanceof String name && keys.contains(name)) {
                            matchingKeys.add(key);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot scan OpenFeign child contexts: " + t);
                    continue;
                }
                for (Object key : matchingKeys) {
                    Object child = null;
                    try {
                        child = contexts.remove(key);
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] cannot remove OpenFeign child context '" + key + "': " + t);
                    }
                    if (child != null) {
                        closeQuietly(child);
                        HotReloadLog.debug("[spring] cleared OpenFeign child context '" + key
                                + "' for " + iface.getName());
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] OpenFeign child context cleanup skipped for holder '"
                        + holderName + "': " + t);
            }
        }
    }

    private static void clearFeignContractCaches(ConfigurableListableBeanFactory beanFactory, Class<?> iface) {
        String[] contractBeanNames;
        try {
            contractBeanNames = SpringFieldSupport.findBeansOfType(beanFactory, FEIGN_CONTRACT_CLASS);
        } catch (Throwable t) {
            return;
        }
        if (contractBeanNames == null || contractBeanNames.length == 0) {
            return;
        }
        for (String beanName : contractBeanNames) {
            try {
                Object contract = beanFactory.getBean(beanName);
                if (contract == null) {
                    continue;
                }
                int cleared = clearClassKeyedCaches(contract, iface);
                if (cleared > 0) {
                    HotReloadLog.debug("[spring] cleared " + cleared
                            + " Feign contract cache entry(ies) on bean '" + beanName
                            + "' for " + iface.getName());
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] Feign contract cache cleanup skipped for bean '"
                        + beanName + "': " + t);
            }
        }
    }

    private static void clearFeignStaticCaches(ConfigurableListableBeanFactory beanFactory, Class<?> iface) {
        ClassLoader loader = null;
        try {
            loader = beanFactory.getBeanClassLoader();
        } catch (Throwable ignored) {
            // use own loader below
        }
        for (String className : FEIGN_STATIC_CACHE_CLASSES) {
            Class<?> type = loadClass(className, loader);
            if (type == null) {
                continue;
            }
            try {
                int cleared = clearStaticCaches(type, iface);
                if (cleared > 0) {
                    HotReloadLog.debug("[spring] cleared " + cleared + " static Feign cache entry(ies) on "
                            + className + " for " + iface.getName());
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] static Feign cache cleanup skipped for " + className + ": " + t);
            }
        }
    }

    private static int clearStaticCaches(Class<?> type, Class<?> iface) {
        int cleared = 0;
        for (Field field : type.getDeclaredFields()) {
            try {
                if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                if (!isCacheField(field)) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof Map<?, ?> map) {
                    cleared += removeMatchingEntries(map, iface);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] static Feign cache field skipped: " + type.getName()
                        + "." + field.getName() + ": " + t);
            }
        }
        return cleared;
    }

    private static int clearClassKeyedCaches(Object target, Class<?> iface) {
        int cleared = 0;
        for (Class<?> current = target.getClass();
             current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    if (!isCacheField(field)) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof Map<?, ?> map) {
                        cleared += removeMatchingEntries(map, iface);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] Feign contract cache field skipped: " + current.getName()
                            + "." + field.getName() + ": " + t);
                }
            }
        }
        return cleared;
    }

    private static boolean isCacheField(Field field) {
        if (!Map.class.isAssignableFrom(field.getType())) {
            return false;
        }
        String name = field.getName().toLowerCase(Locale.ROOT);
        return name.contains("cache") || name.contains("metadata");
    }

    private static int removeMatchingEntries(Map<?, ?> map, Class<?> iface) {
        int cleared = 0;
        List<Object> keys = new ArrayList<>();
        try {
            for (Object key : map.keySet()) {
                if (cacheKeyMatches(key, iface)) {
                    keys.add(key);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot scan Feign cache map: " + t);
            return 0;
        }
        for (Object key : keys) {
            try {
                if (map.remove(key) != null) {
                    cleared++;
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot remove Feign cache entry " + key + ": " + t);
            }
        }
        return cleared;
    }

    private static boolean cacheKeyMatches(Object key, Class<?> iface) {
        if (key instanceof Class<?> keyClass) {
            return sameClass(keyClass, iface);
        }
        if (key instanceof Method method) {
            Class<?> declaring = method.getDeclaringClass();
            return sameClass(declaring, iface);
        }
        if (key instanceof String name) {
            return name.equals(iface.getName()) || name.contains(iface.getName());
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 通用辅助
    // ------------------------------------------------------------------

    /**
     * 反射调用 {@code destroySingleton(String)}：Spring 7 的 {@code ConfigurableListableBeanFactory}
     * 接口不再声明该方法，实际实现（DefaultSingletonBeanRegistry）仍提供。
     */
    private static boolean destroySingleton(ConfigurableListableBeanFactory beanFactory, String beanName) {
        if (beanFactory == null || beanName == null) {
            return false;
        }
        try {
            Method method = SpringFieldSupport.findMethod(beanFactory.getClass(),
                    "destroySingleton", String.class);
            if (method == null) {
                HotReloadLog.debug("[spring] bean factory " + beanFactory.getClass().getName()
                        + " has no destroySingleton(String)");
                return false;
            }
            method.invoke(beanFactory, beanName);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] destroySingleton('" + beanName + "') failed: " + t);
            return false;
        }
    }

    private static Class<?> safeGetType(ConfigurableListableBeanFactory beanFactory,
                                        String beanName,
                                        boolean allowFactoryBeanInit) {
        try {
            return beanFactory.getType(beanName, allowFactoryBeanInit);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> safeGetType(ConfigurableListableBeanFactory beanFactory, String beanName) {
        return safeGetType(beanFactory, beanName, false);
    }

    private static ClassLoader beanClassLoader(ConfigurableApplicationContext context) {
        try {
            ClassLoader loader = context.getClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // try next loader
        }
        try {
            ClassLoader loader = context.getBeanFactory().getBeanClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // try next loader
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : SpringOpenFeignRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        if (name == null) {
            return null;
        }
        try {
            ClassLoader effective = loader != null ? loader : SpringOpenFeignRefresher.class.getClassLoader();
            return Class.forName(name, false, effective);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static boolean sameClass(Class<?> a, Class<?> b) {
        return a == b || (a != null && b != null && a.getName().equals(b.getName()));
    }

    private static String stringField(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        Object value = SpringFieldSupport.readField(target, fieldName);
        return value instanceof String s ? s : null;
    }

    private static void addIfNotBlank(Set<String> keys, String value) {
        if (value != null && !value.isBlank()) {
            keys.add(value);
        }
    }

    private static void closeQuietly(Object closeable) {
        if (closeable == null) {
            return;
        }
        try {
            if (closeable instanceof AutoCloseable autoCloseable) {
                autoCloseable.close();
                return;
            }
            Method close = SpringFieldSupport.findMethod(closeable.getClass(), "close");
            if (close != null) {
                close.invoke(closeable);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot close OpenFeign child context: " + t);
        }
    }
}
