package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * XXL-JOB {@code @XxlJob} 任务处理器热注册器（包内私有）。
 *
 * <p>XXL-JOB 只在启动期扫描一遍 {@code @XxlJob} 方法并注册为 {@code MethodJobHandler}，之后不再扫描。
 * 类重定义后这里负责：从静态注册表（{@code JobHandlerRepository} / {@code XxlJobExecutor}）中找出归属当前
 * 重定义类的旧 handler 并移除，再按新类上的 {@code @XxlJob} 注解重新创建 {@code MethodJobHandler} 并注册；
 * 只影响当前类对应的 handler，不会动容器内其它任务。</p>
 *
 * <p>XXL-JOB 属于可选依赖：主代码不引用其任何类型，全部通过类存在守卫 + 反射访问。优先从 Spring 上下文里的
 * {@code XxlJobSpringExecutor} Bean 的 {@code applicationContext} 定位方法所属 Bean 实例，拿不到时降级为
 * 静态方法 / 无参构造新实例。类缺失、注册表不可用、单个方法/Bean 失败均被隔离并记录日志，不向调用方抛异常。</p>
 */
final class SpringXxlJobRefresher {

    private static final String XXL_JOB_ANNOTATION = "com.xxl.job.core.handler.annotation.XxlJob";
    private static final String XXL_JOB_EXECUTOR = "com.xxl.job.core.executor.XxlJobExecutor";
    private static final String JOB_HANDLER_REPOSITORY = "com.xxl.job.core.executor.JobHandlerRepository";
    private static final String METHOD_JOB_HANDLER = "com.xxl.job.core.handler.impl.MethodJobHandler";
    private static final String XXL_JOB_SPRING_EXECUTOR = "com.xxl.job.core.executor.impl.XxlJobSpringExecutor";
    private static final String I_JOB_HANDLER = "com.xxl.job.core.handler.IJobHandler";
    private static final String JOB_HANDLER_REPOSITORY_FIELD = "jobHandlerRepository";

    /** 注册表缺少可遍历 map 时的兜底：记录每个类最近一次成功注册的 handler 名。 */
    private static final Map<Class<?>, Set<String>> TRACKED_HANDLER_NAMES = new ConcurrentHashMap<>();

    private SpringXxlJobRefresher() {
    }

    /**
     * 对被重定义的类，移除其旧的 {@code @XxlJob} handler 并按新类上的注解重新注册。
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
        List<ConfigurableApplicationContext> contexts = resolveContexts();
        ClassLoader loader = selectLoader(contexts);
        Class<?> annotationType = loadClass(XXL_JOB_ANNOTATION, loader);
        if (annotationType == null || !annotationType.isAnnotation()) {
            HotReloadLog.debug("[spring] xxl-job is not on the classpath, @XxlJob refresh skipped");
            return;
        }
        Class<?> handlerType = loadClass(METHOD_JOB_HANDLER, loader);
        if (handlerType == null) {
            HotReloadLog.debug("[spring] xxl-job MethodJobHandler not found, @XxlJob refresh skipped");
            return;
        }
        JobRegistry registry = resolveRegistry(loader);
        if (registry == null) {
            HotReloadLog.debug("[spring] xxl-job handler registry not found, @XxlJob refresh skipped");
            return;
        }
        for (Class<?> cls : targets) {
            try {
                refreshClass(cls, annotationType, handlerType, registry, contexts);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] @XxlJob refresh failed for class " + cls.getName() + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 单个类的刷新
    // ------------------------------------------------------------------

    private static void refreshClass(Class<?> cls,
                                     Class<?> annotationType,
                                     Class<?> handlerType,
                                     JobRegistry registry,
                                     List<ConfigurableApplicationContext> contexts) {
        Set<String> oldNames = findRegisteredNames(cls, registry);
        Set<String> tracked = TRACKED_HANDLER_NAMES.get(cls);
        if (tracked != null) {
            for (String name : tracked) {
                if (oldNames.contains(name)) {
                    continue;
                }
                Object current = registry.load(name);
                if (current != null && handlerBelongsToClass(current, cls)) {
                    oldNames.add(name);
                }
            }
        }
        Map<Method, Annotation> annotatedMethods = findXxlJobMethods(cls, annotationType);
        if (oldNames.isEmpty() && annotatedMethods.isEmpty()) {
            TRACKED_HANDLER_NAMES.remove(cls);
            return;
        }

        int removed = 0;
        for (String name : oldNames) {
            try {
                if (registry.remove(name)) {
                    removed++;
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] @XxlJob handler remove failed for '" + name
                        + "' (" + cls.getName() + "): " + t, t);
            }
        }
        if (annotatedMethods.isEmpty()) {
            TRACKED_HANDLER_NAMES.remove(cls);
            HotReloadLog.info("[spring] @XxlJob handlers cleared for " + cls.getName()
                    + " (" + removed + " removed)");
            return;
        }

        List<Object> beans = resolveBeans(cls, contexts);
        boolean fallbackAttempted = false;
        Object fallbackInstance = null;
        Set<String> newlyRegistered = new LinkedHashSet<>();
        int registered = 0;
        int failed = 0;

        for (Map.Entry<Method, Annotation> entry : annotatedMethods.entrySet()) {
            Method method = entry.getKey();
            Annotation annotation = entry.getValue();
            String name = stringAttribute(annotation, "value");
            if (name == null || name.isBlank()) {
                failed++;
                HotReloadLog.warn("[spring] @XxlJob method " + cls.getName() + "." + method.getName()
                        + " has blank handler name, skipped");
                continue;
            }
            name = name.trim();
            Method initMethod = findLifecycleMethod(cls, annotation, "init");
            Method destroyMethod = findLifecycleMethod(cls, annotation, "destroy");

            List<Object> targets = new ArrayList<>();
            if (beans.isEmpty()) {
                if (!fallbackAttempted) {
                    fallbackAttempted = true;
                    fallbackInstance = instantiateQuietly(cls);
                }
                if (fallbackInstance != null || Modifier.isStatic(method.getModifiers())) {
                    targets.add(fallbackInstance);
                }
            } else {
                targets.addAll(beans);
            }
            if (targets.isEmpty()) {
                failed++;
                HotReloadLog.warn("[spring] @XxlJob cannot resolve bean instance for " + cls.getName()
                        + "." + method.getName() + " ('" + name + "'), skipped");
                continue;
            }
            boolean handlerClassMissing = false;
            for (Object target : targets) {
                try {
                    Object handler = createMethodJobHandler(handlerType, cls, target, method,
                            initMethod, destroyMethod);
                    registry.register(name, handler);
                    registered++;
                    newlyRegistered.add(name);
                } catch (Throwable t) {
                    Throwable cause = rootCause(t);
                    failed++;
                    HotReloadLog.warn("[spring] @XxlJob register failed for " + cls.getName() + "."
                            + method.getName() + " ('" + name + "'): " + cause, cause);
                    if (cause instanceof NoSuchMethodException) {
                        handlerClassMissing = true;
                        break;
                    }
                }
            }
            if (handlerClassMissing) {
                // handler 类无可用构造器时继续尝试其它方法，避免整批卡死
                HotReloadLog.warn("[spring] @XxlJob MethodJobHandler has no compatible constructor for "
                        + cls.getName() + "." + method.getName());
            }
        }

        if (newlyRegistered.isEmpty()) {
            TRACKED_HANDLER_NAMES.remove(cls);
        } else {
            TRACKED_HANDLER_NAMES.put(cls, newlyRegistered);
        }
        if (failed == 0) {
            HotReloadLog.info("[spring] @XxlJob re-registered for " + cls.getName() + " ("
                    + registered + " handler(s), " + removed + " removed)");
        } else {
            HotReloadLog.warn("[spring] @XxlJob partially re-registered for " + cls.getName() + " ("
                    + registered + " ok, " + failed + " failed, " + removed + " removed)");
        }
    }

    // ------------------------------------------------------------------
    // 旧 handler 定位
    // ------------------------------------------------------------------

    private static Set<String> findRegisteredNames(Class<?> cls, JobRegistry registry) {
        Set<String> names = new LinkedHashSet<>();
        Map<?, ?> map = registry.handlers();
        if (map == null) {
            return names;
        }
        try {
            List<Object> keys = new ArrayList<>();
            for (Object key : map.keySet()) {
                if (key instanceof String) {
                    keys.add(key);
                }
            }
            for (Object keyObj : keys) {
                String key = (String) keyObj;
                Object handler = map.get(keyObj);
                if (handlerBelongsToClass(handler, cls)) {
                    names.add(key);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot scan xxl-job handler registry for " + cls.getName() + ": " + t);
        }
        return names;
    }

    /**
     * 判断 handler 是否归属某个类：只认带 {@code Method} 字段的 MethodJobHandler（含子类），
     * 按其 {@code method} 声明类 / {@code target} 类 / 旧版 {@code clazz} 字段比对。
     */
    private static boolean handlerBelongsToClass(Object handler, Class<?> cls) {
        if (handler == null || cls == null) {
            return false;
        }
        try {
            Field methodField = SpringFieldSupport.findField(handler.getClass(), "method");
            if (methodField == null || !Method.class.isAssignableFrom(methodField.getType())) {
                return false;
            }
            Object methodValue = methodField.get(handler);
            if (!(methodValue instanceof Method method)) {
                return false;
            }
            Class<?> declaring = method.getDeclaringClass();
            if (sameClass(declaring, cls)) {
                return true;
            }
            Object target = SpringFieldSupport.readField(handler, "target");
            if (target != null) {
                Class<?> targetClass = SpringFieldSupport.targetClass(target);
                if (targetClass == null) {
                    targetClass = target.getClass();
                }
                if (sameClass(targetClass, cls)) {
                    return true;
                }
            }
            Object clazz = SpringFieldSupport.readField(handler, "clazz");
            if (clazz instanceof Class<?> handlerClass && sameClass(handlerClass, cls)) {
                return true;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot inspect xxl-job handler " + handler.getClass().getName()
                    + ": " + t);
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 注解扫描与 Bean 解析
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<Method, Annotation> findXxlJobMethods(Class<?> cls, Class<?> annotationType) {
        Map<Method, Annotation> result = new LinkedHashMap<>();
        try {
            Map<Method, Annotation> found = MethodIntrospector.selectMethods(cls,
                    (MethodIntrospector.MetadataLookup<Annotation>) method -> {
                        try {
                            return AnnotatedElementUtils.findMergedAnnotation(method,
                                    (Class<? extends Annotation>) annotationType);
                        } catch (Throwable t) {
                            return null;
                        }
                    });
            if (found != null) {
                result.putAll(found);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] @XxlJob method scan failed for " + cls.getName() + ": " + t);
        }
        return result;
    }

    private static List<ConfigurableApplicationContext> resolveContexts() {
        List<ConfigurableApplicationContext> active = SpringContextRegistry.activeContexts();
        List<ConfigurableApplicationContext> result = new ArrayList<>();
        Set<ConfigurableApplicationContext> seen =
                Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (ConfigurableApplicationContext context : active) {
            if (context == null) {
                continue;
            }
            try {
                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                String[] executorNames = SpringFieldSupport.findBeansOfType(factory, XXL_JOB_SPRING_EXECUTOR);
                for (String executorName : executorNames) {
                    try {
                        Object executor = factory.getBean(executorName);
                        Object appContext = SpringFieldSupport.readField(executor, "applicationContext");
                        if (appContext instanceof ConfigurableApplicationContext executorContext
                                && seen.add(executorContext)) {
                            result.add(executorContext);
                        }
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] cannot read XxlJobSpringExecutor '" + executorName
                                + "' applicationContext: " + t);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot inspect xxl-job executor beans: " + t);
            }
        }
        for (ConfigurableApplicationContext context : active) {
            if (context != null && seen.add(context)) {
                result.add(context);
            }
        }
        return result;
    }

    private static List<Object> resolveBeans(Class<?> cls, List<ConfigurableApplicationContext> contexts) {
        List<Object> beans = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (ConfigurableApplicationContext context : contexts) {
            try {
                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                Set<String> beanNames = SpringFieldSupport.matchBeanNames(factory, Collections.singletonList(cls));
                for (String beanName : beanNames) {
                    try {
                        Object bean = factory.getBean(beanName);
                        if (bean != null && seen.add(bean)) {
                            beans.add(bean);
                        }
                    } catch (Throwable t) {
                        HotReloadLog.debug("[spring] cannot resolve xxl-job bean '" + beanName + "': " + t);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] xxl-job bean scan failed for " + cls.getName() + ": " + t);
            }
        }
        return beans;
    }

    private static Object instantiateQuietly(Class<?> cls) {
        try {
            Constructor<?> constructor = cls.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot instantiate @XxlJob class " + cls.getName() + ": " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // MethodJobHandler 构造（兼容 2.x 各版本构造器）
    // ------------------------------------------------------------------

    private static Object createMethodJobHandler(Class<?> handlerType,
                                                 Class<?> cls,
                                                 Object target,
                                                 Method method,
                                                 Method initMethod,
                                                 Method destroyMethod) throws Exception {
        Throwable lastFailure = null;
        for (int arity : new int[]{4, 2}) {
            Constructor<?> constructor = findHandlerConstructor(handlerType, arity);
            if (constructor == null) {
                continue;
            }
            try {
                Object[] args = constructorArgs(constructor, cls, target, method, initMethod, destroyMethod);
                return constructor.newInstance(args);
            } catch (Throwable t) {
                if (lastFailure == null) {
                    lastFailure = t;
                } else {
                    lastFailure.addSuppressed(t);
                }
            }
        }
        if (lastFailure != null) {
            throw asException(lastFailure);
        }
        throw new NoSuchMethodException("no compatible constructor on " + handlerType.getName());
    }

    private static Constructor<?> findHandlerConstructor(Class<?> handlerType, int arity) {
        for (Constructor<?> constructor : handlerType.getDeclaredConstructors()) {
            Class<?>[] params = constructor.getParameterTypes();
            if (params.length != arity) {
                continue;
            }
            if (params[0] != Object.class && params[0] != Class.class) {
                continue;
            }
            if (params[1] != Method.class) {
                continue;
            }
            if (arity == 4 && (params[2] != Method.class || params[3] != Method.class)) {
                continue;
            }
            try {
                constructor.setAccessible(true);
                return constructor;
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot access constructor " + constructor + ": " + t);
            }
        }
        return null;
    }

    private static Object[] constructorArgs(Constructor<?> constructor,
                                            Class<?> cls,
                                            Object target,
                                            Method method,
                                            Method initMethod,
                                            Method destroyMethod) {
        Object first = constructor.getParameterTypes()[0] == Class.class ? cls : target;
        if (constructor.getParameterCount() == 2) {
            return new Object[]{first, method};
        }
        return new Object[]{first, method, initMethod, destroyMethod};
    }

    // ------------------------------------------------------------------
    // 注册表访问（JobHandlerRepository / XxlJobExecutor）
    // ------------------------------------------------------------------

    private static JobRegistry resolveRegistry(ClassLoader loader) {
        Class<?> repositoryType = loadClass(JOB_HANDLER_REPOSITORY, loader);
        Class<?> executorType = loadClass(XXL_JOB_EXECUTOR, loader);
        if (repositoryType == null && executorType == null) {
            return null;
        }
        Map<?, ?> handlers = staticMap(repositoryType, JOB_HANDLER_REPOSITORY_FIELD);
        if (handlers == null) {
            handlers = staticMap(executorType, JOB_HANDLER_REPOSITORY_FIELD);
        }
        Method regist = null;
        Method remove = null;
        Method load = null;
        for (Class<?> type : new Class<?>[]{repositoryType, executorType}) {
            if (type == null) {
                continue;
            }
            if (regist == null) {
                regist = findStaticRegistMethod(type);
            }
            if (remove == null) {
                remove = findStaticStringMethod(type, "removeJobHandler");
            }
            if (load == null) {
                load = findStaticStringMethod(type, "loadJobHandler");
            }
        }
        if (regist == null && handlers == null) {
            return null;
        }
        return new JobRegistry(regist, remove, load, handlers);
    }

    private static Method findStaticRegistMethod(Class<?> type) {
        Method fallback = null;
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
                continue;
            }
            if (!"registJobHandler".equals(method.getName())) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 2 || params[0] != String.class || params[1].isPrimitive()) {
                continue;
            }
            try {
                method.setAccessible(true);
            } catch (Throwable t) {
                continue;
            }
            if (I_JOB_HANDLER.equals(params[1].getName())) {
                return method;
            }
            if (fallback == null) {
                fallback = method;
            }
        }
        return fallback;
    }

    private static Method findStaticStringMethod(Class<?> type, String name) {
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
                continue;
            }
            if (!name.equals(method.getName())) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 1 || params[0] != String.class) {
                continue;
            }
            try {
                method.setAccessible(true);
                return method;
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot access " + type.getName() + "." + name + ": " + t);
            }
        }
        return null;
    }

    private static Map<?, ?> staticMap(Class<?> type, String fieldName) {
        if (type == null) {
            return null;
        }
        try {
            Field field = SpringFieldSupport.findField(type, fieldName);
            if (field == null || !Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            Object value = field.get(null);
            if (value instanceof Map<?, ?> map) {
                return map;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read static xxl-job registry field " + type.getName()
                    + "." + fieldName + ": " + t);
        }
        return null;
    }

    private static final class JobRegistry {
        private final Method registMethod;
        private final Method removeMethod;
        private final Method loadMethod;
        private final Map<?, ?> handlers;

        private JobRegistry(Method registMethod, Method removeMethod, Method loadMethod, Map<?, ?> handlers) {
            this.registMethod = registMethod;
            this.removeMethod = removeMethod;
            this.loadMethod = loadMethod;
            this.handlers = handlers;
        }

        private Map<?, ?> handlers() {
            return handlers;
        }

        private void register(String name, Object handler) throws Exception {
            if (registMethod != null) {
                Class<?>[] params = registMethod.getParameterTypes();
                if (!params[1].isInstance(handler)) {
                    throw new IllegalArgumentException("handler " + handler.getClass().getName()
                            + " is not assignable to " + params[1].getName());
                }
                registMethod.invoke(null, name, handler);
                return;
            }
            if (handlers != null) {
                putHandler(name, handler);
                return;
            }
            throw new IllegalStateException("no xxl-job handler registry available");
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private void putHandler(String name, Object handler) {
            ((Map) handlers).put(name, handler);
        }

        private boolean remove(String name) throws Exception {
            if (removeMethod != null) {
                try {
                    removeMethod.invoke(null, name);
                    return true;
                } catch (Throwable t) {
                    if (handlers == null) {
                        throw asException(t);
                    }
                    HotReloadLog.debug("[spring] removeJobHandler('" + name
                            + "') failed, falling back to registry map: " + rootCause(t));
                }
            }
            if (handlers != null) {
                return handlers.remove(name) != null;
            }
            return false;
        }

        private Object load(String name) {
            if (loadMethod != null) {
                try {
                    return loadMethod.invoke(null, name);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] loadJobHandler('" + name + "') failed: " + t);
                }
            }
            if (handlers != null) {
                try {
                    return handlers.get(name);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot read handler '" + name + "' from registry map: " + t);
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 注解属性与通用反射辅助
    // ------------------------------------------------------------------

    private static String stringAttribute(Object annotation, String attribute) {
        if (annotation == null || attribute == null) {
            return null;
        }
        try {
            Method method = SpringFieldSupport.findMethod(annotation.getClass(), attribute);
            if (method == null) {
                Object annotationType = SpringFieldSupport.invokeForValue(annotation,
                        SpringFieldSupport.findMethod(annotation.getClass(), "annotationType"));
                if (annotationType instanceof Class<?> type) {
                    method = SpringFieldSupport.findMethod(type, attribute);
                }
            }
            if (method == null) {
                return null;
            }
            Object value = SpringFieldSupport.invokeForValue(annotation, method);
            return value instanceof String s ? s : null;
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @XxlJob attribute '" + attribute + "': " + t);
            return null;
        }
    }

    private static Method findLifecycleMethod(Class<?> cls, Object annotation, String attribute) {
        String name = stringAttribute(annotation, attribute);
        if (name == null || name.isBlank()) {
            return null;
        }
        Method method = SpringFieldSupport.findMethod(cls, name.trim());
        if (method == null) {
            HotReloadLog.warn("[spring] @XxlJob " + attribute + " method '" + name.trim()
                    + "' not found on " + cls.getName());
        }
        return method;
    }

    private static ClassLoader selectLoader(List<ConfigurableApplicationContext> contexts) {
        for (ConfigurableApplicationContext context : contexts) {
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
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : SpringXxlJobRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            ClassLoader effective = loader != null ? loader : SpringXxlJobRefresher.class.getClassLoader();
            return Class.forName(name, false, effective);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static boolean sameClass(Class<?> a, Class<?> b) {
        return a == b || (a != null && b != null && a.getName().equals(b.getName()));
    }

    private static Exception asException(Throwable t) {
        if (t instanceof Exception exception) {
            return exception;
        }
        if (t instanceof Error error) {
            throw error;
        }
        return new RuntimeException(t);
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
