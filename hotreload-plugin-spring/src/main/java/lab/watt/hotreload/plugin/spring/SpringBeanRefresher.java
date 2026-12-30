package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Bean 刷新：类重定义或配置变更后，销毁受影响的单例并重新创建（连带依赖它们的 Bean）。
 */
final class SpringBeanRefresher {

    private SpringBeanRefresher() {
    }

    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        Set<String> changedClassNames = new LinkedHashSet<>();
        for (Class<?> cls : classes) {
            changedClassNames.add(cls.getName());
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                refreshContext(context, changedClassNames);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] bean refresh failed for " + safeName(context) + ": " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, Set<String> changedClassNames) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Set<String> affected = new LinkedHashSet<>();
        for (String beanName : factory.getBeanDefinitionNames()) {
            String beanClassName = resolveBeanClassName(factory, beanName);
            if (beanClassName != null && changedClassNames.contains(beanClassName)) {
                affected.add(beanName);
            }
        }
        if (affected.isEmpty()) {
            return;
        }
        // 变更的若是 @Configuration 类，其 @Bean 方法产出的 Bean 也要重建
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
        for (String name : seeds) {
            if (instantiated.contains(name)) {
                try {
                    destroySingleton(factory, name);
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] destroySingleton failed for " + name + ": " + t);
                }
            }
        }
        int refreshed = 0;
        for (String name : instantiated) {
            if (factory.containsSingleton(name)) {
                continue;
            }
            try {
                factory.getBean(name);
                refreshed++;
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to recreate bean '" + name + "': " + t, t);
            }
        }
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