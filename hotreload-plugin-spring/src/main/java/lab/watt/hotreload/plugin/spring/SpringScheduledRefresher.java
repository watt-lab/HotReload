package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * @Scheduled 任务热注册：类重定义后只取消并重注册受影响 Bean 自己的调度任务。
 *
 * <p>Spring 的 {@code ScheduledAnnotationBeanPostProcessor} 只在启动时扫描一次 {@code @Scheduled} /
 * {@code @Schedules}，并在私有 {@code scheduledTasks}（以 Bean 实例为 key）中记录每个 Bean 的任务。
 * 这里复用其真实注册入口 {@code processScheduled(Scheduled, Method, Object)} 与按 Bean 取消入口
 * {@code cancelScheduledTasks(Object)}，避免影响容器内其它 Bean 的调度任务。</p>
 */
final class SpringScheduledRefresher {

    private static final String SCHEDULED_ANNOTATION = "org.springframework.scheduling.annotation.Scheduled";
    private static final String SCHEDULES_ANNOTATION = "org.springframework.scheduling.annotation.Schedules";
    private static final String POST_PROCESSOR_CLASS =
            "org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor";

    private SpringScheduledRefresher() {
    }

    /**
     * 对被重定义的类，只取消并重新注册对应 Bean 的 @Scheduled 任务。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                refreshContext(context, classes);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] @Scheduled refresh failed for context '"
                        + SpringFieldSupport.safeName(context) + "': " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, Collection<Class<?>> classes) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        String[] processorBeanNames = SpringFieldSupport.findBeansOfType(factory, POST_PROCESSOR_CLASS);
        if (processorBeanNames == null || processorBeanNames.length == 0) {
            return;
        }
        Set<String> beanNames = SpringFieldSupport.matchBeanNames(factory, classes);
        if (beanNames.isEmpty()) {
            return;
        }
        for (String processorBeanName : processorBeanNames) {
            refreshWithProcessor(factory, processorBeanName, beanNames);
        }
    }

    private static void refreshWithProcessor(ConfigurableListableBeanFactory factory,
                                             String processorBeanName,
                                             Set<String> beanNames) {
        Object processor;
        try {
            processor = factory.getBean(processorBeanName);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot obtain @Scheduled processor '" + processorBeanName + "': " + t, t);
            return;
        }
        ClassLoader loader = processor.getClass().getClassLoader();
        Class<? extends Annotation> scheduledType = resolveAnnotationType(loader, SCHEDULED_ANNOTATION);
        if (scheduledType == null) {
            HotReloadLog.debug("[spring] @Scheduled annotation type is not available, skip scheduled refresh");
            return;
        }
        Class<? extends Annotation> schedulesType = resolveAnnotationType(loader, SCHEDULES_ANNOTATION);
        Method processScheduled = SpringFieldSupport.findMethod(processor.getClass(), "processScheduled",
                scheduledType, Method.class, Object.class);
        if (processScheduled == null) {
            HotReloadLog.warn("[spring] @Scheduled re-register unavailable: processScheduled("
                    + scheduledType.getSimpleName() + ", Method, Object) not found on "
                    + processor.getClass().getName());
            return;
        }
        Method cancelScheduledTasks = SpringFieldSupport.findMethod(processor.getClass(), "cancelScheduledTasks",
                Object.class);
        for (String beanName : beanNames) {
            try {
                Object bean = factory.getBean(beanName);
                refreshBean(processor, bean, beanName, scheduledType, schedulesType,
                        processScheduled, cancelScheduledTasks);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] @Scheduled refresh failed for bean '" + beanName + "': " + t, t);
            }
        }
    }

    private static void refreshBean(Object processor,
                                    Object bean,
                                    String beanName,
                                    Class<? extends Annotation> scheduledType,
                                    Class<? extends Annotation> schedulesType,
                                    Method processScheduled,
                                    Method cancelScheduledTasks) {
        Class<?> userClass = SpringFieldSupport.targetClass(bean);
        if (userClass == null) {
            userClass = bean.getClass();
        }
        Map<Method, Set<Annotation>> scheduledMethods;
        try {
            scheduledMethods = findScheduledMethods(userClass, scheduledType, schedulesType);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] @Scheduled scan failed for bean '" + beanName + "' ("
                    + userClass.getName() + "): " + t, t);
            return;
        }
        // 先只取消当前 Bean 实例对应的旧任务；取消失败时保留旧任务、跳过重注册，避免重复调度
        if (!cancelTasksForBean(processor, bean, beanName, cancelScheduledTasks)) {
            HotReloadLog.warn("[spring] @Scheduled re-register skipped for bean '" + beanName
                    + "': cannot cancel existing tasks, keeping old schedule");
            return;
        }
        if (scheduledMethods.isEmpty()) {
            HotReloadLog.info("[spring] @Scheduled cleared for bean '" + beanName + "' (" + userClass.getName() + ")");
            return;
        }
        int registered = 0;
        int failed = 0;
        for (Map.Entry<Method, Set<Annotation>> entry : scheduledMethods.entrySet()) {
            Method userMethod = entry.getKey();
            Method invocableMethod = SpringFieldSupport.selectInvocableMethod(userMethod, bean.getClass());
            if (invocableMethod == null) {
                invocableMethod = userMethod;
            }
            for (Annotation annotation : entry.getValue()) {
                try {
                    processScheduled.invoke(processor, annotation, invocableMethod, bean);
                    registered++;
                } catch (Throwable t) {
                    failed++;
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    HotReloadLog.warn("[spring] @Scheduled register failed for " + userClass.getName()
                            + "." + userMethod.getName() + " on bean '" + beanName + "': " + cause, cause);
                }
            }
        }
        if (failed == 0) {
            HotReloadLog.info("[spring] @Scheduled re-registered for bean '" + beanName + "' ("
                    + userClass.getName() + ", " + registered + " task(s))");
        } else {
            HotReloadLog.warn("[spring] @Scheduled partially re-registered for bean '" + beanName + "' ("
                    + userClass.getName() + ", " + registered + " ok, " + failed + " failed)");
        }
    }

    /**
     * 扫描用户类（含继承链与接口）上的 {@code @Scheduled} / 可重复容器 {@code @Schedules}，
     * 与 Spring 自身 {@code postProcessAfterInitialization} 的解析方式保持一致。
     */
    private static Map<Method, Set<Annotation>> findScheduledMethods(Class<?> userClass,
                                                                      Class<? extends Annotation> scheduledType,
                                                                      Class<? extends Annotation> schedulesType) {
        return MethodIntrospector.selectMethods(userClass,
                (MethodIntrospector.MetadataLookup<Set<Annotation>>) method
                        -> scheduledAnnotationsOn(method, scheduledType, schedulesType));
    }

    private static Set<Annotation> scheduledAnnotationsOn(Method method,
                                                           Class<? extends Annotation> scheduledType,
                                                           Class<? extends Annotation> schedulesType) {
        Set<? extends Annotation> found = schedulesType != null
                ? AnnotatedElementUtils.getMergedRepeatableAnnotations(method, scheduledType, schedulesType)
                : AnnotatedElementUtils.getMergedRepeatableAnnotations(method, scheduledType);
        if (found.isEmpty()) {
            return null;
        }
        return new LinkedHashSet<Annotation>(found);
    }

    /**
     * 只取消当前 Bean 实例的旧任务：优先调用 Spring 私有的 {@code cancelScheduledTasks(Object bean)}，
     * 不可用时回退为按 Bean 实例 identity 从 {@code scheduledTasks} / {@code reactiveSubscriptions} 精确移除。
     */
    private static boolean cancelTasksForBean(Object processor,
                                              Object bean,
                                              String beanName,
                                              Method cancelScheduledTasks) {
        if (cancelScheduledTasks != null) {
            try {
                cancelScheduledTasks.invoke(processor, bean);
                return true;
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                HotReloadLog.debug("[spring] cancelScheduledTasks(bean) failed for bean '" + beanName
                        + "', trying scheduledTasks registry fallback: " + cause);
            }
        }
        return cancelTasksFromRegistry(processor, bean, beanName);
    }

    private static boolean cancelTasksFromRegistry(Object processor, Object bean, String beanName) {
        Field scheduledTasksField = SpringFieldSupport.findField(processor.getClass(), "scheduledTasks");
        if (scheduledTasksField == null) {
            return false;
        }
        Object registered;
        try {
            registered = scheduledTasksField.get(processor);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read scheduledTasks for bean '" + beanName + "': " + t);
            return false;
        }
        if (!(registered instanceof Map<?, ?> scheduledTasks)) {
            return false;
        }
        Object removedTasks;
        synchronized (scheduledTasks) {
            removedTasks = removeBeanEntry(scheduledTasks, bean);
        }
        if (removedTasks instanceof Collection<?> tasks) {
            cancelScheduledTaskInstances(tasks, beanName);
        }
        cancelReactiveSubscriptions(processor, bean, beanName);
        return true;
    }

    /**
     * 仅在 Map 中按 Bean 实例 identity 移除条目，绝不按 equals 匹配其它 Bean 的 key。
     */
    private static Object removeBeanEntry(Map<?, ?> map, Object bean) {
        for (Object key : map.keySet()) {
            if (key == bean) {
                return map.remove(key);
            }
        }
        return null;
    }

    private static void cancelScheduledTaskInstances(Collection<?> tasks, String beanName) {
        for (Object task : tasks) {
            if (task == null) {
                continue;
            }
            try {
                Method cancelWithFlag = SpringFieldSupport.findMethod(task.getClass(), "cancel", boolean.class);
                if (cancelWithFlag != null) {
                    cancelWithFlag.invoke(task, false);
                    continue;
                }
                Method cancel = SpringFieldSupport.findMethod(task.getClass(), "cancel");
                if (cancel != null) {
                    cancel.invoke(task);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot cancel scheduled task for bean '" + beanName + "': " + t);
            }
        }
    }

    private static void cancelReactiveSubscriptions(Object processor, Object bean, String beanName) {
        Field reactiveField = SpringFieldSupport.findField(processor.getClass(), "reactiveSubscriptions");
        if (reactiveField == null) {
            return;
        }
        try {
            Object value = reactiveField.get(processor);
            if (!(value instanceof Map<?, ?> reactiveSubscriptions)) {
                return;
            }
            Object removed;
            synchronized (reactiveSubscriptions) {
                removed = removeBeanEntry(reactiveSubscriptions, bean);
            }
            if (removed instanceof Collection<?> subscriptions) {
                for (Object subscription : subscriptions) {
                    if (subscription instanceof Runnable runnable) {
                        try {
                            runnable.run();
                        } catch (Throwable t) {
                            HotReloadLog.debug("[spring] cannot cancel reactive subscription for bean '"
                                    + beanName + "': " + t);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot clean reactiveSubscriptions for bean '" + beanName + "': " + t);
        }
    }

    private static Class<? extends Annotation> resolveAnnotationType(ClassLoader loader, String className) {
        try {
            ClassLoader effective = loader != null ? loader : SpringScheduledRefresher.class.getClassLoader();
            return Class.forName(className, false, effective).asSubclass(Annotation.class);
        } catch (Throwable notPresent) {
            return null;
        }
    }
}
