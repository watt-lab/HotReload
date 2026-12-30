package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Quartz 任务热注册器（包内私有）。
 *
 * <p>Quartz 在运行期以 {@code JobDetail} 中记录的 Job 类 + {@code Trigger} 存储调度信息；
 * 类重定义后，这里找到活跃 Spring 上下文中的 {@code org.quartz.Scheduler} Bean（直接是
 * {@code Scheduler}，或由 {@code SchedulerFactoryBean} 的 {@code getScheduler()} / {@code getObject()}
 * 暴露），遍历 Scheduler 中 jobClass 匹配重定义类的 Job，对其 Trigger 逐个调用
 * {@code Scheduler.rescheduleJob(triggerKey, trigger)} 重新写入触发器存储，使新版 Job 类/调度元数据生效；
 * 同时支持重定义类本身是 Spring 的 {@code JobDetail} / {@code Trigger} Bean 时，按同路径重新调度。</p>
 *
 * <p>本地 quartz 2.3.2 jar 已用 javap 核对：{@code Scheduler#getJobGroupNames()}、
 * {@code Scheduler#getJobKeys(GroupMatcher)}、{@code Scheduler#getJobDetail(JobKey)}、
 * {@code Scheduler#getTriggersOfJob(JobKey)}、{@code Scheduler#rescheduleJob(TriggerKey, Trigger)}、
 * {@code JobDetail#getJobClass()}、{@code Trigger#getKey()/getNextFireTime()} 均为公开接口方法；
 * {@code GroupMatcher#jobGroupEquals(String)} 为公开静态方法。{@code QuartzScheduler#rescheduleJob}
 * 会从 Trigger 的 startTime 重算首次触发时间并替换存储中的触发器，因此已无下次触发时间（完成/结束）的
 * Trigger 会被跳过，避免把已结束的 Trigger 重新激活；其它 Trigger 保持原 key 与调度定义，重复调用不会产生
 * 重复的 Job/Trigger 记录。注意：若 Trigger 的 startTime 已是过去时间，重算后的 nextFireTime 可能落在过去并
 * 触发一次 Quartz misfire 补跑，这是 {@code rescheduleJob} 的固有语义；未来开始的 Trigger 不受影响。</p>
 *
 * <p>Quartz 属于可选依赖：主代码不引用其任何类型，全部通过类存在守卫 + 反射访问；类缺失、无 Scheduler Bean、
 * 非 Quartz 相关类或单个 Scheduler/Trigger 失败均被隔离并记录日志，不向调用方抛异常。</p>
 */
final class SpringQuartzRefresher {

    private static final String QUARTZ_JOB = "org.quartz.Job";
    private static final String QUARTZ_JOB_DETAIL = "org.quartz.JobDetail";
    private static final String QUARTZ_JOB_KEY = "org.quartz.JobKey";
    private static final String QUARTZ_TRIGGER = "org.quartz.Trigger";
    private static final String QUARTZ_TRIGGER_KEY = "org.quartz.TriggerKey";
    private static final String QUARTZ_SCHEDULER = "org.quartz.Scheduler";
    private static final String QUARTZ_GROUP_MATCHER = "org.quartz.impl.matchers.GroupMatcher";
    private static final String SCHEDULER_FACTORY_BEAN =
            "org.springframework.scheduling.quartz.SchedulerFactoryBean";

    private SpringQuartzRefresher() {
    }

    /**
     * 对被重定义的类，在活跃 Spring 上下文中找到 Quartz Scheduler 并重新调度匹配的 Trigger。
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
            try {
                refreshContext(context, targets);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] quartz refresh failed for context '"
                        + SpringFieldSupport.safeName(context) + "': " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, List<Class<?>> targets) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        ClassLoader loader = resolveLoader(context, factory);
        Class<?> schedulerType = loadClass(QUARTZ_SCHEDULER, loader);
        Class<?> jobType = loadClass(QUARTZ_JOB, loader);
        if (schedulerType == null || jobType == null) {
            HotReloadLog.debug("[spring] quartz is not on the classpath, skip quartz refresh");
            return;
        }
        Class<?> jobDetailType = loadClass(QUARTZ_JOB_DETAIL, loader);
        Class<?> triggerType = loadClass(QUARTZ_TRIGGER, loader);
        if (!isQuartzRelated(targets, jobType, jobDetailType, triggerType)) {
            HotReloadLog.debug("[spring] no redefined class is a Quartz Job/JobDetail/Trigger, skip quartz refresh");
            return;
        }
        Class<?> jobKeyType = loadClass(QUARTZ_JOB_KEY, loader);
        Class<?> triggerKeyType = loadClass(QUARTZ_TRIGGER_KEY, loader);
        Class<?> groupMatcherType = loadClass(QUARTZ_GROUP_MATCHER, loader);
        if (jobKeyType == null || triggerKeyType == null || groupMatcherType == null) {
            HotReloadLog.debug("[spring] quartz key/matcher types not available, skip quartz refresh");
            return;
        }
        QuartzApi api = new QuartzApi(schedulerType, jobDetailType, triggerType,
                jobKeyType, triggerKeyType, groupMatcherType);
        if (api.rescheduleJob == null) {
            HotReloadLog.debug("[spring] quartz Scheduler.rescheduleJob unavailable, skip quartz refresh");
            return;
        }
        List<Object> schedulers = resolveSchedulers(factory, schedulerType, loader);
        if (schedulers.isEmpty()) {
            HotReloadLog.debug("[spring] no Quartz Scheduler bean found, skip quartz refresh");
            return;
        }
        for (Object scheduler : schedulers) {
            try {
                refreshScheduler(scheduler, api, factory, targets);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] quartz scheduler refresh failed: " + rootCause(t), t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 单个 Scheduler 的刷新
    // ------------------------------------------------------------------

    private static void refreshScheduler(Object scheduler,
                                         QuartzApi api,
                                         ConfigurableListableBeanFactory factory,
                                         List<Class<?>> targets) {
        if (isShutdown(scheduler, api)) {
            HotReloadLog.debug("[spring] quartz scheduler is already shutdown, skip refresh");
            return;
        }
        Set<Object> handledTriggerKeys = new LinkedHashSet<>();
        int rescheduled = 0;
        String error = null;
        try {
            rescheduled += rescheduleJobsMatchingClasses(scheduler, api, targets, handledTriggerKeys);
        } catch (Throwable t) {
            error = rootCause(t).toString();
            HotReloadLog.warn("[spring] quartz job scan/reschedule failed: " + rootCause(t), t);
        }
        rescheduled += rescheduleChangedJobDetailBeans(scheduler, api, factory, targets, handledTriggerKeys);
        rescheduled += rescheduleChangedTriggerBeans(scheduler, api, factory, targets, handledTriggerKeys);
        if (rescheduled > 0) {
            HotReloadLog.info("[spring] quartz rescheduled " + rescheduled + " trigger(s) for redefined class(es)");
        } else if (error == null) {
            HotReloadLog.debug("[spring] quartz found no matching job/trigger for redefined class(es)");
        }
    }

    private static int rescheduleJobsMatchingClasses(Object scheduler,
                                                     QuartzApi api,
                                                     List<Class<?>> targets,
                                                     Set<Object> handledTriggerKeys) throws Exception {
        int count = 0;
        if (api.getJobGroupNames == null || api.getJobKeys == null || api.jobGroupEquals == null) {
            HotReloadLog.debug("[spring] quartz scheduler does not expose job group APIs, skip job scan");
            return 0;
        }
        Object groups = invoke(scheduler, api.getJobGroupNames);
        if (!(groups instanceof Collection<?> groupNames)) {
            return 0;
        }
        for (Object groupObj : groupNames) {
            if (!(groupObj instanceof String group)) {
                continue;
            }
            Object matcher = invoke(null, api.jobGroupEquals, group);
            if (matcher == null) {
                continue;
            }
            Object keys = invoke(scheduler, api.getJobKeys, matcher);
            if (!(keys instanceof Collection<?> jobKeys)) {
                continue;
            }
            for (Object jobKey : jobKeys) {
                if (jobKey == null) {
                    continue;
                }
                try {
                    Object jobDetail = invoke(scheduler, api.getJobDetail, jobKey);
                    if (jobDetail == null) {
                        continue;
                    }
                    Object jobClass = invoke(jobDetail, api.jobDetailGetJobClass);
                    if (jobClass instanceof Class<?> cls && matchesTargets(cls, targets)) {
                        count += rescheduleJobTriggers(scheduler, api, jobKey, handledTriggerKeys);
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[spring] quartz cannot inspect/reschedule job " + jobKey + ": "
                            + rootCause(t), t);
                }
            }
        }
        return count;
    }

    private static int rescheduleJobTriggers(Object scheduler,
                                             QuartzApi api,
                                             Object jobKey,
                                             Set<Object> handledTriggerKeys) throws Exception {
        if (api.getTriggersOfJob == null) {
            return 0;
        }
        Object triggers = invoke(scheduler, api.getTriggersOfJob, jobKey);
        if (!(triggers instanceof Collection<?> list)) {
            return 0;
        }
        int count = 0;
        for (Object trigger : list) {
            if (trigger == null) {
                continue;
            }
            try {
                Object triggerKey = invoke(trigger, api.triggerGetKey);
                if (triggerKey == null || !handledTriggerKeys.add(triggerKey)) {
                    continue;
                }
                Object nextFireTime = api.triggerGetNextFireTime == null
                        ? null : invoke(trigger, api.triggerGetNextFireTime);
                if (api.triggerGetNextFireTime != null && nextFireTime == null) {
                    HotReloadLog.debug("[spring] quartz trigger " + triggerKey
                            + " has no next fire time, skip reschedule");
                    continue;
                }
                Object rescheduled = invoke(scheduler, api.rescheduleJob, triggerKey, cloneTrigger(trigger));
                if (rescheduled != null) {
                    count++;
                    HotReloadLog.debug("[spring] quartz trigger rescheduled: " + triggerKey
                            + " for job " + jobKey);
                } else {
                    HotReloadLog.debug("[spring] quartz rescheduleJob returned null for trigger " + triggerKey);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] quartz trigger reschedule failed for job " + jobKey + ": "
                        + rootCause(t), t);
            }
        }
        return count;
    }

    // ------------------------------------------------------------------
    // JobDetail / Trigger Bean 直接变更
    // ------------------------------------------------------------------

    private static int rescheduleChangedJobDetailBeans(Object scheduler,
                                                       QuartzApi api,
                                                       ConfigurableListableBeanFactory factory,
                                                       List<Class<?>> targets,
                                                       Set<Object> handledTriggerKeys) {
        if (factory == null || api.jobDetailType == null) {
            return 0;
        }
        Set<String> changedNames = SpringFieldSupport.changedClassNames(targets);
        int count = 0;
        for (String beanName : beanNamesOfType(factory, api.jobDetailType)) {
            try {
                Object bean = factory.getBean(beanName);
                if (bean == null || !api.jobDetailType.isInstance(bean)) {
                    continue;
                }
                Class<?> beanClass = SpringFieldSupport.targetClass(bean);
                if (beanClass == null) {
                    beanClass = bean.getClass();
                }
                if (!SpringFieldSupport.matchesClassName(beanClass.getName(), changedNames)) {
                    continue;
                }
                Object jobKey = invoke(bean, api.jobDetailGetKey);
                if (jobKey != null) {
                    count += rescheduleJobTriggers(scheduler, api, jobKey, handledTriggerKeys);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] quartz JobDetail bean reschedule failed for '" + beanName
                        + "': " + rootCause(t), t);
            }
        }
        return count;
    }

    private static int rescheduleChangedTriggerBeans(Object scheduler,
                                                     QuartzApi api,
                                                     ConfigurableListableBeanFactory factory,
                                                     List<Class<?>> targets,
                                                     Set<Object> handledTriggerKeys) {
        if (factory == null || api.triggerType == null) {
            return 0;
        }
        Set<String> changedNames = SpringFieldSupport.changedClassNames(targets);
        int count = 0;
        for (String beanName : beanNamesOfType(factory, api.triggerType)) {
            try {
                Object bean = factory.getBean(beanName);
                if (bean == null || !api.triggerType.isInstance(bean)) {
                    continue;
                }
                Class<?> beanClass = SpringFieldSupport.targetClass(bean);
                if (beanClass == null) {
                    beanClass = bean.getClass();
                }
                if (!SpringFieldSupport.matchesClassName(beanClass.getName(), changedNames)) {
                    continue;
                }
                Object triggerKey = invoke(bean, api.triggerGetKey);
                if (triggerKey == null || !handledTriggerKeys.add(triggerKey)) {
                    continue;
                }
                Object rescheduled = invoke(scheduler, api.rescheduleJob, triggerKey, cloneTrigger(bean));
                if (rescheduled != null) {
                    count++;
                    HotReloadLog.debug("[spring] quartz trigger bean rescheduled: '" + beanName
                            + "' (" + triggerKey + ")");
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] quartz Trigger bean reschedule failed for '" + beanName
                        + "': " + rootCause(t), t);
            }
        }
        return count;
    }

    // ------------------------------------------------------------------
    // Scheduler / 类型解析
    // ------------------------------------------------------------------

    private static List<Object> resolveSchedulers(ConfigurableListableBeanFactory factory,
                                                  Class<?> schedulerType,
                                                  ClassLoader loader) {
        List<Object> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String beanName : beanNamesOfType(factory, schedulerType)) {
            addSchedulerCandidate(factory, beanName, schedulerType, seen, result);
        }
        Class<?> schedulerFactoryType = loadClass(SCHEDULER_FACTORY_BEAN, loader);
        if (schedulerFactoryType != null) {
            for (String beanName : beanNamesOfType(factory, schedulerFactoryType)) {
                addSchedulerCandidate(factory, beanName, schedulerType, seen, result);
                addFactoryBeanScheduler(factory, beanName, schedulerType, seen, result);
            }
        }
        return result;
    }

    private static void addSchedulerCandidate(ConfigurableListableBeanFactory factory,
                                              String beanName,
                                              Class<?> schedulerType,
                                              Set<Object> seen,
                                              List<Object> result) {
        try {
            Object bean = factory.getBean(beanName);
            if (bean != null && schedulerType.isInstance(bean) && seen.add(bean)) {
                result.add(bean);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] quartz cannot resolve Scheduler bean '" + beanName + "': " + t);
        }
    }

    private static void addFactoryBeanScheduler(ConfigurableListableBeanFactory factory,
                                                String beanName,
                                                Class<?> schedulerType,
                                                Set<Object> seen,
                                                List<Object> result) {
        try {
            Object factoryBean = factory.getBean("&" + beanName);
            if (factoryBean == null) {
                return;
            }
            Object scheduler = invokeNoArg(factoryBean, "getScheduler");
            if (!schedulerType.isInstance(scheduler)) {
                scheduler = invokeNoArg(factoryBean, "getObject");
            }
            if (schedulerType.isInstance(scheduler) && seen.add(scheduler)) {
                result.add(scheduler);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] quartz cannot resolve SchedulerFactoryBean '" + beanName + "': " + t);
        }
    }

    private static String[] beanNamesOfType(ConfigurableListableBeanFactory factory, Class<?> type) {
        try {
            String[] names = factory.getBeanNamesForType(type, true, false);
            return names != null ? names : new String[0];
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] quartz cannot query beans of type " + type.getName() + ": " + t);
            return new String[0];
        }
    }

    private static boolean isQuartzRelated(List<Class<?>> targets,
                                           Class<?> jobType,
                                           Class<?> jobDetailType,
                                           Class<?> triggerType) {
        for (Class<?> cls : targets) {
            if (cls == null) {
                continue;
            }
            if (isAssignable(cls, jobType) || isAssignable(cls, jobDetailType)
                    || isAssignable(cls, triggerType)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAssignable(Class<?> cls, Class<?> type) {
        if (cls == null || type == null) {
            return false;
        }
        if (type.isAssignableFrom(cls)) {
            return true;
        }
        String typeName = type.getName();
        if (typeName.equals(cls.getName())) {
            return true;
        }
        for (Class<?> c = cls.getSuperclass(); c != null; c = c.getSuperclass()) {
            if (typeName.equals(c.getName())) {
                return true;
            }
            if (implementsNamed(c, typeName)) {
                return true;
            }
        }
        return implementsNamed(cls, typeName);
    }

    private static boolean implementsNamed(Class<?> type, String interfaceName) {
        for (Class<?> itf : type.getInterfaces()) {
            if (interfaceName.equals(itf.getName()) || implementsNamed(itf, interfaceName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesTargets(Class<?> jobClass, List<Class<?>> targets) {
        if (jobClass == null || targets == null) {
            return false;
        }
        String jobClassName = jobClass.getName();
        for (Class<?> target : targets) {
            if (target == null) {
                continue;
            }
            if (target == jobClass || jobClassName.equals(target.getName())) {
                return true;
            }
            if (target.isAssignableFrom(jobClass) || isAssignable(jobClass, target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isShutdown(Object scheduler, QuartzApi api) {
        if (api.isShutdown == null) {
            return false;
        }
        try {
            Object value = invoke(scheduler, api.isShutdown);
            return Boolean.TRUE.equals(value);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] quartz cannot query scheduler shutdown state: " + t);
            return false;
        }
    }

    private static Object cloneTrigger(Object trigger) {
        if (trigger == null) {
            return null;
        }
        try {
            Method clone = trigger.getClass().getMethod("clone");
            clone.setAccessible(true);
            Object cloned = clone.invoke(trigger);
            return cloned != null ? cloned : trigger;
        } catch (Throwable ignored) {
            Method clone = SpringFieldSupport.findMethod(trigger.getClass(), "clone");
            if (clone != null) {
                Object cloned = SpringFieldSupport.invokeForValue(trigger, clone);
                if (cloned != null) {
                    return cloned;
                }
            }
            return trigger;
        }
    }

    private static ClassLoader resolveLoader(ConfigurableApplicationContext context,
                                             ConfigurableListableBeanFactory factory) {
        try {
            ClassLoader loader = context.getClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // 尝试 BeanFactory 类加载器
        }
        try {
            ClassLoader loader = factory.getBeanClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // 回退 TCCL
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : SpringQuartzRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            ClassLoader effective = loader != null ? loader : SpringQuartzRefresher.class.getClassLoader();
            return Class.forName(name, false, effective);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        Method method = SpringFieldSupport.findMethod(target.getClass(), name);
        if (method == null) {
            return null;
        }
        return SpringFieldSupport.invokeForValue(target, method);
    }

    private static Object invoke(Object target, Method method, Object... args) throws Exception {
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * 按实际存在的 Quartz 类型解析并缓存反射入口（Scheduler / JobDetail / Trigger 公开接口方法）。
     */
    private static final class QuartzApi {
        private final Class<?> jobDetailType;
        private final Class<?> triggerType;
        private final Method isShutdown;
        private final Method getJobGroupNames;
        private final Method getJobKeys;
        private final Method getJobDetail;
        private final Method getTriggersOfJob;
        private final Method rescheduleJob;
        private final Method jobDetailGetKey;
        private final Method jobDetailGetJobClass;
        private final Method triggerGetKey;
        private final Method triggerGetNextFireTime;
        private final Method jobGroupEquals;

        private QuartzApi(Class<?> schedulerType,
                          Class<?> jobDetailType,
                          Class<?> triggerType,
                          Class<?> jobKeyType,
                          Class<?> triggerKeyType,
                          Class<?> groupMatcherType) {
            this.jobDetailType = jobDetailType;
            this.triggerType = triggerType;
            this.isShutdown = method(schedulerType, "isShutdown");
            this.getJobGroupNames = method(schedulerType, "getJobGroupNames");
            this.getJobKeys = method(schedulerType, "getJobKeys", groupMatcherType);
            this.getJobDetail = method(schedulerType, "getJobDetail", jobKeyType);
            this.getTriggersOfJob = method(schedulerType, "getTriggersOfJob", jobKeyType);
            this.rescheduleJob = method(schedulerType, "rescheduleJob", triggerKeyType, triggerType);
            this.jobDetailGetKey = method(jobDetailType, "getKey");
            this.jobDetailGetJobClass = method(jobDetailType, "getJobClass");
            this.triggerGetKey = method(triggerType, "getKey");
            this.triggerGetNextFireTime = method(triggerType, "getNextFireTime");
            this.jobGroupEquals = method(groupMatcherType, "jobGroupEquals", String.class);
        }

        private static Method method(Class<?> type, String name, Class<?>... paramTypes) {
            if (type == null) {
                return null;
            }
            try {
                Method method = type.getMethod(name, paramTypes);
                method.setAccessible(true);
                return method;
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] quartz method " + type.getName() + "." + name + " unavailable: " + t);
                return null;
            }
        }
    }
}
