package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tech.powerjob.worker.PowerJobWorker;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;
import tech.powerjob.worker.core.processor.sdk.BasicProcessor;
import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.extension.processor.ProcessorDefinition;
import tech.powerjob.worker.extension.processor.ProcessorFactory;
import tech.powerjob.worker.processor.PowerJobProcessorLoader;
import tech.powerjob.worker.processor.impl.BuildInSpringMethodProcessorFactory;

import java.util.AbstractMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringPowerJobRefresher} 回归测试：使用与 PowerJob 4.x 同包名/同 API 的测试桩
 * （BasicProcessor / ProcessorLoader / PowerJobProcessorLoader / PowerJobWorker / WorkerRuntime /
 * ProcessorDefinition / ProcessorBean / ProcessorFactory / BuildInSpringMethodProcessorFactory），
 * 配合真实 Spring 上下文验证「重定义类 → 旧处理器缓存条目清理 → 下次 load 重新构建拿到刷新后的 Bean」。
 */
class SpringPowerJobRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    static class DemoProcessor implements BasicProcessor {
        static final AtomicInteger CREATED = new AtomicInteger();
        final int sequence;

        DemoProcessor() {
            sequence = CREATED.incrementAndGet();
        }

        @Override
        public ProcessResult process(TaskContext context) {
            return new ProcessResult(true, "demo-" + sequence + ":" + context.getJobParams());
        }
    }

    static class OtherProcessor implements BasicProcessor {
        static final AtomicInteger CREATED = new AtomicInteger();
        final int sequence;

        OtherProcessor() {
            sequence = CREATED.incrementAndGet();
        }

        @Override
        public ProcessResult process(TaskContext context) {
            return new ProcessResult(true, "other-" + sequence + ":" + context.getJobParams());
        }
    }

    static class PlainService {
        String hello() {
            return "plain";
        }
    }

    /** 模拟 BuiltInSpringProcessorFactory：按 processorInfo（类全名）从 Spring 上下文取处理器 Bean。 */
    static class TestSpringProcessorFactory implements ProcessorFactory {
        private final ApplicationContext applicationContext;

        TestSpringProcessorFactory(ApplicationContext applicationContext) {
            this.applicationContext = applicationContext;
        }

        @Override
        public Set<String> supportTypes() {
            return Set.of("BUILT_IN");
        }

        @Override
        public ProcessorBean build(ProcessorDefinition definition) {
            try {
                Class<?> type = Class.forName(definition.getProcessorInfo(), true,
                        applicationContext.getClassLoader());
                BasicProcessor processor = (BasicProcessor) applicationContext.getBean(type);
                return new ProcessorBean()
                        .setProcessor(processor)
                        .setClassLoader(processor.getClass().getClassLoader());
            } catch (Throwable t) {
                throw new IllegalStateException("cannot resolve processor bean: "
                        + definition.getProcessorInfo(), t);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PowerJobTestConfig {
        @Bean
        TestSpringProcessorFactory testProcessorFactory(ApplicationContext applicationContext) {
            return new TestSpringProcessorFactory(applicationContext);
        }

        @Bean
        PowerJobProcessorLoader processorLoader(TestSpringProcessorFactory testProcessorFactory) {
            return new PowerJobProcessorLoader(List.of(testProcessorFactory));
        }

        @Bean
        WorkerRuntime workerRuntime(PowerJobProcessorLoader processorLoader) {
            WorkerRuntime runtime = new WorkerRuntime();
            runtime.setProcessorLoader(processorLoader);
            return runtime;
        }

        @Bean
        PowerJobWorker powerJobWorker(WorkerRuntime workerRuntime) {
            return new PowerJobWorker(workerRuntime);
        }

        @Bean
        DemoProcessor demoProcessor() {
            return new DemoProcessor();
        }

        @Bean
        OtherProcessor otherProcessor() {
            return new OtherProcessor();
        }

        @Bean
        PlainService plainService() {
            return new PlainService();
        }
    }

    /** 异常隔离夹具：字段名与真实 def2Bean 同名，但读取即抛异常。 */
    static final class ThrowingMap extends AbstractMap<String, Object> {
        @Override
        public Set<Entry<String, Object>> entrySet() {
            throw new IllegalStateException("throwing map entrySet");
        }

        @Override
        public Set<String> keySet() {
            throw new IllegalStateException("throwing map keySet");
        }
    }

    static class FaultyProcessorLoader extends PowerJobProcessorLoader {
        @SuppressWarnings("unused")
        private final Map<String, Object> def2Bean = new ThrowingMap();

        FaultyProcessorLoader(List<ProcessorFactory> processorFactoryList) {
            super(processorFactoryList);
        }
    }

    @BeforeEach
    void clearMethodHandlerRepositoryBefore() {
        BuildInSpringMethodProcessorFactory.clearForTest();
    }

    @AfterEach
    void clearMethodHandlerRepositoryAfter() {
        BuildInSpringMethodProcessorFactory.clearForTest();
    }

    private static ProcessorDefinition definition(Class<?> processorClass) {
        return new ProcessorDefinition()
                .setProcessorType("BUILT_IN")
                .setProcessorInfo(processorClass.getName());
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void clearsCachedProcessorSoNextLoadUsesRefreshedBean() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PowerJobTestConfig.class)) {
            SpringContextRegistry.registerContext(context);
            PowerJobProcessorLoader loader = context.getBean(PowerJobProcessorLoader.class);
            DemoProcessor oldBean = context.getBean(DemoProcessor.class);
            ProcessorDefinition demoDef = definition(DemoProcessor.class);
            ProcessorDefinition otherDef = definition(OtherProcessor.class);

            ProcessorBean cachedDemo = loader.load(demoDef);
            ProcessorBean cachedOther = loader.load(otherDef);
            assertSame(oldBean, cachedDemo.getProcessor());
            assertEquals(2, loader.cachedSizeForTest());

            // 模拟类重定义后的 Spring Bean 刷新（销毁旧单例、按新类重建）
            SpringBeanRefresher.refreshBeans(context, List.of("demoProcessor"));
            DemoProcessor newBean = context.getBean(DemoProcessor.class);
            assertNotSame(oldBean, newBean);
            // 清缓存前：PowerJob 仍复用旧处理器单例
            assertSame(oldBean, loader.load(demoDef).getProcessor());

            SpringPowerJobRefresher.refreshForClasses(List.of(DemoProcessor.class));

            ProcessorBean reloadedDemo = loader.load(demoDef);
            assertNotSame(cachedDemo, reloadedDemo);
            assertSame(newBean, reloadedDemo.getProcessor());
            assertEquals("demo-" + newBean.sequence + ":p1",
                    reloadedDemo.getProcessor().process(new TaskContext().setJobParams("p1")).getMsg());
            // 其它处理器缓存保持不变
            assertSame(cachedOther, loader.load(otherDef));
            assertSame(context.getBean(OtherProcessor.class), cachedOther.getProcessor());
            assertEquals(2, loader.cachedSizeForTest());
        }
    }

    @Test
    void ignoresUnrelatedClassesAndEmptyInput() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PowerJobTestConfig.class)) {
            SpringContextRegistry.registerContext(context);
            PowerJobProcessorLoader loader = context.getBean(PowerJobProcessorLoader.class);
            ProcessorDefinition demoDef = definition(DemoProcessor.class);
            ProcessorDefinition otherDef = definition(OtherProcessor.class);
            ProcessorBean cachedDemo = loader.load(demoDef);
            ProcessorBean cachedOther = loader.load(otherDef);

            assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(Arrays.asList(null, null)));
            // 非 BasicProcessor 实现（JDK 类 / 普通 Spring Bean 类）不触碰缓存
            assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(
                    List.of(String.class, PlainService.class)));
            assertSame(cachedDemo, loader.load(demoDef));
            assertSame(cachedOther, loader.load(otherDef));
            assertEquals(2, loader.cachedSizeForTest());

            // 只清被重定义类对应的条目，其它类条目保留
            SpringPowerJobRefresher.refreshForClasses(List.of(OtherProcessor.class));
            assertSame(cachedDemo, loader.load(demoDef));
            ProcessorBean reloadedOther = loader.load(otherDef);
            assertNotSame(cachedOther, reloadedOther);
            assertSame(context.getBean(OtherProcessor.class), reloadedOther.getProcessor());
            assertEquals(2, loader.cachedSizeForTest());
            assertTrue(context.isActive());
        }
    }

    @Test
    void locatesProcessorLoaderDirectlyFromContextWithoutWorkerBean() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("testProcessorFactory", TestSpringProcessorFactory.class,
                    () -> new TestSpringProcessorFactory(context));
            context.registerBean("processorLoader", PowerJobProcessorLoader.class,
                    () -> new PowerJobProcessorLoader(
                            List.of(context.getBean(TestSpringProcessorFactory.class))));
            context.registerBean("demoProcessor", DemoProcessor.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            PowerJobProcessorLoader loader = context.getBean(PowerJobProcessorLoader.class);
            ProcessorDefinition demoDef = definition(DemoProcessor.class);
            ProcessorBean cached = loader.load(demoDef);
            DemoProcessor oldBean = context.getBean(DemoProcessor.class);
            assertSame(oldBean, cached.getProcessor());

            SpringBeanRefresher.refreshBeans(context, List.of("demoProcessor"));
            SpringPowerJobRefresher.refreshForClasses(List.of(DemoProcessor.class));

            ProcessorBean reloaded = loader.load(demoDef);
            assertNotSame(cached, reloaded);
            assertSame(context.getBean(DemoProcessor.class), reloaded.getProcessor());
            assertNotSame(oldBean, reloaded.getProcessor());
        } finally {
            context.close();
        }
    }

    @Test
    void clearsMethodHandlerRegistryForMethodProcessorDefinitions() throws Exception {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("methodProcessorFactory", BuildInSpringMethodProcessorFactory.class);
            context.registerBean("processorLoader", PowerJobProcessorLoader.class,
                    () -> new PowerJobProcessorLoader(
                            List.of(context.getBean(BuildInSpringMethodProcessorFactory.class))));
            context.refresh();
            SpringContextRegistry.registerContext(context);

            PowerJobProcessorLoader loader = context.getBean(PowerJobProcessorLoader.class);
            ProcessorDefinition methodDef = new ProcessorDefinition()
                    .setProcessorType("BUILT_IN")
                    .setProcessorInfo(DemoProcessor.class.getName() + "#runMethod");
            ProcessorBean first = loader.load(methodDef);
            assertNotNull(first.getProcessor());
            assertEquals(List.of("runMethod"), BuildInSpringMethodProcessorFactory.snapshotForTest());

            SpringPowerJobRefresher.refreshForClasses(List.of(DemoProcessor.class));

            assertEquals(0, loader.cachedSizeForTest());
            assertTrue(BuildInSpringMethodProcessorFactory.snapshotForTest().isEmpty());

            // 重新加载：方法处理器静态登记已清理，不会 naming conflicts，得到新的处理器
            ProcessorBean reloaded = assertDoesNotThrow(() -> loader.load(methodDef));
            assertNotSame(first, reloaded);
            assertEquals(List.of("runMethod"), BuildInSpringMethodProcessorFactory.snapshotForTest());
            assertEquals("method:runMethod",
                    reloaded.getProcessor().process(new TaskContext()).getMsg());
        } finally {
            context.close();
        }
    }

    @Test
    void isolatesCacheFieldFailuresAndStillClearsRealCache() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("testProcessorFactory", TestSpringProcessorFactory.class,
                    () -> new TestSpringProcessorFactory(context));
            context.registerBean("processorLoader", FaultyProcessorLoader.class,
                    () -> new FaultyProcessorLoader(
                            List.of(context.getBean(TestSpringProcessorFactory.class))));
            context.registerBean("workerRuntime", WorkerRuntime.class, () -> {
                WorkerRuntime runtime = new WorkerRuntime();
                runtime.setProcessorLoader(context.getBean(FaultyProcessorLoader.class));
                return runtime;
            });
            context.registerBean("demoProcessor", DemoProcessor.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            FaultyProcessorLoader loader = context.getBean(FaultyProcessorLoader.class);
            ProcessorDefinition demoDef = definition(DemoProcessor.class);
            ProcessorBean cached = loader.load(demoDef);
            assertSame(context.getBean(DemoProcessor.class), cached.getProcessor());

            SpringBeanRefresher.refreshBeans(context, List.of("demoProcessor"));
            assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(List.of(DemoProcessor.class)));

            ProcessorBean reloaded = loader.load(demoDef);
            assertNotSame(cached, reloaded);
            assertSame(context.getBean(DemoProcessor.class), reloaded.getProcessor());
            assertTrue(context.isActive());
        } finally {
            context.close();
        }
    }

    @Test
    void skipsSafelyWhenPowerJobClassesAreNotLoadable() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PowerJobTestConfig.class)) {
            SpringContextRegistry.registerContext(context);
            PowerJobProcessorLoader loader = context.getBean(PowerJobProcessorLoader.class);
            ProcessorDefinition demoDef = definition(DemoProcessor.class);
            DemoProcessor oldBean = context.getBean(DemoProcessor.class);
            ProcessorBean cached = loader.load(demoDef);

            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringPowerJobRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("tech.powerjob.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() -> SpringPowerJobRefresher.refreshForClasses(List.of(DemoProcessor.class)));
            } finally {
                context.setClassLoader(original);
            }

            assertSame(cached, loader.load(demoDef));
            assertSame(oldBean, cached.getProcessor());
        }
    }
}
