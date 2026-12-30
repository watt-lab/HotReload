package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Spring Cloud Gateway 路由热刷新。
 *
 * <p>配置文件中的 gateway 属性变化时（4.x 旧前缀 {@code spring.cloud.gateway.*}，
 * 5.x 新前缀 {@code spring.cloud.gateway.server.webflux.*}）：</p>
 * <ul>
 *     <li>原地重绑 {@code GatewayProperties}，不销毁 Bean —— WebFlux 的
 *     {@code DispatcherHandler} 在服务器启动时已绑定到 Netty handler，销毁并重建路由链
 *     反而会让运行中的请求继续走旧链；</li>
 *     <li>发布 {@code RefreshRoutesEvent}，让 {@code CachingRouteLocator} 清空缓存并
 *     从 {@code PropertiesRouteDefinitionLocator}（持有同一个 {@code GatewayProperties}
 *     实例）重新拉取路由。</li>
 * </ul>
 *
 * <p>非 Gateway 应用、缺少 Spring Cloud Gateway / Spring Boot 绑定器相关类、或单步失败时
 * 安静跳过/记录日志，不影响普通配置刷新主流程。</p>
 */
final class SpringCloudGatewayRefresher {

    static final String PREFIX = "spring.cloud.gateway";
    static final String NEW_PREFIX = "spring.cloud.gateway.server.webflux";
    static final String GATEWAY_PROPERTIES =
            "org.springframework.cloud.gateway.config.GatewayProperties";
    static final String REFRESH_ROUTES_EVENT =
            "org.springframework.cloud.gateway.event.RefreshRoutesEvent";
    private static final String BINDING_POST_PROCESSOR =
            "org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor";

    private SpringCloudGatewayRefresher() {
    }

    /**
     * 变更/删除的配置键里是否包含 Gateway 属性（5.x 新前缀同样落在旧前缀之下）。
     */
    static boolean affectsRoutes(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return false;
        }
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            if (key.equals(PREFIX) || key.startsWith(PREFIX + ".") || key.startsWith(PREFIX + "[")) {
                return true;
            }
        }
        return false;
    }

    static boolean isGatewayProperties(Class<?> type) {
        return type != null && GATEWAY_PROPERTIES.equals(type.getName());
    }

    /**
     * Spring Cloud Gateway 5 把属性前缀迁移到 {@link #NEW_PREFIX}，而配置文件里可能仍是旧前缀。
     * 这里为旧前缀键补一份新前缀镜像，使 {@code GatewayProperties} 的
     * {@code @ConfigurationProperties} 绑定能读到新值；4.x 应用中多出的新前缀键不会被任何
     * Bean 绑定，无副作用。
     */
    static Map<String, String> withLegacyPrefixMirrored(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return values;
        }
        Map<String, String> mirrored = null;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith(PREFIX)) {
                continue;
            }
            if (key.equals(NEW_PREFIX) || key.startsWith(NEW_PREFIX + ".") || key.startsWith(NEW_PREFIX + "[")) {
                continue;
            }
            String suffix;
            if (key.equals(PREFIX)) {
                suffix = "";
            } else if (key.startsWith(PREFIX + ".") || key.startsWith(PREFIX + "[")) {
                suffix = key.substring(PREFIX.length());
            } else {
                continue;
            }
            if (mirrored == null) {
                mirrored = new LinkedHashMap<>(values);
            }
            mirrored.putIfAbsent(NEW_PREFIX + suffix, entry.getValue());
        }
        return mirrored == null ? values : mirrored;
    }

    /**
     * 配置刷新入口：Gateway 属性变化时原地重绑 {@code GatewayProperties} 并发布
     * {@code RefreshRoutesEvent}。
     */
    static void refreshRoutes(ConfigurableApplicationContext context, Collection<String> trackedKeys) {
        if (context == null || !affectsRoutes(trackedKeys)) {
            return;
        }
        try {
            int rebound = rebindGatewayProperties(context);
            boolean published = publishRefreshEvent(context);
            if (published) {
                HotReloadLog.info("[spring] gateway routes refreshed in " + safeName(context)
                        + " (" + rebound + " GatewayProperties bean(s) rebound)");
            }
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] gateway route refresh failed in " + safeName(context) + ": " + cause, cause);
        }
    }

    /**
     * 用 Spring Boot 的 {@code ConfigurationPropertiesBindingPostProcessor} 原地重绑所有
     * {@code GatewayProperties} Bean（与 Spring Cloud 自身刷新配置属性的方式一致）。
     *
     * @return 成功重绑的 Bean 数量
     */
    private static int rebindGatewayProperties(ConfigurableApplicationContext context) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Object postProcessor = findBindingPostProcessor(context);
        int rebound = 0;
        for (String beanName : factory.getBeanDefinitionNames()) {
            Class<?> type = resolveBeanType(factory, beanName);
            if (!isGatewayProperties(type)) {
                continue;
            }
            if (postProcessor == null) {
                HotReloadLog.warn("[spring] gateway properties '" + beanName + "' not rebound: "
                        + BINDING_POST_PROCESSOR + " bean not found");
                continue;
            }
            try {
                Object bean = factory.getBean(beanName);
                Method method = postProcessor.getClass()
                        .getMethod("postProcessBeforeInitialization", Object.class, String.class);
                method.setAccessible(true);
                method.invoke(postProcessor, bean, beanName);
                rebound++;
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[spring] cannot rebind gateway properties '" + beanName + "': " + cause, cause);
            }
        }
        return rebound;
    }

    private static Object findBindingPostProcessor(ConfigurableApplicationContext context) {
        try {
            Class<?> processorType = loadClass(context, BINDING_POST_PROCESSOR);
            if (processorType == null) {
                return null;
            }
            Map<String, ?> beans = context.getBeanFactory().getBeansOfType(processorType);
            return beans.isEmpty() ? null : beans.values().iterator().next();
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot locate " + BINDING_POST_PROCESSOR + ": " + t);
            return null;
        }
    }

    private static boolean publishRefreshEvent(ConfigurableApplicationContext context) {
        Class<?> eventClass = loadClass(context, REFRESH_ROUTES_EVENT);
        if (eventClass == null) {
            HotReloadLog.debug("[spring] Spring Cloud Gateway not on classpath, route refresh skipped");
            return false;
        }
        try {
            Constructor<?> constructor = eventClass.getConstructor(Object.class);
            Object event = constructor.newInstance(context);
            context.publishEvent(event);
            return true;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] cannot publish RefreshRoutesEvent: " + cause, cause);
            return false;
        }
    }

    private static Class<?> loadClass(ConfigurableApplicationContext context, String className) {
        ClassLoader contextLoader = null;
        try {
            contextLoader = context.getClassLoader();
        } catch (Throwable ignored) {
            // fall through
        }
        if (contextLoader != null) {
            try {
                return Class.forName(className, false, contextLoader);
            } catch (Throwable ignored) {
                // 尝试插件类加载器
            }
        }
        try {
            return Class.forName(className, false, SpringCloudGatewayRefresher.class.getClassLoader());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> resolveBeanType(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            String className = definition.getBeanClassName();
            if (className != null) {
                try {
                    return Class.forName(className, false,
                            SpringCloudGatewayRefresher.class.getClassLoader());
                } catch (Throwable ignored) {
                    // 交给 getType 兜底
                }
            }
            return factory.getType(beanName, false);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            String id = context.getId();
            return id != null && !id.isBlank() ? id : context.getClass().getSimpleName();
        } catch (Throwable t) {
            return context.getClass().getSimpleName();
        }
    }
}
