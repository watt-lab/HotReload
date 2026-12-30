package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationBeanNameGenerator;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 新增 @Component 类时，把它注册到已记录的 Spring 容器里并立即初始化。
 */
final class SpringNewBeanRegistrar {

    private static final String COMPONENT_ANNOTATION = "org.springframework.stereotype.Component";
    private static final AnnotationBeanNameGenerator NAME_GENERATOR = new AnnotationBeanNameGenerator();

    private SpringNewBeanRegistrar() {
    }

    static void register(Collection<String> classNames) {
        if (classNames == null || classNames.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            BeanDefinitionRegistry registry = registryOf(context);
            if (registry == null) {
                continue;
            }
            ClassLoader classLoader = context.getClassLoader();
            Set<String> registered = new LinkedHashSet<>();
            for (String className : classNames) {
                try {
                    if (!SpringContextRegistry.isInScannedPackage(className)) {
                        continue;
                    }
                    Class<?> type;
                    try {
                        type = Class.forName(className, false, classLoader);
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] new class not loadable: " + className + " (" + t + ")");
                        continue;
                    }
                    if (!SpringAnnotations.hasAnnotation(type, COMPONENT_ANNOTATION)) {
                        continue;
                    }
                    AnnotatedGenericBeanDefinition definition = new AnnotatedGenericBeanDefinition(type);
                    String beanName = NAME_GENERATOR.generateBeanName(definition, registry);
                    if (registry.containsBeanDefinition(beanName)) {
                        HotReloadLog.debug("[spring] bean definition already exists, skip: " + beanName);
                        continue;
                    }
                    registry.registerBeanDefinition(beanName, definition);
                    Object bean = context.getBeanFactory().getBean(beanName);
                    SpringAopProxyWrapper.wrap(context.getBeanFactory(), beanName, bean);
                    registered.add(beanName);
                    HotReloadLog.info("[spring] new bean registered: " + beanName + " -> " + className);
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] failed to register new bean " + className + ": " + t, t);
                }
            }
            if (!registered.isEmpty()) {
                SpringLifecycleReload.startAutoStartup(context, registered);
                SpringEventListenerRefresher.refreshListeners(context, registered);
                SpringMvcRouteRefresher.refreshRoutes(context);
            }
        }
    }

    private static BeanDefinitionRegistry registryOf(ConfigurableApplicationContext context) {
        try {
            if (context.getBeanFactory() instanceof BeanDefinitionRegistry registry) {
                return registry;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }
}