package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringScheduledRefresher} 回归测试：真实 Spring 7 上下文 + {@code @EnableScheduling}。
 *
 * <p>所有调度间隔都设得很大（>= 60s），测试只断言 {@code scheduledTasks} 注册表与任务对象状态，
 * 不依赖真实等待任务执行；上下文关闭时由 {@code ScheduledAnnotationBeanPostProcessor} 统一取消任务并关闭线程。</p>
 */
class SpringScheduledRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class BasicConfig {
        @Bean
        BeanA beanA() {
            return new BeanA();
        }

        @Bean
        BeanB beanB() {
            return new BeanB();
        }
    }

    static class BeanA {
        @Scheduled(fixedDelay = 60_000L)
        public void first() {
        }

        @Scheduled(fixedDelayString = "120000")
        public void second() {
        }
    }

    static class BeanB {
        @Scheduled(fixedDelay = 3_600_000L)
        public void tick() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class MultiConfig {
        @Bean
        MultiBean multiBean() {
            return new MultiBean();
        }
    }

    static class MultiBean {
        @Scheduled(fixedDelay = 60_000L)
        public void alpha() {
        }

        @Scheduled(fixedDelay = 120_000L)
        public void beta() {
        }

        @Scheduled(fixedDelay = 180_000L)
        @Scheduled(fixedDelay = 240_000L)
        public void repeated() {
        }

        @Schedules({@Scheduled(fixedDelay = 300_000L), @Scheduled(fixedDelay = 360_000L)})
        public void grouped() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @EnableCaching
    static class ProxyConfig {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }

        @Bean
        ProxyBean proxyBean() {
            return new ProxyBean();
        }

        @Bean
        BeanB beanB() {
            return new BeanB();
        }
    }

    static class ProxyBean {
        @Cacheable("hotreload-scheduled-test")
        public String cachedValue() {
            return "value";
        }

        @Scheduled(fixedDelay = 60_000L)
        public void tick() {
        }

        @Scheduled(fixedDelay = 120_000L)
        public void tock() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FlakyConfig {
        @Bean
        static FlakyScheduledProcessor flakyScheduledProcessor() {
            return new FlakyScheduledProcessor();
        }

        @Bean
        BeanA beanA() {
            return new BeanA();
        }

        @Bean
        BeanB beanB() {
            return new BeanB();
        }
    }

    /**
     * 模拟单个 Bean 重注册失败：context 启动时正常注册，refresh 时对指定 Bean 抛异常。
     */
    static class FlakyScheduledProcessor extends ScheduledAnnotationBeanPostProcessor {
        static volatile Object failingBean;

        @Override
        protected void processScheduled(Scheduled scheduled, Method method, Object bean) {
            if (failingBean != null && bean == failingBean) {
                throw new IllegalStateException("intentional @Scheduled registration failure for " + method.getName());
            }
            super.processScheduled(scheduled, method, bean);
        }
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void refreshOnlyCancelsAndReRegistersChangedBean() throws Exception {
        try (AnnotationConfigWebApplicationContext context = newWebContext(BasicConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object beanA = context.getBean("beanA");
            Object beanB = context.getBean("beanB");
            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);

            Set<ScheduledTask> oldTasksA = snapshot(tasks, beanA);
            Set<ScheduledTask> oldTasksB = snapshot(tasks, beanB);
            Set<ScheduledTask> oldSetB = entrySet(tasks, beanB);
            assertEquals(2, oldTasksA.size());
            assertEquals(1, oldTasksB.size());
            assertScheduled(oldTasksA);
            assertScheduled(oldTasksB);
            assertEquals(Set.of(60_000L, 120_000L), intervals(oldTasksA));
            assertEquals(Set.of(3_600_000L), intervals(oldTasksB));
            assertEquals(Set.of("first", "second"), methodNames(oldTasksA));
            assertSame(beanA, runnableOf(oldTasksA.iterator().next()).getTarget());
            assertSame(beanB, runnableOf(oldTasksB.iterator().next()).getTarget());

            SpringScheduledRefresher.refreshForClasses(List.of(BeanA.class));

            Map<Object, Set<ScheduledTask>> refreshed = tasksByBean(processor);
            Set<ScheduledTask> newTasksA = snapshot(refreshed, beanA);
            assertEquals(2, newTasksA.size());
            assertTrue(Collections.disjoint(oldTasksA, newTasksA), "old BeanA tasks should be replaced");
            assertCancelled(oldTasksA);
            assertScheduled(newTasksA);
            assertEquals(Set.of(60_000L, 120_000L), intervals(newTasksA));
            assertEquals(Set.of("first", "second"), methodNames(newTasksA));
            for (ScheduledTask task : newTasksA) {
                assertSame(beanA, runnableOf(task).getTarget());
            }

            // BeanB 的 Set 对象、任务对象 identity 均不变，且未取消
            assertSame(oldSetB, entrySet(refreshed, beanB));
            Set<ScheduledTask> tasksBAfter = snapshot(refreshed, beanB);
            assertEquals(1, tasksBAfter.size());
            assertSame(oldTasksB.iterator().next(), tasksBAfter.iterator().next());
            assertScheduled(tasksBAfter);
            assertEquals(Set.of(3_600_000L), intervals(tasksBAfter));
            assertSame(beanB, runnableOf(tasksBAfter.iterator().next()).getTarget());
        }
    }

    @Test
    void reRegistersMultipleScheduledAndRepeatableAnnotations() throws Exception {
        try (AnnotationConfigWebApplicationContext context = newWebContext(MultiConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object multiBean = context.getBean("multiBean");
            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);

            Set<ScheduledTask> oldTasks = snapshot(tasks, multiBean);
            assertEquals(6, oldTasks.size());
            assertEquals(Set.of(60_000L, 120_000L, 180_000L, 240_000L, 300_000L, 360_000L), intervals(oldTasks));
            Map<String, Integer> expectedMethodCounts = Map.of(
                    "alpha", 1, "beta", 1, "repeated", 2, "grouped", 2);
            assertEquals(expectedMethodCounts, methodCounts(oldTasks));
            assertScheduled(oldTasks);

            SpringScheduledRefresher.refreshForClasses(List.of(MultiBean.class));

            Set<ScheduledTask> newTasks = snapshot(tasksByBean(processor), multiBean);
            assertEquals(6, newTasks.size());
            assertTrue(Collections.disjoint(oldTasks, newTasks), "old tasks should be replaced");
            assertCancelled(oldTasks);
            assertScheduled(newTasks);
            assertEquals(intervals(oldTasks), intervals(newTasks));
            assertEquals(expectedMethodCounts, methodCounts(newTasks));
            for (ScheduledTask task : newTasks) {
                assertSame(multiBean, runnableOf(task).getTarget());
            }
        }
    }

    @Test
    void reRegistersAllBeansOfSameRedefinedClass() throws Exception {
        try (AnnotationConfigWebApplicationContext context = newWebContext(TwoBeansConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object first = context.getBean("firstBeanA");
            Object second = context.getBean("secondBeanA");
            assertNotSame(first, second);
            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);
            Set<ScheduledTask> oldFirst = snapshot(tasks, first);
            Set<ScheduledTask> oldSecond = snapshot(tasks, second);
            assertEquals(2, oldFirst.size());
            assertEquals(2, oldSecond.size());

            SpringScheduledRefresher.refreshForClasses(List.of(BeanA.class));

            Set<ScheduledTask> newFirst = snapshot(tasksByBean(processor), first);
            Set<ScheduledTask> newSecond = snapshot(tasksByBean(processor), second);
            assertEquals(2, newFirst.size());
            assertEquals(2, newSecond.size());
            assertTrue(Collections.disjoint(oldFirst, newFirst));
            assertTrue(Collections.disjoint(oldSecond, newSecond));
            assertTrue(Collections.disjoint(newFirst, newSecond));
            assertCancelled(oldFirst);
            assertCancelled(oldSecond);
            assertScheduled(newFirst);
            assertScheduled(newSecond);
            for (ScheduledTask task : newFirst) {
                assertSame(first, runnableOf(task).getTarget());
            }
            for (ScheduledTask task : newSecond) {
                assertSame(second, runnableOf(task).getTarget());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class TwoBeansConfig {
        @Bean
        BeanA firstBeanA() {
            return new BeanA();
        }

        @Bean
        BeanA secondBeanA() {
            return new BeanA();
        }
    }

    @Test
    void reRegistersProxiedBeanAndKeepsOtherBeanTasks() throws Exception {
        try (AnnotationConfigWebApplicationContext context = newWebContext(ProxyConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object proxyBean = context.getBean("proxyBean");
            Object beanB = context.getBean("beanB");
            assertTrue(AopUtils.isAopProxy(proxyBean), "expected proxy for @Cacheable bean");
            assertEquals(ProxyBean.class, AopProxyUtils.ultimateTargetClass(proxyBean));
            assertNotSame(ProxyBean.class, proxyBean.getClass());

            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);
            Set<ScheduledTask> oldProxyTasks = snapshot(tasks, proxyBean);
            Set<ScheduledTask> oldBeanBTasks = snapshot(tasks, beanB);
            assertEquals(2, oldProxyTasks.size());
            assertEquals(1, oldBeanBTasks.size());
            assertScheduled(oldProxyTasks);
            assertScheduled(oldBeanBTasks);
            for (ScheduledTask task : oldProxyTasks) {
                assertSame(proxyBean, runnableOf(task).getTarget());
            }

            SpringScheduledRefresher.refreshForClasses(List.of(ProxyBean.class));

            Set<ScheduledTask> newProxyTasks = snapshot(tasksByBean(processor), proxyBean);
            assertEquals(2, newProxyTasks.size());
            assertTrue(Collections.disjoint(oldProxyTasks, newProxyTasks));
            assertCancelled(oldProxyTasks);
            assertScheduled(newProxyTasks);
            assertEquals(Set.of(60_000L, 120_000L), intervals(newProxyTasks));
            assertEquals(Set.of("tick", "tock"), methodNames(newProxyTasks));
            for (ScheduledTask task : newProxyTasks) {
                Object target = runnableOf(task).getTarget();
                assertSame(proxyBean, target);
                assertTrue(AopUtils.isAopProxy(target));
            }

            Set<ScheduledTask> beanBTasksAfter = snapshot(tasksByBean(processor), beanB);
            assertEquals(1, beanBTasksAfter.size());
            assertSame(oldBeanBTasks.iterator().next(), beanBTasksAfter.iterator().next());
            assertScheduled(beanBTasksAfter);
        }
    }

    @Test
    void isolatesSingleBeanRegistrationFailure() throws Exception {
        FlakyScheduledProcessor.failingBean = null;
        try (AnnotationConfigWebApplicationContext context = newWebContext(FlakyConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object beanA = context.getBean("beanA");
            Object beanB = context.getBean("beanB");
            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);
            Set<ScheduledTask> oldTasksA = snapshot(tasks, beanA);
            Set<ScheduledTask> oldTasksB = snapshot(tasks, beanB);
            assertEquals(2, oldTasksA.size());
            assertEquals(1, oldTasksB.size());
            assertScheduled(oldTasksA);
            assertScheduled(oldTasksB);

            FlakyScheduledProcessor.failingBean = beanA;
            assertDoesNotThrow(() ->
                    SpringScheduledRefresher.refreshForClasses(List.of(BeanA.class, BeanB.class)));

            Map<Object, Set<ScheduledTask>> refreshed = tasksByBean(processor);
            // BeanA：旧任务已取消，重注册失败，没有新任务残留
            assertCancelled(oldTasksA);
            assertTrue(snapshot(refreshed, beanA).isEmpty());
            // BeanB：仍按正常流程重注册成功
            assertTrue(Collections.disjoint(oldTasksB, snapshot(refreshed, beanB)));
            assertCancelled(oldTasksB);
            Set<ScheduledTask> newTasksB = snapshot(refreshed, beanB);
            assertEquals(1, newTasksB.size());
            assertScheduled(newTasksB);
            assertEquals(Set.of(3_600_000L), intervals(newTasksB));
            assertEquals(Set.of("tick"), methodNames(newTasksB));
            assertSame(beanB, runnableOf(newTasksB.iterator().next()).getTarget());
            assertTrue(context.isActive());
        } finally {
            FlakyScheduledProcessor.failingBean = null;
        }
    }

    @Test
    void unknownOrEmptyClassesDoNotAffectExistingTasks() throws Exception {
        try (AnnotationConfigWebApplicationContext context = newWebContext(BasicConfig.class)) {
            ScheduledAnnotationBeanPostProcessor processor =
                    context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            Object beanA = context.getBean("beanA");
            Object beanB = context.getBean("beanB");
            Map<Object, Set<ScheduledTask>> tasks = tasksByBean(processor);
            Set<ScheduledTask> oldTasksA = snapshot(tasks, beanA);
            Set<ScheduledTask> oldTasksB = snapshot(tasks, beanB);
            Set<ScheduledTask> oldSetA = entrySet(tasks, beanA);
            Set<ScheduledTask> oldSetB = entrySet(tasks, beanB);

            assertDoesNotThrow(() -> SpringScheduledRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringScheduledRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringScheduledRefresher.refreshForClasses(List.of(String.class, Map.class)));

            Map<Object, Set<ScheduledTask>> after = tasksByBean(processor);
            assertSame(oldSetA, entrySet(after, beanA));
            assertSame(oldSetB, entrySet(after, beanB));
            assertEquals(oldTasksA, snapshot(after, beanA));
            assertEquals(oldTasksB, snapshot(after, beanB));
            assertScheduled(oldTasksA);
            assertScheduled(oldTasksB);
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static AnnotationConfigWebApplicationContext newWebContext(Class<?>... configClasses) {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(configClasses);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Set<ScheduledTask>> tasksByBean(ScheduledAnnotationBeanPostProcessor processor)
            throws Exception {
        Field field = ScheduledAnnotationBeanPostProcessor.class.getDeclaredField("scheduledTasks");
        field.setAccessible(true);
        return (Map<Object, Set<ScheduledTask>>) field.get(processor);
    }

    private static Set<ScheduledTask> entrySet(Map<Object, Set<ScheduledTask>> map, Object bean) {
        synchronized (map) {
            for (Map.Entry<Object, Set<ScheduledTask>> entry : map.entrySet()) {
                if (entry.getKey() == bean) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private static Set<ScheduledTask> snapshot(Map<Object, Set<ScheduledTask>> map, Object bean) {
        Set<ScheduledTask> tasks = entrySet(map, bean);
        return tasks == null ? Set.of() : new LinkedHashSet<>(tasks);
    }

    private static ScheduledFuture<?> futureOf(ScheduledTask task) throws Exception {
        Field field = ScheduledTask.class.getDeclaredField("future");
        field.setAccessible(true);
        return (ScheduledFuture<?>) field.get(task);
    }

    private static ScheduledMethodRunnable runnableOf(ScheduledTask task) {
        Task scheduled = task.getTask();
        Object runnable = unwrapRunnable(scheduled == null ? null : scheduled.getRunnable());
        assertTrue(runnable instanceof ScheduledMethodRunnable, "unexpected runnable: " + runnable);
        return (ScheduledMethodRunnable) runnable;
    }

    /**
     * Spring 7 的 {@code Task} 会用私有 {@code OutcomeTrackingRunnable} 包装真实 Runnable，这里逐层解包。
     */
    private static Object unwrapRunnable(Object runnable) {
        Object current = runnable;
        for (int depth = 0; depth < 4 && current != null && !(current instanceof ScheduledMethodRunnable); depth++) {
            try {
                Field field = current.getClass().getDeclaredField("runnable");
                field.setAccessible(true);
                Object nested = field.get(current);
                if (nested == null || nested == current) {
                    break;
                }
                current = nested;
            } catch (Throwable ignored) {
                break;
            }
        }
        return current;
    }

    private static Set<Long> intervals(Collection<ScheduledTask> tasks) {
        Set<Long> result = new LinkedHashSet<>();
        for (ScheduledTask task : tasks) {
            Task scheduled = task.getTask();
            assertTrue(scheduled instanceof FixedDelayTask, "expected fixed-delay task but was " + scheduled);
            result.add(((FixedDelayTask) scheduled).getIntervalDuration().toMillis());
        }
        return result;
    }

    private static Set<String> methodNames(Collection<ScheduledTask> tasks) {
        Set<String> names = new LinkedHashSet<>();
        for (ScheduledTask task : tasks) {
            names.add(runnableOf(task).getMethod().getName());
        }
        return names;
    }

    private static Map<String, Integer> methodCounts(Collection<ScheduledTask> tasks) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ScheduledTask task : tasks) {
            String name = runnableOf(task).getMethod().getName();
            counts.merge(name, 1, Integer::sum);
        }
        return counts;
    }

    private static void assertScheduled(Collection<ScheduledTask> tasks) throws Exception {
        for (ScheduledTask task : tasks) {
            ScheduledFuture<?> future = futureOf(task);
            assertNotNull(future, "task was not scheduled: " + task);
            assertFalse(future.isCancelled(), "task unexpectedly cancelled: " + task);
        }
    }

    private static void assertCancelled(Collection<ScheduledTask> tasks) throws Exception {
        for (ScheduledTask task : tasks) {
            ScheduledFuture<?> future = futureOf(task);
            assertNotNull(future, "task was not scheduled: " + task);
            assertTrue(future.isCancelled(), "task was not cancelled: " + task);
        }
    }
}
