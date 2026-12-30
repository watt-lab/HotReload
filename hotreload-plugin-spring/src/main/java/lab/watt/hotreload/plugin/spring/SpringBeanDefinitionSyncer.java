package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.beans.factory.support.GenericBeanDefinition;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 同步 @Configuration 类上的 @Bean 方法增删：新增的方法注册 Bean 定义并实例化，删除的方法注销定义并销毁单例。
 */
final class SpringBeanDefinitionSyncer {

    private static final String CONFIGURATION_ANNOTATION = "org.springframework.context.annotation.Configuration";
    private static final String BEAN_ANNOTATION = "org.springframework.context.annotation.Bean";

    private SpringBeanDefinitionSyncer() {
    }

    static boolean isConfigurationClass(Class<?> type) {
        if (SpringAnnotations.hasAnnotation(type, CONFIGURATION_ANNOTATION)) {
            return true;
        }
        for (Method method : type.getDeclaredMethods()) {
            if (hasBeanAnnotation(method)) {
                return true;
            }
        }
        return false;
    }

    static void sync(ConfigurableApplicationContext context, String configBeanName, Class<?> configClass) {
        try {
            HotReloadLog.debug("[spring] sync @Bean definitions for config bean " + configBeanName
                    + " (" + configClass.getName() + ")");
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            if (!(factory instanceof BeanDefinitionRegistry registry)) {
                return;
            }

            Map<String, String> existingByName = new LinkedHashMap<>();
            Set<String> existingMethodNames = new HashSet<>();
            for (String name : factory.getBeanDefinitionNames()) {
                BeanDefinition definition;
                try {
                    definition = factory.getBeanDefinition(name);
                } catch (Throwable t) {
                    continue;
                }
                if (configBeanName.equals(definition.getFactoryBeanName()) && definition.getFactoryMethodName() != null) {
                    existingByName.put(name, definition.getFactoryMethodName());
                    existingMethodNames.add(definition.getFactoryMethodName());
                }
            }

            Map<String, Method> newMethods = new LinkedHashMap<>();
            for (Method method : configClass.getDeclaredMethods()) {
                if (hasBeanAnnotation(method)) {
                    newMethods.put(method.getName(), method);
                }
            }
            HotReloadLog.debug("[spring] @Bean methods now: " + newMethods.keySet()
                    + ", existing definitions: " + existingByName.keySet());

            Map<String, String> removed = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : existingByName.entrySet()) {
                if (!newMethods.containsKey(entry.getValue())) {
                    removed.put(entry.getKey(), entry.getValue());
                }
            }
            Set<String> lifecycleStopped = SpringLifecycleReload.stop(context, removed.keySet());
            for (Map.Entry<String, String> entry : removed.entrySet()) {
                String beanName = entry.getKey();
                try {
                    destroySingleton(factory, beanName);
                    registry.removeBeanDefinition(beanName);
                    HotReloadLog.info("[spring] removed @Bean definition: " + beanName
                            + " (method " + entry.getValue() + ")");
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] cannot remove @Bean definition " + beanName + ": " + t);
                }
            }

            Set<String> created = new LinkedHashSet<>();
            for (Map.Entry<String, Method> entry : newMethods.entrySet()) {
                String methodName = entry.getKey();
                if (existingMethodNames.contains(methodName)) {
                    continue;
                }
                Method method = entry.getValue();
                String beanName = resolveBeanName(method);
                if (registry.containsBeanDefinition(beanName)) {
                    continue;
                }
                try {
                    GenericBeanDefinition definition = new GenericBeanDefinition();
                    definition.setFactoryBeanName(configBeanName);
                    definition.setFactoryMethodName(methodName);
                    registry.registerBeanDefinition(beanName, definition);
                    try {
                        Object bean = factory.getBean(beanName);
                        SpringAopProxyWrapper.wrap(factory, beanName, bean);
                        created.add(beanName);
                    } catch (Throwable t) {
                        HotReloadLog.warn("[spring] new @Bean registered but failed to instantiate " + beanName + ": " + t);
                    }
                    HotReloadLog.info("[spring] added @Bean definition: " + beanName
                            + " (method " + methodName + ")");
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] cannot register @Bean " + beanName + ": " + t);
                }
            }
            SpringLifecycleReload.start(context, lifecycleStopped);
            SpringLifecycleReload.startAutoStartup(context, created);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] sync @Bean definitions failed for " + configClass.getName() + ": " + t, t);
        }
    }

    private static boolean hasBeanAnnotation(Method method) {
        return SpringAnnotations.hasAnnotation(method.getAnnotations(), BEAN_ANNOTATION, 0);
    }

    private static String resolveBeanName(Method method) {
        try {
            for (Annotation annotation : method.getAnnotations()) {
                if (!annotation.annotationType().getName().equals(BEAN_ANNOTATION)) {
                    continue;
                }
                for (String attribute : new String[]{"name", "value"}) {
                    try {
                        Method attributeMethod = annotation.annotationType().getMethod(attribute);
                        Object value = attributeMethod.invoke(annotation);
                        if (value instanceof String[] names && names.length > 0 && !names[0].isBlank()) {
                            return names[0].trim();
                        }
                    } catch (NoSuchMethodException ignored) {
                        // try next attribute
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return method.getName();
    }

    private static void destroySingleton(ConfigurableListableBeanFactory factory, String beanName) throws Exception {
        if (factory instanceof DefaultSingletonBeanRegistry registry) {
            if (registry.containsSingleton(beanName)) {
                registry.destroySingleton(beanName);
            }
            return;
        }
        var method = factory.getClass().getMethod("destroySingleton", String.class);
        method.invoke(factory, beanName);
    }
}
