package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bean 刷新、注销与删除：
 * 类重定义或配置变更后销毁并重建受影响的单例（连带依赖它们的 Bean）；
 * 若重定义的是 @Configuration 类，先同步其 @Bean 方法的增删；
 * 类被删除或不再标注 @Component 时，销毁并注销对应的 Bean 定义。
 */
final class SpringBeanRefresher {

    private static final String COMPONENT_ANNOTATION = "org.springframework.stereotype.Component";
    private static final String CONFIGURATION_ANNOTATION = "org.springframework.context.annotation.Configuration";
    private static final String SCOPED_PROXY_FACTORY_BEAN = "org.springframework.aop.scope.ScopedProxyFactoryBean";

    private SpringBeanRefresher() {
    }

    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        Map<String, Class<?>> changedClasses = new LinkedHashMap<>();
        for (Class<?> cls : classes) {
            changedClasses.put(cls.getName(), cls);
        }
        HotReloadLog.debug("[spring] refreshForClasses " + changedClasses.keySet()
                + ", contexts=" + SpringContextRegistry.activeContexts().size());
        // 类重定义后注解可能变化，先清掉 Spring 的注解缓存，避免读到旧的 @RequestMapping / @Component 等
        try {
            ReflectionUtils.clearCache();
            AnnotationUtils.clearCache();
        } catch (Throwable ignored) {
            // ignore
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                removeNonComponentBeans(context, changedClasses);
                refreshContext(context, changedClasses);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] bean refresh failed for " + safeName(context) + ": " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, Map<String, Class<?>> changedClasses) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Set<String> affected = new LinkedHashSet<>();
        List<SecurityReload> securityReloads = new ArrayList<>();
        for (String beanName : factory.getBeanDefinitionNames()) {
            if (isScopedProxyDefinition(factory, beanName)) {
                // 作用域代理由 scopedTarget.<name> 真实 Bean 的刷新驱动，代理单例保持稳定
                continue;
            }
            String beanClassName = resolveBeanClassName(factory, beanName);
            Class<?> changedClass = findChangedClass(beanClassName, changedClasses);
            if (changedClass == null) {
                changedClass = findChangedBeanClass(factory, beanName, changedClasses);
            }
            if (changedClass != null) {
                if (SpringSecurityReloadGuard.hasFilterChainBean(changedClass)
                        || SpringSecurityReloadGuard.hasExistingFilterChainBean(factory, beanName, changedClass)) {
                    // 混合 Bean 配置类：安全链由 Guard 原地重建，普通 @Bean 产物仍交给现有 Bean 刷新流程
                    addNonSecurityFactoryBeans(factory, beanName, changedClass, affected);
                    securityReloads.add(new SecurityReload(beanName, changedClass,
                            SpringSecurityReloadGuard.capture(factory, beanName, changedClass)));
                } else {
                    affected.add(beanName);
                }
            }
        }
        if (!affected.isEmpty()) {
            HotReloadLog.debug("[spring] affected beans " + affected + " for " + changedClasses.keySet());
            // 变更的若是 @Configuration 类，先同步其 @Bean 方法定义的增删
            for (String beanName : new LinkedHashSet<>(affected)) {
                String beanClassName = resolveBeanClassName(factory, beanName);
                Class<?> changedClass = findChangedClass(beanClassName, changedClasses);
                if (changedClass != null && SpringBeanDefinitionSyncer.isConfigurationClass(changedClass)) {
                    SpringBeanDefinitionSyncer.sync(context, beanName, changedClass);
                }
            }
            // @Configuration 类变化时，其 @Bean 方法产出的 Bean 也要重建
            Set<String> configBeans = Set.copyOf(affected);
            for (String beanName : factory.getBeanDefinitionNames()) {
                try {
                    BeanDefinition definition = factory.getBeanDefinition(beanName);
                    String factoryBeanName = definition.getFactoryBeanName();
                    if (factoryBeanName != null && configBeans.contains(factoryBeanName)) {
                        affected.add(beanName);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            refreshBeans(context, affected);
        }
        // 普通 Bean 刷新后再重建安全链：链方法额外参数可解析到本次刷新后的依赖 Bean
        for (SecurityReload reload : securityReloads) {
            if (!SpringSecurityReloadGuard.reload(context, reload.configName(), reload.changedClass(), reload.capture())) {
                HotReloadLog.warn("[spring] security filter chain not updated for "
                        + reload.changedClass().getName() + "; restart required");
            } else if (SpringBeanDefinitionSyncer.isConfigurationClass(reload.changedClass())
                    && !hasInheritedBeanMethods(reload.changedClass())) {
                // 混合配置类的普通 @Bean 方法增删与纯配置类一致；继承方法场景不调用（避免误删父类 @Bean 定义）
                SpringBeanDefinitionSyncer.sync(context, reload.configName(), reload.changedClass());
            }
        }
        if (!affected.isEmpty()) {
            SpringEventListenerRefresher.refreshListeners(context, affected);
            SpringMvcRouteRefresher.refreshRoutes(context);
        }
    }

    /**
     * 混合 Bean 的 Security 配置类：收集非 SecurityFilterChain 的 @Bean 产物，让现有 Bean 刷新流程处理。
     * 配置类本身不销毁/重建，避免影响已替换的过滤链状态。
     */
    private static void addNonSecurityFactoryBeans(ConfigurableListableBeanFactory factory, String configName,
                                                   Class<?> changedClass, Set<String> affected) {
        try {
            Class<?> chainType = Class.forName("org.springframework.security.web.SecurityFilterChain", false,
                    changedClass.getClassLoader());
            for (String name : factory.getBeanDefinitionNames()) {
                try {
                    BeanDefinition definition = factory.getBeanDefinition(name);
                    if (!configName.equals(definition.getFactoryBeanName())) continue;
                    Class<?> beanType = factory.getType(name, false);
                    if (beanType == null || chainType.isAssignableFrom(beanType)) continue;
                    affected.add(name);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable ignored) {
            // Spring Security is optional.
        }
    }

    static boolean hasInheritedBeanMethods(Class<?> configClass) {
        if (configClass == null) return false;
        for (Class<?> parent = configClass.getSuperclass();
             parent != null && parent != Object.class; parent = parent.getSuperclass()) {
            if (declaresBeanMethod(parent)) return true;
        }
        for (Class<?> iface : configClass.getInterfaces()) {
            if (declaresBeanMethod(iface)) return true;
        }
        return false;
    }

    private static boolean declaresBeanMethod(Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            if (SpringAnnotations.hasAnnotation(method.getAnnotations(),
                    "org.springframework.context.annotation.Bean", 0)) {
                return true;
            }
        }
        return false;
    }

    private record SecurityReload(String configName, Class<?> changedClass,
                                  SpringSecurityReloadGuard.Capture capture) { }

    /**
     * 已删除类对应的 Bean 注销（类文件删除事件）。
     */
    static void removeForDeletedClasses(Collection<String> classNames) {
        if (classNames == null || classNames.isEmpty()) {
            return;
        }
        Set<String> wanted = new LinkedHashSet<>(classNames);
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                Set<String> matched = new LinkedHashSet<>();
                for (String beanName : factory.getBeanDefinitionNames()) {
                    String beanClassName = resolveBeanClassName(factory, beanName);
                    if (beanClassName == null) {
                        continue;
                    }
                    for (String deleted : wanted) {
                        if (beanClassName.equals(deleted)
                                || beanClassName.startsWith(deleted + "$$")
                                || beanClassName.startsWith(deleted + "$")) {
                            matched.add(beanName);
                            break;
                        }
                    }
                }
                if (!matched.isEmpty()) {
                    HotReloadLog.info("[spring] removing beans for deleted class(es): " + matched);
                    removeBeanDefinitions(context, matched);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] bean removal failed for deleted classes: " + t, t);
            }
        }
    }

    /**
     * 类重定义后不再标注 @Component / @Configuration 的 Bean 注销。
     */
    private static void removeNonComponentBeans(ConfigurableApplicationContext context,
                                                Map<String, Class<?>> changedClasses) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            Set<String> toRemove = new LinkedHashSet<>();
            for (String beanName : factory.getBeanDefinitionNames()) {
                // @Bean 工厂方法产出的 Bean 由配置类同步/刷新流程管理，不按产品类注解判定注销；
                // 作用域代理（ScopedProxyFactoryBean）由 scopedTarget.<name> 真实 Bean 管理，同样不注销
                if (isFactoryBeanDefinition(factory, beanName) || isScopedProxyDefinition(factory, beanName)) {
                    continue;
                }
                String beanClassName = resolveBeanClassName(factory, beanName);
                Class<?> changed = findChangedClass(beanClassName, changedClasses);
                if (changed == null) {
                    changed = findChangedBeanClass(factory, beanName, changedClasses);
                }
                if (changed == null) {
                    continue;
                }
                if (SpringSecurityReloadGuard.hasFilterChainBean(changed)
                        || SpringSecurityReloadGuard.hasExistingFilterChainBean(factory, beanName, changed)) {
                    continue;
                }
                if (changed.isInterface()) {
                    // 接口本身不会被组件扫描注册为 @Component Bean；其产物 Bean 由 FactoryBean 提供
                    // （MyBatis Mapper、OpenFeign 客户端等），接口重定义后不得按"不再 @Component"注销
                    continue;
                }
                boolean component = SpringAnnotations.hasAnnotation(changed, COMPONENT_ANNOTATION)
                        || SpringAnnotations.hasAnnotation(changed, CONFIGURATION_ANNOTATION);
                if (component) {
                    continue;
                }
                toRemove.add(beanName);
            }
            if (!toRemove.isEmpty()) {
                HotReloadLog.info("[spring] bean(s) no longer @Component, removing: " + toRemove);
                removeBeanDefinitions(context, toRemove);
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] non-component bean removal failed: " + t, t);
        }
    }

    /**
     * 销毁并注销 Bean 定义，并重建依赖它们且仍保留定义的 Bean。
     */
    private static void removeBeanDefinitions(ConfigurableApplicationContext context, Set<String> beanNames) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        if (!(factory instanceof BeanDefinitionRegistry registry)) {
            return;
        }
        Set<String> affected = new LinkedHashSet<>(beanNames);
        Deque<String> queue = new ArrayDeque<>(beanNames);
        while (!queue.isEmpty()) {
            String name = queue.poll();
            try {
                for (String dependent : factory.getDependentBeans(name)) {
                    if (affected.add(dependent)) {
                        queue.add(dependent);
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        List<String> instantiated = new ArrayList<>();
        for (String name : affected) {
            if (isSingleton(factory, name) && factory.containsSingleton(name)) {
                instantiated.add(name);
            }
        }
        Set<String> destroySeeds = new LinkedHashSet<>();
        for (String name : beanNames) {
            if (factory.containsSingleton(name)) {
                destroySeeds.add(name);
            }
        }
        Set<String> lifecycleStopped = SpringLifecycleReload.stop(context, destroySeeds);
        for (String name : beanNames) {
            try {
                if (factory.containsSingleton(name)) {
                    destroySingleton(factory, name);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] destroy singleton failed for " + name + ": " + t);
            }
            try {
                registry.removeBeanDefinition(name);
            } catch (Throwable ignored) {
                // ignore
            }
        }
        SpringEventListenerRefresher.removeListeners(context, beanNames);
        for (String name : instantiated) {
            if (beanNames.contains(name) || factory.containsSingleton(name)) {
                continue;
            }
            try {
                if (registry.containsBeanDefinition(name)) {
                    Object recreated = factory.getBean(name);
                    SpringAopProxyWrapper.wrap(factory, name, recreated);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to recreate dependent bean '" + name + "': " + t);
            }
        }
        SpringLifecycleReload.start(context, lifecycleStopped);
        SpringMvcRouteRefresher.refreshRoutes(context);
    }

    /**
     * 销毁并重建给定 Bean（以及依赖它们的 Bean），仅处理已经实例化的单例。
     */
    static void refreshBeans(ConfigurableApplicationContext context, Collection<String> seeds) {
        if (seeds == null || seeds.isEmpty()) {
            return;
        }
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Set<String> all = new LinkedHashSet<>(seeds);
        Deque<String> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            String name = queue.poll();
            String[] dependents;
            try {
                dependents = factory.getDependentBeans(name);
            } catch (Throwable t) {
                dependents = new String[0];
            }
            for (String dependent : dependents) {
                if (all.add(dependent)) {
                    queue.add(dependent);
                }
            }
        }
        List<String> instantiated = new ArrayList<>();
        for (String name : all) {
            if (isSingleton(factory, name) && factory.containsSingleton(name)) {
                instantiated.add(name);
            }
        }
        Set<String> destroySeeds = new LinkedHashSet<>();
        for (String name : seeds) {
            if (instantiated.contains(name)) {
                destroySeeds.add(name);
            }
        }
        Set<String> lifecycleStopped = SpringLifecycleReload.stop(context, destroySeeds);
        for (String name : destroySeeds) {
            try {
                destroySingleton(factory, name);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] destroySingleton failed for " + name + ": " + t);
            }
        }
        int refreshed = 0;
        for (String name : instantiated) {
            if (factory.containsSingleton(name)) {
                continue;
            }
            try {
                Object recreated = factory.getBean(name);
                SpringAopProxyWrapper.wrap(factory, name, recreated);
                refreshed++;
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to recreate bean '" + name + "': " + t, t);
            }
        }
        SpringLifecycleReload.start(context, lifecycleStopped);
        if (refreshed > 0) {
            HotReloadLog.info("[spring] refreshed " + refreshed + " bean(s) in " + safeName(context));
        }
    }

    /**
     * Spring 7 把 destroySingleton 从接口移到了 DefaultSingletonBeanRegistry 实现上，这里做兼容调用。
     */
    private static void destroySingleton(ConfigurableListableBeanFactory factory, String beanName) throws Exception {
        if (factory instanceof DefaultSingletonBeanRegistry defaultRegistry) {
            defaultRegistry.destroySingleton(beanName);
            return;
        }
        var method = factory.getClass().getMethod("destroySingleton", String.class);
        method.invoke(factory, beanName);
    }

    /**
     * 按 Bean 定义里的类名无法匹配时，按实际单例的目标类（兼容 Spring AOP JDK/CGLIB 代理与 @Bean 方法定义）匹配。
     */
    private static Class<?> findChangedBeanClass(ConfigurableListableBeanFactory factory, String beanName,
                                                 Map<String, Class<?>> changedClasses) {
        try {
            if (factory.containsSingleton(beanName)) {
                Object singleton = factory.getSingleton(beanName);
                Class<?> targetClass = SpringFieldSupport.targetClass(singleton);
                if (targetClass != null) {
                    Class<?> changed = changedClasses.get(targetClass.getName());
                    if (changed != null) {
                        return changed;
                    }
                    changed = findChangedClass(targetClass.getName(), changedClasses);
                    if (changed != null) {
                        return changed;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        try {
            Class<?> beanType = factory.getType(beanName, false);
            if (beanType != null) {
                return findChangedClass(beanType.getName(), changedClasses);
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    /**
     * 是否为作用域代理定义（{@code @Scope(proxyMode = ...)} 生成的 ScopedProxyFactoryBean）。
     * 其目标 Bean 定义名为 {@code scopedTarget.<name>}，刷新应作用于目标 Bean，代理本身保持不动。
     */
    private static boolean isScopedProxyDefinition(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            return SCOPED_PROXY_FACTORY_BEAN.equals(definition.getBeanClassName());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isFactoryBeanDefinition(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            return definition.getFactoryBeanName() != null || definition.getFactoryMethodName() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 按 Bean 定义里的类名匹配被重定义的类；@Configuration 类会被 CGLIB 代理（Foo$$SpringCGLIB$$0），需按前缀识别。
     */
    private static Class<?> findChangedClass(String beanClassName, Map<String, Class<?>> changedClasses) {
        if (beanClassName == null) {
            return null;
        }
        Class<?> direct = changedClasses.get(beanClassName);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, Class<?>> entry : changedClasses.entrySet()) {
            if (beanClassName.startsWith(entry.getKey() + "$$")
                    || beanClassName.startsWith(entry.getKey() + "$")) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean isSingleton(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            return factory.isSingleton(beanName);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String resolveBeanClassName(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            String className = definition.getBeanClassName();
            if (className != null) {
                return className;
            }
            if (definition.getFactoryBeanName() != null) {
                Class<?> type = factory.getType(beanName, false);
                return type == null ? null : type.getName();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            return context.getDisplayName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
