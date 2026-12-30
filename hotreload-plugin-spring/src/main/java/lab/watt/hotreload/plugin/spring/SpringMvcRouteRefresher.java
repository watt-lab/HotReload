package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReadWriteLock;

/** Rebuilds MVC mappings using Spring's registration API, with rollback on failure. */
final class SpringMvcRouteRefresher {
    private static final String REQUEST_MAPPING_HANDLER_MAPPING =
            "org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping";
    private static final String ABSTRACT_HANDLER_METHOD_MAPPING =
            "org.springframework.web.servlet.handler.AbstractHandlerMethodMapping";

    private SpringMvcRouteRefresher() { }

    /** Identify pre-existing programmatic mappings when an already-running web context is discovered. */
    static boolean captureExistingRoutes(ConfigurableApplicationContext context) {
        try {
            Class<?> mappingType = Class.forName(REQUEST_MAPPING_HANDLER_MAPPING, false, context.getClassLoader());
            Method annotationMapping = mappingType.getDeclaredMethod("getMappingForMethod", Method.class, Class.class);
            annotationMapping.setAccessible(true);
            for (String name : context.getBeanFactory().getBeanNamesForType(mappingType, true, false)) {
                Object mapping = context.getBeanFactory().getBean(name);
                Map<?, ?> handlers = (Map<?, ?>) mappingType.getMethod("getHandlerMethods").invoke(mapping);
                for (Map.Entry<?, ?> entry : handlers.entrySet()) {
                    Object handler = entry.getValue();
                    try {
                        Method method = (Method) handler.getClass().getMethod("getMethod").invoke(handler);
                        Class<?> beanType = (Class<?>) handler.getClass().getMethod("getBeanType").invoke(handler);
                        Object generated = annotationMapping.invoke(mapping, method, beanType);
                        if (!entry.getKey().equals(generated)) {
                            SpringMvcManualMappings.registered(mapping, entry.getKey());
                        }
                    } catch (Exception e) {
                        // Prefer retaining an unclassifiable mapping to silently deleting it.
                        SpringMvcManualMappings.registered(mapping, entry.getKey());
                        HotReloadLog.warn("[spring] cannot classify existing mvc mapping: " + e);
                    }
                }
            }
            return true;
        } catch (ClassNotFoundException ignored) {
            // Spring MVC is optional.
            return false;
        } catch (Exception e) {
            HotReloadLog.warn("[spring] cannot capture existing mvc routes: " + e, e);
            return false;
        }
    }

    static void refreshRoutes(ConfigurableApplicationContext context) {
        try {
            Class<?> mappingClass = Class.forName(REQUEST_MAPPING_HANDLER_MAPPING, false, context.getClassLoader());
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            for (String name : factory.getBeanNamesForType(mappingClass, true, false)) {
                try {
                    refreshMapping(factory.getBean(name));
                } catch (Exception e) {
                    Throwable cause = e instanceof InvocationTargetException && e.getCause() != null
                            ? e.getCause() : e;
                    HotReloadLog.warn("[spring] mvc route refresh failed for " + name + ": " + cause, e);
                }
            }
        } catch (ClassNotFoundException ignored) {
            // Spring MVC is optional.
        } catch (Exception e) {
            HotReloadLog.warn("[spring] mvc route refresh failed: " + e, e);
        }
    }

    private static void refreshMapping(Object mapping) throws Exception {
        Class<?> base = Class.forName(ABSTRACT_HANDLER_METHOD_MAPPING, false, mapping.getClass().getClassLoader());
        Field registryField = base.getDeclaredField("mappingRegistry");
        registryField.setAccessible(true);
        Object registry = registryField.get(mapping);
        Field lockField = registry.getClass().getDeclaredField("readWriteLock");
        lockField.setAccessible(true);
        ReadWriteLock lock = (ReadWriteLock) lockField.get(registry);
        Method getMappings = base.getMethod("getHandlerMethods");
        Method unregister = base.getMethod("unregisterMapping", Object.class);
        Method register = base.getMethod("registerMapping", Object.class, Object.class, Method.class);
        Method scan = base.getDeclaredMethod("initHandlerMethods");
        scan.setAccessible(true);

        // Keep readers from observing an empty or partially rebuilt registry.
        lock.writeLock().lock();
        SpringMvcManualMappings.beginRebuild();
        try {
            Map<?, ?> oldMappings = new LinkedHashMap<>((Map<?, ?>) getMappings.invoke(mapping));
            Set<Object> manualMappings = SpringMvcManualMappings.snapshot(mapping);
            try {
                for (Object key : oldMappings.keySet()) {
                    if (!manualMappings.contains(key)) unregister.invoke(mapping, key);
                }
                scan.invoke(mapping);
            } catch (Exception failure) {
                try {
                    Map<?, ?> partial = new LinkedHashMap<>((Map<?, ?>) getMappings.invoke(mapping));
                    for (Object key : partial.keySet()) unregister.invoke(mapping, key);
                    for (Map.Entry<?, ?> entry : oldMappings.entrySet()) {
                        Object handler = entry.getValue();
                        Object bean = handler.getClass().getMethod("getBean").invoke(handler);
                        Method method = (Method) handler.getClass().getMethod("getMethod").invoke(handler);
                        register.invoke(mapping, entry.getKey(), bean, method);
                    }
                } catch (Exception rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        } finally {
            SpringMvcManualMappings.endRebuild();
            lock.writeLock().unlock();
        }
        HotReloadLog.info("[spring] mvc routes refreshed: " + mapping.getClass().getSimpleName());
    }
}
