package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotationUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * RocketMQ 监听器热重注册（包内私有）。
 *
 * <p>rocketmq-spring-boot（2.3.x）在启动期由
 * {@code RocketMQMessageListenerBeanPostProcessor} 调
 * {@code RocketMQMessageListenerContainerRegistrar#registerContainer(String, Object, RocketMQMessageListener)}
 * 为每个带 {@code @RocketMQMessageListener} 的 Bean 注册一个
 * {@code DefaultRocketMQListenerContainer} Bean，并在生命周期启动时统一 {@code start()}。
 * 类重定义后这里对每个受影响的 Bean：</p>
 * <ol>
 *     <li>从 registrar 的 {@code containers} 列表中按监听器实例身份（{@code ==}）找到归属当前 Bean 的旧容器；</li>
 *     <li>停掉旧容器（{@code stop()}），从 registrar 移除，并销毁/移除其容器 Bean；</li>
 *     <li>按最新类上的 {@code @RocketMQMessageListener} 注解重新调用真实注册入口 {@code registerContainer}；</li>
 *     <li>若旧容器原本在运行，则启动新注册的容器（失败仅告警）。</li>
 * </ol>
 *
 * <p>RocketMQ 相关类型在编译期不存在，全部通过类名 + 反射访问；类缺失时安全跳过，
 * 逐上下文、逐 Bean 隔离异常，不影响其它 Bean 与插件主流程。</p>
 */
final class SpringRocketMqRefresher {

    private static final String LISTENER_ANNOTATION =
            "org.apache.rocketmq.spring.annotation.RocketMQMessageListener";
    private static final String LISTENER_CONTAINER =
            "org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer";
    private static final String CONTAINER_REGISTRAR =
            "org.apache.rocketmq.spring.support.RocketMQMessageListenerContainerRegistrar";
    private static final String REGISTRAR_CONTAINERS_FIELD = "containers";
    private static final String LISTENER_FIELD = "rocketMQListener";
    private static final String REPLY_LISTENER_FIELD = "rocketMQReplyListener";
    private static final String CONTAINER_NAME_FIELD = "name";
    private static final String CONTAINER_RUNNING_FIELD = "running";

    private SpringRocketMqRefresher() {
    }

    /**
     * 对被重定义的类，停掉对应 Bean 的旧 RocketMQ 监听容器并按新注解重新注册。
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
        for (ConfigurableApplicationContext context : SpringContextRegistry.getActiveContexts()) {
            if (context == null) {
                continue;
            }
            try {
                refreshContext(context, targets);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] rocketmq refresh failed for context '"
                        + SpringFieldSupport.safeName(context) + "': " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, List<Class<?>> targets) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        ClassLoader loader = classLoader(factory);
        Class<? extends Annotation> listenerType = asAnnotationType(loadClass(LISTENER_ANNOTATION, loader));
        if (listenerType == null) {
            HotReloadLog.debug("[spring] RocketMQ @RocketMQMessageListener not present; skip rocketmq refresh");
            return;
        }
        Set<String> beanNames = SpringFieldSupport.matchBeanNames(factory, targets);
        if (beanNames.isEmpty()) {
            return;
        }
        String[] registrarNames = SpringFieldSupport.findBeansOfType(factory, CONTAINER_REGISTRAR);
        if (registrarNames == null || registrarNames.length == 0) {
            HotReloadLog.debug("[spring] RocketMQ container registrar not found; skip rocketmq refresh");
            return;
        }
        for (String registrarBeanName : registrarNames) {
            Object registrar = beanOrNull(factory, registrarBeanName);
            if (registrar == null) {
                continue;
            }
            Method registerMethod = findRegisterContainerMethod(registrar.getClass(), listenerType);
            if (registerMethod == null) {
                HotReloadLog.warn("[spring] rocketmq registrar " + registrar.getClass().getName()
                        + " has no registerContainer(String, Object, @RocketMQMessageListener)");
                continue;
            }
            for (String beanName : beanNames) {
                try {
                    refreshBean(context, factory, registrar, registerMethod, beanName, listenerType);
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] rocketmq listener refresh failed for bean '"
                            + beanName + "': " + t, t);
                }
            }
        }
    }

    private static void refreshBean(ConfigurableApplicationContext context,
                                    ConfigurableListableBeanFactory factory,
                                    Object registrar,
                                    Method registerMethod,
                                    String beanName,
                                    Class<? extends Annotation> listenerType) {
        Object bean = beanOrNull(factory, beanName);
        if (bean == null) {
            return;
        }
        Class<?> targetClass = targetClassOf(bean);
        Annotation annotation = findListenerAnnotation(targetClass, listenerType);
        if (annotation == null && bean.getClass() != targetClass) {
            annotation = findListenerAnnotation(bean.getClass(), listenerType);
        }
        List<Object> containers = registrarContainers(registrar);
        List<Object> oldContainers = new ArrayList<>();
        if (containers != null) {
            for (Object container : new ArrayList<>(containers)) {
                if (ownsBean(container, bean)) {
                    oldContainers.add(container);
                }
            }
        } else {
            // 兼容 registrar 没有 containers 字段的版本：按容器 Bean 类型兜底扫描
            for (String containerBeanName : SpringFieldSupport.findBeansOfType(factory, LISTENER_CONTAINER)) {
                Object container = beanOrNull(factory, containerBeanName);
                if (container != null && ownsBean(container, bean)
                        && !containsIdentity(oldContainers, container)) {
                    oldContainers.add(container);
                }
            }
        }
        boolean wasRunning = false;
        for (Object container : oldContainers) {
            try {
                wasRunning |= isRunning(container);
                stopContainer(container);
                if (containers != null) {
                    removeIdentity(containers, container);
                }
                removeContainerBean(factory, container);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] rocketmq old container cleanup failed for bean '"
                        + beanName + "': " + t, t);
            }
        }
        if (annotation == null) {
            if (oldContainers.isEmpty()) {
                HotReloadLog.debug("[spring] bean '" + beanName
                        + "' has no @RocketMQMessageListener; skip rocketmq refresh");
            } else {
                HotReloadLog.info("[spring] rocketmq listener container(s) removed for bean '" + beanName
                        + "' (" + targetClass.getName() + ") because annotation is gone");
            }
            return;
        }
        List<Object> before = containers == null ? new ArrayList<>() : new ArrayList<>(containers);
        try {
            registerMethod.invoke(registrar, beanName, bean, annotation);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] rocketmq listener re-register failed for bean '" + beanName
                    + "' (" + targetClass.getName() + "): " + rootCause(t), t);
            return;
        }
        List<Object> added = new ArrayList<>();
        if (containers != null) {
            for (Object container : new ArrayList<>(containers)) {
                if (!containsIdentity(before, container) && !containsIdentity(added, container)) {
                    added.add(container);
                }
            }
        }
        if (wasRunning) {
            for (Object container : added) {
                try {
                    Method start = publicOrDeclaredNoArg(container.getClass(), "start");
                    if (start != null) {
                        start.invoke(container);
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] rocketmq new container start failed for bean '"
                            + beanName + "': " + rootCause(t), t);
                }
            }
        }
        HotReloadLog.info("[spring] rocketmq listener re-registered for bean '" + beanName + "' ("
                + targetClass.getName() + "), replaced " + oldContainers.size() + " container(s)");
    }

    // ------------------------------------------------------------------
    // 容器归属判定与停旧容器
    // ------------------------------------------------------------------

    private static List<Object> registrarContainers(Object registrar) {
        Object value = SpringFieldSupport.readField(registrar, REGISTRAR_CONTAINERS_FIELD);
        return asObjectList(value);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asObjectList(Object value) {
        return value instanceof List<?> ? (List<Object>) value : null;
    }

    /**
     * 仅按监听器 Bean 实例身份判定容器归属，避免同类型其它 Bean 的容器被误伤。
     */
    private static boolean ownsBean(Object container, Object bean) {
        if (container == null || bean == null) {
            return false;
        }
        if (SpringFieldSupport.readField(container, LISTENER_FIELD) == bean) {
            return true;
        }
        if (SpringFieldSupport.readField(container, REPLY_LISTENER_FIELD) == bean) {
            return true;
        }
        if (invokeNoArg(container, "getRocketMQListener") == bean) {
            return true;
        }
        return invokeNoArg(container, "getRocketMQReplyListener") == bean;
    }

    private static boolean isRunning(Object container) {
        Object value = invokeNoArg(container, "isRunning");
        if (value instanceof Boolean running) {
            return running;
        }
        Object field = SpringFieldSupport.readField(container, CONTAINER_RUNNING_FIELD);
        return Boolean.TRUE.equals(field);
    }

    private static void stopContainer(Object container) {
        Method stop = publicOrDeclaredNoArg(container.getClass(), "stop");
        if (stop == null) {
            HotReloadLog.debug("[spring] rocketmq container has no stop(): "
                    + container.getClass().getName());
            return;
        }
        try {
            stop.invoke(container);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] rocketmq container stop failed: " + rootCause(t), t);
        }
    }

    private static void removeContainerBean(ConfigurableListableBeanFactory factory, Object container) {
        String containerBeanName = containerBeanName(container);
        if (containerBeanName == null) {
            HotReloadLog.debug("[spring] rocketmq container bean name unknown; skip container bean removal");
            return;
        }
        destroySingleton(factory, containerBeanName);
        if (factory instanceof BeanDefinitionRegistry registry) {
            try {
                if (registry.containsBeanDefinition(containerBeanName)) {
                    registry.removeBeanDefinition(containerBeanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] rocketmq container bean definition removal skipped for "
                        + containerBeanName + ": " + t);
            }
        }
    }

    private static String containerBeanName(Object container) {
        Object value = SpringFieldSupport.readField(container, CONTAINER_NAME_FIELD);
        if (value instanceof String name && !name.isBlank()) {
            return name;
        }
        Object viaGetter = invokeNoArg(container, "getName");
        if (viaGetter instanceof String name && !name.isBlank()) {
            return name;
        }
        return null;
    }

    /**
     * Spring 7 把 destroySingleton 从接口移到了 DefaultSingletonBeanRegistry 实现上，这里做兼容调用。
     */
    private static boolean destroySingleton(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            if (factory instanceof DefaultSingletonBeanRegistry registry) {
                registry.destroySingleton(beanName);
                return true;
            }
            Method method = factory.getClass().getMethod("destroySingleton", String.class);
            method.setAccessible(true);
            method.invoke(factory, beanName);
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] rocketmq destroySingleton failed for bean '" + beanName
                    + "': " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 注解与方法定位
    // ------------------------------------------------------------------

    private static Annotation findListenerAnnotation(Class<?> type, Class<? extends Annotation> listenerType) {
        if (type == null || listenerType == null) {
            return null;
        }
        try {
            return AnnotationUtils.findAnnotation(type, listenerType);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @" + listenerType.getSimpleName() + " on "
                    + type.getName() + ": " + t);
            return null;
        }
    }

    private static Method findRegisterContainerMethod(Class<?> registrarClass,
                                                      Class<? extends Annotation> listenerType) {
        Method method = SpringFieldSupport.findMethod(registrarClass, "registerContainer",
                String.class, Object.class, listenerType);
        if (method != null) {
            return method;
        }
        for (Class<?> c = registrarClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method candidate : c.getDeclaredMethods()) {
                if (candidate.isBridge() || candidate.isSynthetic()
                        || !"registerContainer".equals(candidate.getName())) {
                    continue;
                }
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 3 && params[0] == String.class && params[1] == Object.class
                        && params[2].isAnnotation()) {
                    try {
                        candidate.setAccessible(true);
                        return candidate;
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] cannot access registerContainer on "
                                + c.getName() + ": " + t);
                    }
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 通用辅助
    // ------------------------------------------------------------------

    private static Object beanOrNull(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            return factory.getBean(beanName);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot resolve bean " + beanName + ": " + t);
            return null;
        }
    }

    private static Class<?> targetClassOf(Object bean) {
        Class<?> targetClass = SpringFieldSupport.targetClass(bean);
        return targetClass != null ? targetClass : bean.getClass();
    }

    private static boolean containsIdentity(List<Object> list, Object candidate) {
        for (Object item : list) {
            if (item == candidate) {
                return true;
            }
        }
        return false;
    }

    private static void removeIdentity(List<Object> list, Object target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) {
                list.remove(i);
                return;
            }
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null || name == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (NoSuchMethodException ignored) {
            Method method = SpringFieldSupport.findMethod(target.getClass(), name);
            return SpringFieldSupport.invokeForValue(target, method);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot invoke " + name + " on "
                    + target.getClass().getName() + ": " + t);
            return null;
        }
    }

    private static Method publicOrDeclaredNoArg(Class<?> type, String name) {
        try {
            Method method = type.getMethod(name);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return SpringFieldSupport.findMethod(type, name);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot access " + type.getName() + "." + name + ": " + t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Annotation> asAnnotationType(Class<?> type) {
        if (type == null || !type.isAnnotation()) {
            return null;
        }
        return (Class<? extends Annotation>) type;
    }

    private static ClassLoader classLoader(ConfigurableListableBeanFactory factory) {
        try {
            ClassLoader loader = factory.getBeanClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // try next loader
        }
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        return contextLoader != null ? contextLoader : SpringRocketMqRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String className, ClassLoader loader) {
        try {
            return Class.forName(className, false, loader);
        } catch (Throwable notPresent) {
            try {
                return Class.forName(className, false, SpringRocketMqRefresher.class.getClassLoader());
            } catch (Throwable alsoNotPresent) {
                return null;
            }
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
