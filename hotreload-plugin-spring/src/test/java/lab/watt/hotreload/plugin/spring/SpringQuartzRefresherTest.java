package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.JobDetailImpl;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.scheduling.quartz.SchedulerFactoryBean;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringQuartzRefresher} 回归测试：使用真实 Quartz 2.3.2（RAMJobStore）验证
 * 「重定义类 → 找到 Scheduler 中匹配 Job → rescheduleJob 更新触发器 → 任务仍可正常运行」，
 * 以及无关类、空输入、缺少 Scheduler Bean、Quartz 类缺失、JobDetail Bean 变更、SchedulerFactoryBean
 * 暴露 Scheduler 等路径的安全性与幂等性。
 */
class SpringQuartzRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    public static class CountingJob implements Job {
        static final AtomicInteger RUNS = new AtomicInteger();

        @Override
        public void execute(JobExecutionContext context) {
            RUNS.incrementAndGet();
        }
    }

    public static class OtherJob implements Job {
        static final AtomicInteger RUNS = new AtomicInteger();

        @Override
        public void execute(JobExecutionContext context) {
            RUNS.incrementAndGet();
        }
    }

    /** 未注册到 Scheduler 的 Job 实现，用于验证重定义后不会误触发其它任务的重新调度。 */
    public static class UnscheduledJob implements Job {
        @Override
        public void execute(JobExecutionContext context) {
        }
    }

    /** 用于验证「重定义类本身是 Spring JobDetail Bean」的路径。 */
    public static class CustomJobDetail extends JobDetailImpl {
        private static final long serialVersionUID = 1L;

        public CustomJobDetail() {
            super("countingJob", "test", CountingJob.class);
        }
    }

    private Scheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        CountingJob.RUNS.set(0);
        OtherJob.RUNS.set(0);
        scheduler = createScheduler("hotreload-quartz-test-" + System.nanoTime());
        scheduleCountingJob(scheduler);
        scheduleOtherJob(scheduler);
        scheduler.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (scheduler != null) {
            try {
                scheduler.shutdown(false);
            } catch (Throwable ignored) {
                // 已关闭或未启动
            }
        }
    }

    private static Properties quartzProperties(String instanceName) {
        Properties props = new Properties();
        props.setProperty("org.quartz.scheduler.instanceName", instanceName);
        props.setProperty("org.quartz.scheduler.instanceId", "AUTO");
        props.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");
        props.setProperty("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool");
        props.setProperty("org.quartz.threadPool.threadCount", "1");
        props.setProperty("org.quartz.threadPool.makeThreadsDaemons", "true");
        props.setProperty("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");
        return props;
    }

    private static Scheduler createScheduler(String instanceName) throws Exception {
        return new StdSchedulerFactory(quartzProperties(instanceName)).getScheduler();
    }

    private static void scheduleCountingJob(Scheduler target) throws Exception {
        JobDetail detail = JobBuilder.newJob(CountingJob.class)
                .withIdentity("countingJob", "test")
                .build();
        Trigger trigger = futureTrigger("countingTrigger", "test", detail);
        target.scheduleJob(detail, trigger);
    }

    private static void scheduleOtherJob(Scheduler target) throws Exception {
        JobDetail detail = JobBuilder.newJob(OtherJob.class)
                .withIdentity("otherJob", "test")
                .build();
        Trigger trigger = futureTrigger("otherTrigger", "test", detail);
        target.scheduleJob(detail, trigger);
    }

    private static Trigger futureTrigger(String name, String group, JobDetail detail) {
        return TriggerBuilder.newTrigger()
                .withIdentity(name, group)
                .forJob(detail.getKey())
                .startAt(new Date(System.currentTimeMillis() + 3_600_000L))
                .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                        .withIntervalInHours(1)
                        .repeatForever())
                .build();
    }

    private static GenericApplicationContext contextWithScheduler(Scheduler schedulerBean) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("scheduler", Scheduler.class, () -> schedulerBean);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    private static Scheduler countingProxy(Scheduler delegate,
                                           AtomicInteger rescheduleCalls,
                                           List<TriggerKey> rescheduledKeys) {
        return (Scheduler) Proxy.newProxyInstance(
                Scheduler.class.getClassLoader(),
                new Class<?>[]{Scheduler.class},
                (proxy, method, args) -> {
                    if ("rescheduleJob".equals(method.getName()) && args != null && args.length == 2
                            && args[0] instanceof TriggerKey) {
                        rescheduleCalls.incrementAndGet();
                        if (rescheduledKeys != null) {
                            rescheduledKeys.add((TriggerKey) args[0]);
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static void awaitRuns(AtomicInteger counter, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (counter.get() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void reschedulesTriggersOfRedefinedJobClassAndKeepsJobRunnable() throws Exception {
        try (GenericApplicationContext context = contextWithScheduler(scheduler)) {
            SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class));

            JobKey jobKey = new JobKey("countingJob", "test");
            TriggerKey triggerKey = new TriggerKey("countingTrigger", "test");
            assertTrue(scheduler.checkExists(jobKey));
            assertTrue(scheduler.checkExists(triggerKey));
            Trigger trigger = scheduler.getTrigger(triggerKey);
            assertNotNull(trigger);
            assertNotNull(trigger.getNextFireTime());
            assertTrue(trigger.getNextFireTime().after(new Date()));
            assertEquals(1, scheduler.getTriggersOfJob(jobKey).size());
            assertEquals(2, scheduler.getJobKeys(GroupMatcher.jobGroupEquals("test")).size());

            scheduler.triggerJob(jobKey);
            awaitRuns(CountingJob.RUNS, 1);
            assertEquals(1, CountingJob.RUNS.get());
            assertEquals(0, OtherJob.RUNS.get());
            assertTrue(context.isActive());
        }
    }

    @Test
    void reschedulesOnlyMatchingJob() throws Exception {
        AtomicInteger rescheduleCalls = new AtomicInteger();
        List<TriggerKey> rescheduledKeys = new ArrayList<>();
        try (GenericApplicationContext context =
                     contextWithScheduler(countingProxy(scheduler, rescheduleCalls, rescheduledKeys))) {
            SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class));

            assertEquals(1, rescheduleCalls.get());
            assertEquals(List.of(new TriggerKey("countingTrigger", "test")), rescheduledKeys);

            // 未调度到 Scheduler 的 Job 类：不应触发任何 reschedule
            SpringQuartzRefresher.refreshForClasses(List.of(UnscheduledJob.class));
            assertEquals(1, rescheduleCalls.get());

            // 调度了 OtherJob 的 Scheduler：只重新调度 otherTrigger
            SpringQuartzRefresher.refreshForClasses(List.of(OtherJob.class));
            assertEquals(2, rescheduleCalls.get());
            assertEquals(new TriggerKey("otherTrigger", "test"),
                    rescheduledKeys.get(rescheduledKeys.size() - 1));
            assertEquals(1, scheduler.getTriggersOfJob(new JobKey("countingJob", "test")).size());
            assertEquals(1, scheduler.getTriggersOfJob(new JobKey("otherJob", "test")).size());
        }
    }

    @Test
    void repeatedCallsAreIdempotent() throws Exception {
        AtomicInteger rescheduleCalls = new AtomicInteger();
        try (GenericApplicationContext context =
                     contextWithScheduler(countingProxy(scheduler, rescheduleCalls, null))) {
            SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class));
            SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class));

            assertEquals(2, rescheduleCalls.get());
            assertEquals(1, scheduler.getTriggersOfJob(new JobKey("countingJob", "test")).size());
            assertEquals(2, scheduler.getJobKeys(GroupMatcher.jobGroupEquals("test")).size());
            Trigger trigger = scheduler.getTrigger(new TriggerKey("countingTrigger", "test"));
            assertNotNull(trigger);
            assertNotNull(trigger.getNextFireTime());

            scheduler.triggerJob(new JobKey("countingJob", "test"));
            awaitRuns(CountingJob.RUNS, 1);
            assertEquals(1, CountingJob.RUNS.get());
        }
    }

    @Test
    void unrelatedOrEmptyInputAndMissingSchedulerAreSafe() throws Exception {
        AtomicInteger rescheduleCalls = new AtomicInteger();
        try (GenericApplicationContext context =
                     contextWithScheduler(countingProxy(scheduler, rescheduleCalls, null))) {
            assertDoesNotThrow(() -> SpringQuartzRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringQuartzRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringQuartzRefresher.refreshForClasses(List.of(String.class)));
            assertEquals(0, rescheduleCalls.get());
        }
        try (GenericApplicationContext withoutScheduler = new GenericApplicationContext()) {
            withoutScheduler.refresh();
            SpringContextRegistry.registerContext(withoutScheduler);
            assertDoesNotThrow(() -> SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class)));
            assertTrue(withoutScheduler.isActive());
        }
    }

    @Test
    void skipsSafelyWhenQuartzClassesAreNotLoadable() throws Exception {
        AtomicInteger rescheduleCalls = new AtomicInteger();
        Scheduler proxy = countingProxy(scheduler, rescheduleCalls, null);
        try (GenericApplicationContext context = contextWithScheduler(proxy)) {
            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringQuartzRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("org.quartz.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() -> SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class)));
                assertEquals(0, rescheduleCalls.get());
                assertTrue(scheduler.checkExists(new TriggerKey("countingTrigger", "test")));
            } finally {
                context.setClassLoader(original);
            }
        }
    }

    @Test
    void reschedulesTriggersWhenRedefinedClassIsJobDetailBean() throws Exception {
        AtomicInteger rescheduleCalls = new AtomicInteger();
        List<TriggerKey> rescheduledKeys = new ArrayList<>();
        Scheduler proxy = countingProxy(scheduler, rescheduleCalls, rescheduledKeys);
        GenericApplicationContext context = new GenericApplicationContext();
        try {
            context.registerBean("scheduler", Scheduler.class, () -> proxy);
            context.registerBean("customJobDetail", CustomJobDetail.class, CustomJobDetail::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            SpringQuartzRefresher.refreshForClasses(List.of(CustomJobDetail.class));

            assertEquals(1, rescheduleCalls.get());
            assertEquals(List.of(new TriggerKey("countingTrigger", "test")), rescheduledKeys);
            assertEquals(1, scheduler.getTriggersOfJob(new JobKey("countingJob", "test")).size());
        } finally {
            context.close();
        }
    }

    /**
     * 回归：Spring 的 {@code SchedulerFactoryBean} 作为 FactoryBean 暴露 Scheduler 时也能找到并重新调度。
     */
    @Test
    void resolvesSchedulerFromSchedulerFactoryBean() throws Exception {
        String instanceName = "hotreload-sfb-test-" + System.nanoTime();
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("schedulerFactoryBean", SchedulerFactoryBean.class, () -> {
                SchedulerFactoryBean bean = new SchedulerFactoryBean();
                bean.setSchedulerName(instanceName);
                bean.setQuartzProperties(quartzProperties(instanceName));
                bean.setAutoStartup(true);
                bean.setWaitForJobsToCompleteOnShutdown(false);
                bean.setOverwriteExistingJobs(true);
                return bean;
            });
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Scheduler sfbScheduler = context.getBean(Scheduler.class);
            assertNotNull(sfbScheduler);
            scheduleCountingJob(sfbScheduler);

            SpringQuartzRefresher.refreshForClasses(List.of(CountingJob.class));

            assertTrue(sfbScheduler.checkExists(new JobKey("countingJob", "test")));
            Trigger trigger = sfbScheduler.getTrigger(new TriggerKey("countingTrigger", "test"));
            assertNotNull(trigger);
            assertNotNull(trigger.getNextFireTime());
            assertEquals(1, sfbScheduler.getTriggersOfJob(new JobKey("countingJob", "test")).size());
        } finally {
            context.close();
        }
    }
}
