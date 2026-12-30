package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.MergedAnnotations.SearchStrategy;
import org.springframework.util.ReflectionUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 消息监听器热注册：@KafkaListener / @RabbitListener / @JmsListener 在运行期新增或修改后，
 * 停掉当前 Bean 的旧监听容器，再按各中间件真实的注册入口重新注册。
 *
 * <p>Kafka / Rabbit / JMS 的相关类型只在运行期存在（编译期仅测试作用域或完全缺失），
 * 因此全部通过类名 + declared field/method 反射访问，并逐技术、逐 Bean 隔离异常。</p>
 */
final class SpringMessagingRefresher {

    private static final String KAFKA_PROCESSOR =
            "org.springframework.kafka.annotation.KafkaListenerAnnotationBeanPostProcessor";
    private static final String KAFKA_REGISTRY =
            "org.springframework.kafka.config.KafkaListenerEndpointRegistry";
    private static final String KAFKA_LISTENER =
            "org.springframework.kafka.annotation.KafkaListener";
    private static final String KAFKA_LISTENERS =
            "org.springframework.kafka.annotation.KafkaListeners";
    private static final String KAFKA_HANDLER =
            "org.springframework.kafka.annotation.KafkaHandler";

    private static final String RABBIT_PROCESSOR =
            "org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor";
    private static final String RABBIT_REGISTRY =
            "org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry";
    private static final String RABBIT_LISTENER =
            "org.springframework.amqp.rabbit.annotation.RabbitListener";
    private static final String RABBIT_LISTENERS =
            "org.springframework.amqp.rabbit.annotation.RabbitListeners";
    private static final String RABBIT_HANDLER =
            "org.springframework.amqp.rabbit.annotation.RabbitHandler";

    private static final String JMS_PROCESSOR =
            "org.springframework.jms.annotation.JmsListenerAnnotationBeanPostProcessor";
    private static final String JMS_REGISTRY =
            "org.springframework.jms.config.JmsListenerEndpointRegistry";
    private static final String JMS_LISTENER =
            "org.springframework.jms.annotation.JmsListener";
    private static final String JMS_LISTENERS =
            "org.springframework.jms.annotation.JmsListeners";

    /** 从 listener adapter 向下解析目标 Bean 引用时允许继续下钻的包装字段名。 */
    private static final String[] LISTENER_WRAPPER_FIELDS = {
            "handlerAdapter", "handlerMethod", "handler", "invokerHandlerMethod",
            "delegatingHandler", "delegate", "messagingMessageConverter",
            "messageListener", "listener", "adapter", "endpoint", "target", "targetObject"
    };

    private SpringMessagingRefresher() {
    }

    /**
     * 对被重定义的类，停掉对应的旧监听容器并按新类上的监听注解重新注册。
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
            try {
                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                Set<String> beanNames = SpringFieldSupport.matchBeanNames(factory, targets);
                refreshKafka(factory, targets, beanNames);
                refreshRabbit(factory, targets, beanNames);
                refreshJms(factory, targets, beanNames);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] messaging refresh failed for context "
                        + SpringFieldSupport.safeName(context) + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // Kafka（spring-kafka：4 参 processKafkaListener / 5 参 processMultiMethodListeners）
    // ------------------------------------------------------------------

    private static void refreshKafka(ConfigurableListableBeanFactory factory,
                                     Collection<Class<?>> classes, Set<String> beanNames) {
        try {
            String[] processorBeans = SpringFieldSupport.findBeansOfType(factory, KAFKA_PROCESSOR);
            if (processorBeans.length == 0) {
                return;
            }
            ClassLoader loader = classLoader(factory);
            Class<?> listenerType = loadClass(KAFKA_LISTENER, loader);
            if (listenerType == null) {
                return;
            }
            Class<?> listenersType = loadClass(KAFKA_LISTENERS, loader);
            Class<?> handlerType = loadClass(KAFKA_HANDLER, loader);
            Set<String> cleanupNames = cleanupNames(factory, classes, beanNames);
            String[] registryBeans = SpringFieldSupport.findBeansOfType(factory, KAFKA_REGISTRY);

            for (String processorBeanName : processorBeans) {
                Object processor = beanOrNull(factory, processorBeanName);
                if (processor == null) {
                    continue;
                }
                try {
                    clearClassKeyedEntries(processor, "nonAnnotatedClasses", cleanupNames);
                    Object registry = resolveRegistry(factory, processor, registryBeans, "endpointRegistry");
                    for (String beanName : beanNames) {
                        try {
                            Object bean = beanOrNull(factory, beanName);
                            if (bean == null) {
                                continue;
                            }
                            Class<?> targetClass = targetClassOf(bean);
                            if (registry != null) {
                                stopContainersForBean(registry, bean, targetClass, "kafka");
                            } else {
                                HotReloadLog.debug("[spring] kafka registry not found; skip stopping containers for "
                                        + beanName);
                            }
                            reRegisterKafkaListeners(processor, beanName, bean, targetClass,
                                    listenerType, listenersType, handlerType);
                        } catch (Throwable t) {
                            HotReloadLog.warn("[spring] kafka listener refresh failed for bean "
                                    + beanName + ": " + t, t);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] kafka processor refresh failed: " + t, t);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] kafka messaging refresh skipped: " + t);
        }
    }

    private static void reRegisterKafkaListeners(Object processor, String beanName, Object bean,
                                                 Class<?> targetClass, Class<?> listenerType,
                                                 Class<?> listenersType, Class<?> handlerType) {
        Class<? extends Annotation> listenerAnn = asAnnotationType(listenerType);
        Class<? extends Annotation> listenersAnn = asAnnotationType(listenersType);
        Class<? extends Annotation> handlerAnn = asAnnotationType(handlerType);
        if (listenerAnn == null) {
            return;
        }
        Method processKafkaListener = SpringFieldSupport.findMethod(processor.getClass(),
                "processKafkaListener", listenerType, Method.class, Object.class, String.class);
        if (processKafkaListener == null) {
            HotReloadLog.warn("[spring] kafka processor has no processKafkaListener(annotation, Method, Object, String)");
        }

        // 方法级 @KafkaListener（含 @KafkaListeners 重复注解与组合注解）
        Map<Method, Set<Annotation>> annotatedMethods = MethodIntrospector.selectMethods(targetClass,
                (MethodIntrospector.MetadataLookup<Set<Annotation>>) method -> {
                    Set<Annotation> found = findListenerAnnotations(method, listenerAnn, listenersAnn);
                    return found.isEmpty() ? null : found;
                });
        boolean anyRegistered = false;
        for (Map.Entry<Method, Set<Annotation>> entry : annotatedMethods.entrySet()) {
            Method method = entry.getKey();
            Method invocable = SpringFieldSupport.selectInvocableMethod(method, bean.getClass());
            if (invocable == null) {
                invocable = method;
            }
            for (Annotation listener : entry.getValue()) {
                if (processKafkaListener == null) {
                    break;
                }
                try {
                    processKafkaListener.invoke(processor, listener, invocable, bean, beanName);
                    anyRegistered = true;
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] kafka listener re-register failed for "
                            + targetClass.getName() + "." + method.getName() + ": " + rootCause(t), t);
                }
            }
        }
        if (anyRegistered) {
            HotReloadLog.info("[spring] kafka listener re-registered for " + targetClass.getName());
        }

        // 类级 @KafkaListener/@KafkaListeners + @KafkaHandler 多方法监听
        Set<Annotation> classLevel = findListenerAnnotations(targetClass, listenerAnn, listenersAnn);
        if (!classLevel.isEmpty()) {
            if (handlerAnn == null) {
                HotReloadLog.warn("[spring] kafka @KafkaHandler not available for " + targetClass.getName());
                return;
            }
            Set<Method> handlerMethods = MethodIntrospector.selectMethods(targetClass,
                    (ReflectionUtils.MethodFilter) method ->
                            AnnotationUtils.findAnnotation(method, handlerAnn) != null);
            if (handlerMethods.isEmpty()) {
                HotReloadLog.warn("[spring] kafka class-level listener on " + targetClass.getName()
                        + " has no @KafkaHandler methods");
                return;
            }
            Method multiMethod = SpringFieldSupport.findMethod(processor.getClass(),
                    "processMultiMethodListeners",
                    Collection.class, List.class, Class.class, Object.class, String.class);
            if (multiMethod == null) {
                HotReloadLog.warn("[spring] kafka processor has no processMultiMethodListeners("
                        + "Collection, List, Class, Object, String)");
                return;
            }
            try {
                multiMethod.invoke(processor, classLevel, new ArrayList<>(handlerMethods),
                        targetClass, bean, beanName);
                HotReloadLog.info("[spring] kafka multi-method listener re-registered for "
                        + targetClass.getName());
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] kafka multi-method listener re-register failed for "
                        + targetClass.getName() + ": " + rootCause(t), t);
            }
        }
    }

    // ------------------------------------------------------------------
    // Rabbit（spring-rabbit：4 参 processAmqpListener / 4 参 processMultiMethodListeners）
    // ------------------------------------------------------------------

    private static void refreshRabbit(ConfigurableListableBeanFactory factory,
                                      Collection<Class<?>> classes, Set<String> beanNames) {
        try {
            String[] processorBeans = SpringFieldSupport.findBeansOfType(factory, RABBIT_PROCESSOR);
            if (processorBeans.length == 0) {
                return;
            }
            ClassLoader loader = classLoader(factory);
            Class<?> listenerType = loadClass(RABBIT_LISTENER, loader);
            if (listenerType == null) {
                return;
            }
            Class<?> handlerType = loadClass(RABBIT_HANDLER, loader);
            Set<String> cleanupNames = cleanupNames(factory, classes, beanNames);
            String[] registryBeans = SpringFieldSupport.findBeansOfType(factory, RABBIT_REGISTRY);

            for (String processorBeanName : processorBeans) {
                Object processor = beanOrNull(factory, processorBeanName);
                if (processor == null) {
                    continue;
                }
                try {
                    clearClassKeyedEntries(processor, "typeCache", cleanupNames);
                    Object registry = resolveRegistry(factory, processor, registryBeans, "endpointRegistry");
                    for (String beanName : beanNames) {
                        try {
                            Object bean = beanOrNull(factory, beanName);
                            if (bean == null) {
                                continue;
                            }
                            Class<?> targetClass = targetClassOf(bean);
                            if (registry != null) {
                                stopContainersForBean(registry, bean, targetClass, "rabbit");
                            } else {
                                HotReloadLog.debug("[spring] rabbit registry not found; skip stopping containers for "
                                        + beanName);
                            }
                            reRegisterRabbitListeners(processor, beanName, bean, targetClass,
                                    listenerType, handlerType);
                        } catch (Throwable t) {
                            HotReloadLog.warn("[spring] rabbit listener refresh failed for bean "
                                    + beanName + ": " + t, t);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] rabbit processor refresh failed: " + t, t);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] rabbit messaging refresh skipped: " + t);
        }
    }

    private static void reRegisterRabbitListeners(Object processor, String beanName, Object bean,
                                                  Class<?> targetClass, Class<?> listenerType,
                                                  Class<?> handlerType) {
        Class<? extends Annotation> listenerAnn = asAnnotationType(listenerType);
        if (listenerAnn == null) {
            return;
        }
        Method processAmqpListener = SpringFieldSupport.findMethod(processor.getClass(),
                "processAmqpListener", listenerType, Method.class, Object.class, String.class);
        if (processAmqpListener == null) {
            HotReloadLog.warn("[spring] rabbit processor has no processAmqpListener(annotation, Method, Object, String)");
        }

        // 方法级 @RabbitListener（含 @RabbitListeners 重复注解与组合注解）
        Map<Method, List<Annotation>> annotatedMethods = MethodIntrospector.selectMethods(targetClass,
                (MethodIntrospector.MetadataLookup<List<Annotation>>) method -> {
                    List<Annotation> found = findRabbitListenerAnnotations(method, listenerAnn);
                    return found.isEmpty() ? null : found;
                });
        boolean anyRegistered = false;
        for (Map.Entry<Method, List<Annotation>> entry : annotatedMethods.entrySet()) {
            Method method = entry.getKey();
            Method invocable = SpringFieldSupport.selectInvocableMethod(method, bean.getClass());
            if (invocable == null) {
                invocable = method;
            }
            for (Annotation listener : entry.getValue()) {
                if (processAmqpListener == null) {
                    break;
                }
                try {
                    processAmqpListener.invoke(processor, listener, invocable, bean, beanName);
                    anyRegistered = true;
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] rabbit listener re-register failed for "
                            + targetClass.getName() + "." + method.getName() + ": " + rootCause(t), t);
                }
            }
        }
        if (anyRegistered) {
            HotReloadLog.info("[spring] rabbit listener re-registered for " + targetClass.getName());
        }

        // 类级 @RabbitListener + @RabbitHandler 多方法监听
        List<Annotation> classLevel = findRabbitListenerAnnotations(targetClass, listenerAnn);
        if (!classLevel.isEmpty()) {
            Class<? extends Annotation> handlerAnn = asAnnotationType(handlerType);
            if (handlerAnn == null) {
                HotReloadLog.warn("[spring] rabbit @RabbitHandler not available for " + targetClass.getName());
                return;
            }
            Set<Method> handlerMethods = MethodIntrospector.selectMethods(targetClass,
                    (ReflectionUtils.MethodFilter) method ->
                            AnnotationUtils.findAnnotation(method, handlerAnn) != null);
            if (handlerMethods.isEmpty()) {
                HotReloadLog.warn("[spring] rabbit class-level listener on " + targetClass.getName()
                        + " has no @RabbitHandler methods");
                return;
            }
            Class<?> annotationArrayType = Array.newInstance(listenerType, 0).getClass();
            Method multiMethod = SpringFieldSupport.findMethod(processor.getClass(),
                    "processMultiMethodListeners",
                    annotationArrayType, Method[].class, Object.class, String.class);
            if (multiMethod == null) {
                HotReloadLog.warn("[spring] rabbit processor has no processMultiMethodListeners("
                        + "RabbitListener[], Method[], Object, String)");
                return;
            }
            Object annotationArray = Array.newInstance(listenerType, classLevel.size());
            for (int i = 0; i < classLevel.size(); i++) {
                Array.set(annotationArray, i, classLevel.get(i));
            }
            try {
                multiMethod.invoke(processor, annotationArray, handlerMethods.toArray(new Method[0]),
                        bean, beanName);
                HotReloadLog.info("[spring] rabbit multi-method listener re-registered for "
                        + targetClass.getName());
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] rabbit multi-method listener re-register failed for "
                        + targetClass.getName() + ": " + rootCause(t), t);
            }
        }
    }

    // ------------------------------------------------------------------
    // JMS（spring-jms 可能不在 classpath：类存在性守卫 + 同模式反射路径）
    // ------------------------------------------------------------------

    private static void refreshJms(ConfigurableListableBeanFactory factory,
                                   Collection<Class<?>> classes, Set<String> beanNames) {
        try {
            ClassLoader loader = classLoader(factory);
            Class<?> processorType = loadClass(JMS_PROCESSOR, loader);
            if (processorType == null) {
                // 无 spring-jms 依赖：静默跳过
                HotReloadLog.debug("[spring] jms listener processor not present; skip jms refresh");
                return;
            }
            String[] processorBeans = SpringFieldSupport.findBeansOfType(factory, JMS_PROCESSOR);
            if (processorBeans.length == 0) {
                return;
            }
            Class<?> listenerType = loadClass(JMS_LISTENER, loader);
            if (listenerType == null) {
                return;
            }
            Class<?> listenersType = loadClass(JMS_LISTENERS, loader);
            Class<? extends Annotation> listenerAnn = asAnnotationType(listenerType);
            if (listenerAnn == null) {
                return;
            }
            Set<String> cleanupNames = cleanupNames(factory, classes, beanNames);
            String[] registryBeans = SpringFieldSupport.findBeansOfType(factory, JMS_REGISTRY);

            for (String processorBeanName : processorBeans) {
                Object processor = beanOrNull(factory, processorBeanName);
                if (processor == null) {
                    continue;
                }
                try {
                    // 不同版本可能使用 typeCache 或 nonAnnotatedClasses 按类缓存
                    clearClassKeyedEntries(processor, "typeCache", cleanupNames);
                    clearClassKeyedEntries(processor, "nonAnnotatedClasses", cleanupNames);
                    Object registry = resolveRegistry(factory, processor, registryBeans, "endpointRegistry");
                    if (registry == null) {
                        registry = resolveRegistry(factory, processor, registryBeans, "registry");
                    }
                    Method processListener = findJmsProcessListenerMethod(processor.getClass(), listenerType);
                    if (processListener == null) {
                        HotReloadLog.warn("[spring] jms processor has no process*Listener("
                                + "JmsListener, Method, Object, String)");
                    }
                    for (String beanName : beanNames) {
                        try {
                            Object bean = beanOrNull(factory, beanName);
                            if (bean == null) {
                                continue;
                            }
                            Class<?> targetClass = targetClassOf(bean);
                            if (registry != null) {
                                stopContainersForBean(registry, bean, targetClass, "jms");
                            } else {
                                HotReloadLog.debug("[spring] jms registry not found; skip stopping containers for "
                                        + beanName);
                            }
                            if (processListener == null) {
                                continue;
                            }
                            Map<Method, List<Annotation>> annotatedMethods = MethodIntrospector.selectMethods(
                                    targetClass,
                                    (MethodIntrospector.MetadataLookup<List<Annotation>>) method -> {
                                        List<Annotation> found = findJmsListenerAnnotations(
                                                method, listenerAnn, asAnnotationType(listenersType));
                                        return found.isEmpty() ? null : found;
                                    });
                            boolean anyRegistered = false;
                            for (Map.Entry<Method, List<Annotation>> entry : annotatedMethods.entrySet()) {
                                Method method = entry.getKey();
                                Method invocable = SpringFieldSupport.selectInvocableMethod(method, bean.getClass());
                                if (invocable == null) {
                                    invocable = method;
                                }
                                for (Annotation listener : entry.getValue()) {
                                    try {
                                        processListener.invoke(processor, listener, invocable, bean, beanName);
                                        anyRegistered = true;
                                    } catch (Throwable t) {
                                        HotReloadLog.warn("[spring] jms listener re-register failed for "
                                                + targetClass.getName() + "." + method.getName() + ": "
                                                + rootCause(t), t);
                                    }
                                }
                            }
                            if (anyRegistered) {
                                HotReloadLog.info("[spring] jms listener re-registered for "
                                        + targetClass.getName());
                            }
                        } catch (Throwable t) {
                            HotReloadLog.warn("[spring] jms listener refresh failed for bean "
                                    + beanName + ": " + t, t);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] jms processor refresh failed: " + t, t);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] jms messaging refresh skipped: " + t);
        }
    }

    /**
     * 按签名定位 JMS 后处理器的按 Bean 注册入口：
     * {@code process*Listener(JmsListener, Method, Object bean, String beanName)}，优先 {@code processListener}。
     */
    private static Method findJmsProcessListenerMethod(Class<?> processorClass, Class<?> listenerType) {
        Method fallback = null;
        for (Class<?> c = processorClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 4 || !params[0].isAnnotation()
                        || !params[0].isAssignableFrom(listenerType)
                        || params[1] != Method.class || params[2] != Object.class
                        || params[3] != String.class) {
                    continue;
                }
                String name = method.getName();
                if (!name.startsWith("process") || !name.contains("Listener")) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                } catch (Throwable t) {
                    continue;
                }
                if ("processListener".equals(name)) {
                    return method;
                }
                if (fallback == null) {
                    fallback = method;
                }
            }
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // 监听容器归属判定与停旧容器
    // ------------------------------------------------------------------

    /**
     * 读取注册表私有 {@code listenerContainers}（Map&lt;id, container&gt;），仅停止并移除归属当前 Bean 的容器。
     * 先按 Bean 实例身份（{@code ==}）匹配；全部未命中时才回退到目标类比对，避免同类型其它 Bean 被误伤。
     */
    private static void stopContainersForBean(Object registry, Object bean, Class<?> targetClass, String kind) {
        Object containersValue = SpringFieldSupport.readField(registry, "listenerContainers");
        if (!(containersValue instanceof Map<?, ?> map)) {
            HotReloadLog.debug("[spring] " + kind + " registry has no listenerContainers map");
            return;
        }
        List<Map.Entry<Object, Object>> snapshot = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            snapshot.add(new AbstractMap.SimpleImmutableEntry<>(entry.getKey(), entry.getValue()));
        }
        List<String> matchedIds = new ArrayList<>();
        List<Object> matchedContainers = new ArrayList<>();
        collectMatchingContainers(snapshot, bean, targetClass, true, matchedIds, matchedContainers);
        if (matchedIds.isEmpty()) {
            collectMatchingContainers(snapshot, bean, targetClass, false, matchedIds, matchedContainers);
        }
        for (int i = 0; i < matchedIds.size(); i++) {
            stopAndUnregister(registry, matchedIds.get(i), matchedContainers.get(i), kind);
        }
    }

    private static void collectMatchingContainers(List<Map.Entry<Object, Object>> snapshot,
                                                  Object bean, Class<?> targetClass, boolean identityOnly,
                                                  List<String> ids, List<Object> containers) {
        for (Map.Entry<Object, Object> entry : snapshot) {
            Object container = entry.getValue();
            if (container == null) {
                continue;
            }
            if (containerBelongsToBean(container, bean, targetClass, identityOnly)) {
                ids.add(String.valueOf(entry.getKey()));
                containers.add(container);
            }
        }
    }

    private static boolean containerBelongsToBean(Object container, Object bean, Class<?> targetClass,
                                                  boolean identityOnly) {
        Object listener = listenerOfContainer(container);
        Set<Object> candidates = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        if (listener != null) {
            collectListenerBeans(listener, candidates, new IdentityHashMap<Object, Boolean>(), 0);
        }
        collectListenerBeans(container, candidates, new IdentityHashMap<Object, Boolean>(), 0);
        for (Object candidate : candidates) {
            if (candidate == bean) {
                return true;
            }
        }
        if (!identityOnly && targetClass != null) {
            for (Object candidate : candidates) {
                if (candidate != null && SpringFieldSupport.targetClass(candidate) == targetClass) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 从容器读取 message listener：Kafka 走 {@code getContainerProperties().getMessageListener()}，
     * Rabbit/JMS 走 {@code getMessageListener()} 或 private {@code messageListener} 字段。
     */
    private static Object listenerOfContainer(Object container) {
        try {
            Object properties = invokeNoArg(container, "getContainerProperties");
            if (properties == null) {
                properties = SpringFieldSupport.readField(container, "containerProperties");
            }
            if (properties != null) {
                Object listener = invokeNoArg(properties, "getMessageListener");
                if (listener == null) {
                    listener = SpringFieldSupport.readField(properties, "messageListener");
                }
                if (listener != null) {
                    return listener;
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read container properties: " + t);
        }
        Object listener = invokeNoArg(container, "getMessageListener");
        if (listener != null) {
            return listener;
        }
        return SpringFieldSupport.readField(container, "messageListener");
    }

    /**
     * 从 listener adapter 沿已知包装字段 / getBean() / getDelegate() 解析目标 Bean 引用。
     * Kafka adapter 直接有 private {@code bean} 字段；Rabbit adapter 经
     * {@code handlerAdapter -> getBean()} 或 {@code messagingMessageConverter -> bean} 定位。
     */
    private static void collectListenerBeans(Object root, Set<Object> out,
                                             IdentityHashMap<Object, Boolean> visited, int depth) {
        if (root == null || depth > 6 || visited.containsKey(root)) {
            return;
        }
        visited.put(root, Boolean.TRUE);
        Class<?> type = root.getClass();
        if (type.isPrimitive() || type.isArray() || root instanceof String || root instanceof Class<?>
                || root instanceof Number || root instanceof Boolean || root instanceof Collection<?>
                || root instanceof Map<?, ?>) {
            return;
        }
        Object bean = invokeNoArg(root, "getBean");
        if (bean != null && !(bean instanceof String)) {
            out.add(bean);
        }
        Object delegate = invokeNoArg(root, "getDelegate");
        if (delegate != null && delegate != root) {
            collectListenerBeans(delegate, out, visited, depth + 1);
        }
        Object direct = SpringFieldSupport.readField(root, "bean");
        if (direct != null) {
            out.add(direct);
        }
        for (String fieldName : LISTENER_WRAPPER_FIELDS) {
            if ("bean".equals(fieldName)) {
                continue;
            }
            Object child = SpringFieldSupport.readField(root, fieldName);
            if (child != null && child != root) {
                collectListenerBeans(child, out, visited, depth + 1);
            }
        }
    }

    private static void stopAndUnregister(Object registry, String id, Object container, String kind) {
        try {
            Method stop = publicOrDeclaredNoArg(container.getClass(), "stop");
            if (stop != null) {
                stop.setAccessible(true);
                stop.invoke(container);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] " + kind + " container stop failed for id " + id + ": " + t);
        }
        try {
            Method unregister = SpringFieldSupport.findMethod(registry.getClass(),
                    "unregisterListenerContainer", String.class);
            if (unregister != null) {
                unregister.invoke(registry, id);
            } else {
                Object containersValue = SpringFieldSupport.readField(registry, "listenerContainers");
                if (containersValue instanceof Map<?, ?> map) {
                    map.remove(id);
                } else {
                    HotReloadLog.warn("[spring] " + kind + " registry cannot unregister container id " + id);
                }
            }
            HotReloadLog.debug("[spring] " + kind + " listener container stopped/removed: " + id);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] " + kind + " container unregister failed for id " + id + ": " + t);
        }
    }

    // ------------------------------------------------------------------
    // 注解扫描
    // ------------------------------------------------------------------

    /**
     * 镜像 Kafka 后处理器的注解查找：{@code AnnotatedElementUtils.findMergedAnnotation}（单注解/组合注解）
     * + {@code AnnotationUtils.findAnnotation}（{@code @KafkaListeners} 重复注解容器）。
     */
    private static Set<Annotation> findListenerAnnotations(AnnotatedElement element,
                                                           Class<? extends Annotation> listenerType,
                                                           Class<? extends Annotation> containerType) {
        Set<Annotation> listeners = new LinkedHashSet<>();
        if (element == null || listenerType == null) {
            return listeners;
        }
        try {
            Annotation merged = AnnotatedElementUtils.findMergedAnnotation(element, listenerType);
            if (merged != null) {
                listeners.add(merged);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @" + listenerType.getSimpleName()
                    + " on " + element + ": " + t);
        }
        if (containerType != null) {
            try {
                Annotation container = AnnotationUtils.findAnnotation(element, containerType);
                if (container != null) {
                    Object value = invokeNoArg(container, "value");
                    if (value instanceof Annotation[] annotations) {
                        Collections.addAll(listeners, annotations);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot read @@" + containerType.getSimpleName()
                        + " on " + element + ": " + t);
            }
        }
        return listeners;
    }

    /**
     * 镜像 Rabbit 后处理器的注解查找：{@code MergedAnnotations.stream} 自动展开重复注解容器与组合注解。
     */
    private static List<Annotation> findRabbitListenerAnnotations(AnnotatedElement element,
                                                                  Class<? extends Annotation> listenerType) {
        List<Annotation> listeners = new ArrayList<>();
        if (element == null || listenerType == null) {
            return listeners;
        }
        try {
            MergedAnnotations.from(element, SearchStrategy.TYPE_HIERARCHY)
                    .stream(listenerType)
                    .forEach(merged -> {
                        Annotation annotation = merged.synthesize();
                        if (annotation != null) {
                            listeners.add(annotation);
                        }
                    });
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @" + listenerType.getSimpleName()
                    + " on " + element + ": " + t);
        }
        return listeners;
    }

    private static List<Annotation> findJmsListenerAnnotations(AnnotatedElement element,
                                                               Class<? extends Annotation> listenerType,
                                                               Class<? extends Annotation> containerType) {
        List<Annotation> listeners = findRabbitListenerAnnotations(element, listenerType);
        if (listeners.isEmpty()) {
            listeners.addAll(findListenerAnnotations(element, listenerType, containerType));
        }
        return listeners;
    }

    // ------------------------------------------------------------------
    // 通用辅助
    // ------------------------------------------------------------------

    private static void clearClassKeyedEntries(Object holder, String fieldName, Set<String> classNames) {
        Object value = SpringFieldSupport.readField(holder, fieldName);
        if (value instanceof Map<?, ?> map) {
            List<Object> keys = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (matchesCacheKey(entry.getKey(), classNames)) {
                    keys.add(entry.getKey());
                }
            }
            for (Object key : keys) {
                try {
                    map.remove(key);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot remove cache entry " + key + ": " + t);
                }
            }
        } else if (value instanceof Set<?> set) {
            List<Object> items = new ArrayList<>();
            for (Object item : set) {
                if (matchesCacheKey(item, classNames)) {
                    items.add(item);
                }
            }
            for (Object item : items) {
                try {
                    set.remove(item);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot remove cached class " + item + ": " + t);
                }
            }
        }
    }

    private static boolean matchesCacheKey(Object key, Set<String> classNames) {
        return key instanceof Class<?> cls && SpringFieldSupport.matchesClassName(cls.getName(), classNames);
    }

    private static Set<String> cleanupNames(ConfigurableListableBeanFactory factory,
                                            Collection<Class<?>> classes, Set<String> beanNames) {
        Set<String> names = new LinkedHashSet<>(SpringFieldSupport.changedClassNames(classes));
        for (String beanName : beanNames) {
            try {
                Object bean = beanOrNull(factory, beanName);
                if (bean != null) {
                    names.add(bean.getClass().getName());
                    Class<?> targetClass = SpringFieldSupport.targetClass(bean);
                    if (targetClass != null) {
                        names.add(targetClass.getName());
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return names;
    }

    private static Object resolveRegistry(ConfigurableListableBeanFactory factory, Object processor,
                                          String[] registryBeans, String processorFieldName) {
        Object registry = SpringFieldSupport.readField(processor, processorFieldName);
        if (registry != null) {
            return registry;
        }
        for (String beanName : registryBeans) {
            Object candidate = beanOrNull(factory, beanName);
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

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
            if (method == null) {
                return null;
            }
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
            // ignore
        }
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        return contextLoader != null ? contextLoader : SpringMessagingRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String className, ClassLoader loader) {
        try {
            return Class.forName(className, false, loader);
        } catch (Throwable notPresent) {
            try {
                return Class.forName(className, false, SpringMessagingRefresher.class.getClassLoader());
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
