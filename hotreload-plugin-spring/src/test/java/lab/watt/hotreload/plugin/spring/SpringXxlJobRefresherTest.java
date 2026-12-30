package lab.watt.hotreload.plugin.spring;

import com.xxl.job.core.biz.model.ReturnT;
import com.xxl.job.core.executor.JobHandlerRepository;
import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import com.xxl.job.core.handler.IJobHandler;
import com.xxl.job.core.handler.annotation.XxlJob;
import com.xxl.job.core.handler.impl.MethodJobHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringXxlJobRefresher} 回归测试：使用与 xxl-job-core 2.3/2.4 同包名/同签名的测试桩，
 * 配合真实 Spring 上下文验证「重定义类 → 旧 handler 移除 → 按新注解注册」的完整反射链路。
 */
class SpringXxlJobRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    static class JobService {
        @XxlJob("alpha")
        public ReturnT<String> alpha(String param) {
            return ReturnT.SUCCESS("alpha:" + param);
        }

        @XxlJob(value = "beta", init = "init", destroy = "destroy")
        public ReturnT<String> beta(String param) {
            return ReturnT.SUCCESS("beta:" + param);
        }

        public void init() {
        }

        public void destroy() {
        }
    }

    static class OtherJob {
        @XxlJob("other")
        public ReturnT<String> other(String param) {
            return ReturnT.SUCCESS("other:" + param);
        }
    }

    static class FailingJobService {
        @XxlJob("bad")
        public ReturnT<String> bad(String param) {
            return ReturnT.SUCCESS("bad:" + param);
        }

        @XxlJob("good")
        public ReturnT<String> good(String param) {
            return ReturnT.SUCCESS("good:" + param);
        }
    }

    static class NoJobClass {
        public ReturnT<String> plain(String param) {
            return ReturnT.SUCCESS("plain:" + param);
        }
    }

    static class OtherUnannotatedClass {
        public String value() {
            return "none";
        }
    }

    static class UnregisteredJobService {
        @XxlJob("unregistered")
        public ReturnT<String> run(String param) {
            return ReturnT.SUCCESS("fallback:" + param);
        }
    }

    static class StaticJobService {
        @XxlJob("staticJob")
        public static ReturnT<String> runStatic(String param) {
            return ReturnT.SUCCESS("static:" + param);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class JobConfig {
        @Bean
        JobService jobService() {
            return new JobService();
        }

        @Bean
        OtherJob otherJob() {
            return new OtherJob();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FailingJobConfig {
        @Bean
        FailingJobService failingJobService() {
            return new FailingJobService();
        }

        @Bean
        JobService jobService() {
            return new JobService();
        }

        @Bean
        OtherJob otherJob() {
            return new OtherJob();
        }
    }

    @BeforeEach
    void resetRegistry() {
        JobHandlerRepository.clearForTest();
    }

    @AfterEach
    void clearRegistry() {
        JobHandlerRepository.clearForTest();
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void registersHandlersForRedefinedClassAndKeepsOtherHandlers() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JobConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object jobBean = context.getBean("jobService");
            Object otherBean = context.getBean("otherJob");
            IJobHandler otherHandler = new MethodJobHandler(otherBean,
                    OtherJob.class.getDeclaredMethod("other", String.class));
            JobHandlerRepository.registJobHandler("other", otherHandler);

            SpringXxlJobRefresher.refreshForClasses(List.of(JobService.class));

            Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
            assertEquals(Set.of("alpha", "beta", "other"), handlers.keySet());
            IJobHandler alpha = handlers.get("alpha");
            IJobHandler beta = handlers.get("beta");
            assertNotNull(alpha);
            assertNotNull(beta);
            assertTrue(alpha instanceof MethodJobHandler);
            assertSame(otherHandler, handlers.get("other"));
            assertNotSame(otherHandler, alpha);
            assertSame(jobBean, SpringFieldSupport.readField(alpha, "target"));
            assertSame(jobBean, SpringFieldSupport.readField(beta, "target"));
            assertEquals(JobService.class.getDeclaredMethod("alpha", String.class),
                    SpringFieldSupport.readField(alpha, "method"));
            assertEquals(JobService.class.getDeclaredMethod("init"),
                    SpringFieldSupport.readField(beta, "initMethod"));
            assertEquals(JobService.class.getDeclaredMethod("destroy"),
                    SpringFieldSupport.readField(beta, "destroyMethod"));
            assertEquals("alpha:hello", alpha.execute("hello").getContent());
            assertEquals("beta:world", beta.execute("world").getContent());
        }
    }

    @Test
    void renameRemovesOldNameAndRegistersNewName() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JobConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object jobBean = context.getBean("jobService");
            Object otherBean = context.getBean("otherJob");
            IJobHandler oldAlpha = new MethodJobHandler(jobBean,
                    JobService.class.getDeclaredMethod("alpha", String.class));
            IJobHandler otherHandler = new MethodJobHandler(otherBean,
                    OtherJob.class.getDeclaredMethod("other", String.class));
            JobHandlerRepository.registJobHandler("oldAlpha", oldAlpha);
            JobHandlerRepository.registJobHandler("other", otherHandler);

            SpringXxlJobRefresher.refreshForClasses(List.of(JobService.class));

            Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
            assertFalse(handlers.containsKey("oldAlpha"));
            assertEquals(Set.of("alpha", "beta", "other"), handlers.keySet());
            assertSame(otherHandler, handlers.get("other"));
            assertSame(jobBean, SpringFieldSupport.readField(handlers.get("alpha"), "target"));
            assertSame(jobBean, SpringFieldSupport.readField(handlers.get("beta"), "target"));
            assertEquals("alpha:x", handlers.get("alpha").execute("x").getContent());
        }
    }

    @Test
    void classWithoutXxlJobMethodsClearsOldHandlersOnly() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JobConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object otherBean = context.getBean("otherJob");
            IJobHandler otherHandler = new MethodJobHandler(otherBean,
                    OtherJob.class.getDeclaredMethod("other", String.class));
            IJobHandler stale = new MethodJobHandler(new NoJobClass(),
                    NoJobClass.class.getDeclaredMethod("plain", String.class));
            JobHandlerRepository.registJobHandler("other", otherHandler);
            JobHandlerRepository.registJobHandler("stale", stale);

            SpringXxlJobRefresher.refreshForClasses(List.of(NoJobClass.class));

            Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
            assertFalse(handlers.containsKey("stale"));
            assertEquals(Set.of("other"), handlers.keySet());
            assertSame(otherHandler, handlers.get("other"));

            // 没有任何 @XxlJob 与旧 handler 的类：no-op
            SpringXxlJobRefresher.refreshForClasses(List.of(OtherUnannotatedClass.class));
            assertEquals(Set.of("other"), JobHandlerRepository.snapshotForTest().keySet());
        }
    }

    @Test
    void classWithoutXxlJobOrEmptyInputIsNoOp() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JobConfig.class)) {
            SpringContextRegistry.registerContext(context);

            assertDoesNotThrow(() -> SpringXxlJobRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringXxlJobRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringXxlJobRefresher.refreshForClasses(List.of(NoJobClass.class, String.class)));

            assertTrue(JobHandlerRepository.snapshotForTest().isEmpty());
            assertNotNull(context.getBean(JobService.class));
        }
    }

    @Test
    void isolatesSingleMethodRegistrationFailure() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(FailingJobConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object otherBean = context.getBean("otherJob");
            IJobHandler otherHandler = new MethodJobHandler(otherBean,
                    OtherJob.class.getDeclaredMethod("other", String.class));
            JobHandlerRepository.registJobHandler("other", otherHandler);
            JobHandlerRepository.failOnRegister("bad");

            assertDoesNotThrow(() -> SpringXxlJobRefresher.refreshForClasses(
                    List.of(FailingJobService.class, JobService.class)));

            Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
            assertFalse(handlers.containsKey("bad"));
            assertTrue(handlers.containsKey("good"));
            assertTrue(handlers.containsKey("alpha"));
            assertTrue(handlers.containsKey("beta"));
            assertSame(otherHandler, handlers.get("other"));

            Object failingBean = context.getBean("failingJobService");
            assertSame(failingBean, SpringFieldSupport.readField(handlers.get("good"), "target"));
            assertEquals("good:x", handlers.get("good").execute("x").getContent());
            Object jobBean = context.getBean("jobService");
            assertSame(jobBean, SpringFieldSupport.readField(handlers.get("alpha"), "target"));
            assertTrue(context.isActive());
        }
    }

    @Test
    void prefersXxlJobSpringExecutorApplicationContextForBeanLookup() throws Exception {
        try (GenericApplicationContext holderContext = new GenericApplicationContext();
             AnnotationConfigApplicationContext jobContext =
                     new AnnotationConfigApplicationContext(JobConfig.class)) {
            XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
            executor.setApplicationContext(jobContext);
            holderContext.getBeanFactory().registerSingleton("xxlJobSpringExecutor", executor);
            holderContext.refresh();
            SpringContextRegistry.registerContext(holderContext);
            // jobContext 故意不注册到 SpringContextRegistry，只能通过 XxlJobSpringExecutor 的 applicationContext 找到
            Object jobBean = jobContext.getBean("jobService");

            SpringXxlJobRefresher.refreshForClasses(List.of(JobService.class));

            Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
            assertEquals(Set.of("alpha", "beta"), handlers.keySet());
            assertSame(jobBean, SpringFieldSupport.readField(handlers.get("alpha"), "target"));
            assertSame(jobBean, SpringFieldSupport.readField(handlers.get("beta"), "target"));
            assertEquals("alpha:ctx", handlers.get("alpha").execute("ctx").getContent());
        }
    }

    @Test
    void fallsBackToNewInstanceWhenNoSpringBeanAvailable() throws Exception {
        SpringXxlJobRefresher.refreshForClasses(
                List.of(UnregisteredJobService.class, StaticJobService.class));

        Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
        assertEquals(Set.of("unregistered", "staticJob"), handlers.keySet());
        assertNotNull(SpringFieldSupport.readField(handlers.get("unregistered"), "target"));
        assertEquals("fallback:p", handlers.get("unregistered").execute("p").getContent());
        assertEquals("static:p", handlers.get("staticJob").execute("p").getContent());
    }

    @Test
    void skipsSafelyWhenXxlJobClassesAreNotLoadable() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(JobConfig.class)) {
            SpringContextRegistry.registerContext(context);
            IJobHandler existing = new MethodJobHandler(context.getBean("otherJob"),
                    OtherJob.class.getDeclaredMethod("other", String.class));
            JobHandlerRepository.registJobHandler("other", existing);

            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringXxlJobRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("com.xxl.job.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() -> SpringXxlJobRefresher.refreshForClasses(List.of(JobService.class)));

                Map<String, IJobHandler> handlers = JobHandlerRepository.snapshotForTest();
                assertEquals(Set.of("other"), handlers.keySet());
                assertSame(existing, handlers.get("other"));
            } finally {
                context.setClassLoader(original);
            }
        }
    }
}
