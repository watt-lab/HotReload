package lab.watt.hotreload.plugin.spring;

import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.ServiceBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Dubbo 服务 / 引用热刷新回归测试。
 *
 * <p>本地仓库没有 Dubbo 依赖：测试源码内提供 {@code org.apache.dubbo.config.annotation.*} 与
 * {@code org.apache.dubbo.config.spring.ServiceBean/ReferenceBean} 同名 FQCN 桩类，配合真实
 * Spring 上下文验证 {@link SpringDubboRefresher} 的反射路径：ServiceBean 先 unexport 再销毁单例重建，
 * ReferenceBean 销毁单例重建，无关 Bean 不受影响，无注解类 no-op，单 Bean 异常隔离。</p>
 */
class SpringDubboRefresherTest {

    private static final AtomicInteger DEMO_SERVICE_CREATED = new AtomicInteger();
    private static final AtomicInteger DEMO_SERVICE_BEAN_CREATED = new AtomicInteger();
    private static final AtomicInteger OTHER_SERVICE_CREATED = new AtomicInteger();
    private static final AtomicInteger OTHER_SERVICE_BEAN_CREATED = new AtomicInteger();
    private static final AtomicInteger BAD_SERVICE_CREATED = new AtomicInteger();
    private static final AtomicInteger BAD_SERVICE_BEAN_CREATED = new AtomicInteger();
    private static final AtomicInteger DEMO_REFERENCE_CREATED = new AtomicInteger();
    private static final AtomicInteger ANNOTATED_REFERENCE_CREATED = new AtomicInteger();
    private static final AtomicInteger PLAIN_BEAN_CREATED = new AtomicInteger();

    @BeforeEach
    void resetCounters() {
        DEMO_SERVICE_CREATED.set(0);
        DEMO_SERVICE_BEAN_CREATED.set(0);
        OTHER_SERVICE_CREATED.set(0);
        OTHER_SERVICE_BEAN_CREATED.set(0);
        BAD_SERVICE_CREATED.set(0);
        BAD_SERVICE_BEAN_CREATED.set(0);
        DEMO_REFERENCE_CREATED.set(0);
        ANNOTATED_REFERENCE_CREATED.set(0);
        PLAIN_BEAN_CREATED.set(0);
    }

    // ------------------------------------------------------------------
    // 测试接口 / 实现 / 配置
    // ------------------------------------------------------------------

    interface DemoService {
        String hello(String name);
    }

    interface OtherService {
        String hi(String name);
    }

    interface BadService {
        String bad();
    }

    @DubboReference(version = "2.0", timeout = 3000)
    interface AnnotatedReferenceApi {
        String call();
    }

    @DubboService(version = "1.0", timeout = 3000)
    static class DemoServiceImpl implements DemoService {
        @Override
        public String hello(String name) {
            return "hello " + name;
        }
    }

    @DubboService(version = "1.0", timeout = 3000)
    static class OtherServiceImpl implements OtherService {
        @Override
        public String hi(String name) {
            return "hi " + name;
        }
    }

    @DubboService(version = "1.0")
    static class BadServiceImpl implements BadService {
        @Override
        public String bad() {
            return "bad";
        }
    }

    static class PlainBean {
        String ping() {
            return "pong";
        }
    }

    /** 方法参数上带 @DubboReference：用于验证字段级注解引用接口的 ReferenceBean 刷新。 */
    static class ReferenceHolder {
        @DubboReference(version = "2.0", timeout = 3000)
        private DemoService demoService;

        DemoService getDemoService() {
            return demoService;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DubboTestConfig {

        @Bean
        DemoServiceImpl demoServiceImpl() {
            DEMO_SERVICE_CREATED.incrementAndGet();
            return new DemoServiceImpl();
        }

        @Bean
        ServiceBean<DemoServiceImpl> demoServiceBean(DemoServiceImpl demoServiceImpl) {
            DEMO_SERVICE_BEAN_CREATED.incrementAndGet();
            ServiceBean<DemoServiceImpl> bean = new ServiceBean<>();
            bean.setId("demoService");
            bean.setInterfaceClass(DemoService.class);
            bean.setRef(demoServiceImpl);
            return bean;
        }

        @Bean
        OtherServiceImpl otherServiceImpl() {
            OTHER_SERVICE_CREATED.incrementAndGet();
            return new OtherServiceImpl();
        }

        @Bean
        ServiceBean<OtherServiceImpl> otherServiceBean(OtherServiceImpl otherServiceImpl) {
            OTHER_SERVICE_BEAN_CREATED.incrementAndGet();
            ServiceBean<OtherServiceImpl> bean = new ServiceBean<>();
            bean.setId("otherService");
            bean.setInterfaceClass(OtherService.class);
            bean.setRef(otherServiceImpl);
            return bean;
        }

        @Bean
        BadServiceImpl badServiceImpl() {
            BAD_SERVICE_CREATED.incrementAndGet();
            return new BadServiceImpl();
        }

        @Bean
        ServiceBean<BadServiceImpl> badServiceBean(BadServiceImpl badServiceImpl) {
            BAD_SERVICE_BEAN_CREATED.incrementAndGet();
            ServiceBean<BadServiceImpl> bean = new ServiceBean<>();
            bean.setId("badService");
            bean.setInterfaceClass(BadService.class);
            bean.setRef(badServiceImpl);
            bean.setFailOnUnexport(true);
            return bean;
        }

        @Bean
        ReferenceBean<DemoService> demoReferenceBean() {
            DEMO_REFERENCE_CREATED.incrementAndGet();
            ReferenceBean<DemoService> bean = new ReferenceBean<>();
            bean.setId("demoServiceReference");
            bean.setInterfaceClass(DemoService.class);
            bean.setVersion("1.0");
            return bean;
        }

        @Bean
        ReferenceBean<AnnotatedReferenceApi> annotatedReferenceBean() {
            ANNOTATED_REFERENCE_CREATED.incrementAndGet();
            ReferenceBean<AnnotatedReferenceApi> bean = new ReferenceBean<>();
            bean.setId("annotatedReference");
            bean.setInterfaceClass(AnnotatedReferenceApi.class);
            bean.setVersion("1.0");
            return bean;
        }

        @Bean
        PlainBean plainBean() {
            PLAIN_BEAN_CREATED.incrementAndGet();
            return new PlainBean();
        }
    }

    // ------------------------------------------------------------------
    // ServiceBean 刷新
    // ------------------------------------------------------------------

    @Test
    void dubboServiceRefreshUnexportsAndRebuildsOnlyMatchingServiceBean() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            ServiceBean<?> oldDemo = context.getBean("demoServiceBean", ServiceBean.class);
            ServiceBean<?> oldOther = context.getBean("otherServiceBean", ServiceBean.class);
            ReferenceBean<?> oldReference = context.getBean("demoReferenceBean", ReferenceBean.class);
            PlainBean oldPlain = context.getBean(PlainBean.class);
            int serviceCreatedBefore = DEMO_SERVICE_CREATED.get();

            SpringDubboRefresher.refreshForClasses(List.of(DemoServiceImpl.class));

            // 旧的 ServiceBean 被 unexport
            assertEquals(1, oldDemo.getUnexportCount(), "old ServiceBean must be unexported once");
            assertFalse(oldDemo.isExported(), "old ServiceBean must be unexported");

            // ServiceBean 单例被销毁并按新配置重建（实例变化）
            ServiceBean<?> newDemo = context.getBean("demoServiceBean", ServiceBean.class);
            assertNotNull(newDemo);
            assertNotSame(oldDemo, newDemo, "ServiceBean must be rebuilt as a new instance");
            assertEquals(DEMO_SERVICE_BEAN_CREATED.get(), 2, "ServiceBean @Bean must be invoked again");
            assertEquals(0, newDemo.getUnexportCount());
            assertEquals("demoService", newDemo.getId());
            assertSame(DemoService.class, newDemo.getInterface());
            assertSame(context.getBean(DemoServiceImpl.class), newDemo.getRef());

            // 实现类 Bean 本身不归本刷新器重建
            assertEquals(serviceCreatedBefore, DEMO_SERVICE_CREATED.get());

            // 其它 Bean 零误伤
            assertSame(oldOther, context.getBean("otherServiceBean", ServiceBean.class));
            assertEquals(0, oldOther.getUnexportCount(), "unrelated ServiceBean must not be unexported");
            assertEquals(1, OTHER_SERVICE_BEAN_CREATED.get());
            assertSame(oldReference, context.getBean("demoReferenceBean", ReferenceBean.class));
            assertEquals(1, DEMO_REFERENCE_CREATED.get());
            assertSame(oldPlain, context.getBean(PlainBean.class));
            assertEquals(1, PLAIN_BEAN_CREATED.get());
        }
    }

    // ------------------------------------------------------------------
    // ReferenceBean 刷新
    // ------------------------------------------------------------------

    @Test
    void dubboReferenceRefreshRebuildsReferenceBeansForFieldAnnotation() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            ReferenceBean<?> oldReference = context.getBean("demoReferenceBean", ReferenceBean.class);
            ReferenceBean<?> oldAnnotatedReference = context.getBean("annotatedReferenceBean", ReferenceBean.class);
            ServiceBean<?> oldDemoService = context.getBean("demoServiceBean", ServiceBean.class);

            SpringDubboRefresher.refreshForClasses(List.of(ReferenceHolder.class));

            ReferenceBean<?> newReference = context.getBean("demoReferenceBean", ReferenceBean.class);
            assertNotSame(oldReference, newReference, "ReferenceBean must be rebuilt as a new instance");
            assertEquals(2, DEMO_REFERENCE_CREATED.get());
            assertSame(DemoService.class, newReference.getInterface());
            assertEquals("demoServiceReference", newReference.getId());

            // 接口不匹配的 ReferenceBean / ServiceBean 不受影响
            assertSame(oldAnnotatedReference, context.getBean("annotatedReferenceBean", ReferenceBean.class));
            assertEquals(1, ANNOTATED_REFERENCE_CREATED.get());
            assertSame(oldDemoService, context.getBean("demoServiceBean", ServiceBean.class));
            assertEquals(0, oldDemoService.getUnexportCount());
            assertEquals(1, DEMO_SERVICE_BEAN_CREATED.get());
        }
    }

    @Test
    void dubboReferenceRefreshRebuildsReferenceBeanForClassLevelAnnotation() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            ReferenceBean<?> oldReference = context.getBean("demoReferenceBean", ReferenceBean.class);
            ReferenceBean<?> oldAnnotatedReference = context.getBean("annotatedReferenceBean", ReferenceBean.class);

            SpringDubboRefresher.refreshForClasses(List.of(AnnotatedReferenceApi.class));

            ReferenceBean<?> newAnnotatedReference = context.getBean("annotatedReferenceBean", ReferenceBean.class);
            assertNotSame(oldAnnotatedReference, newAnnotatedReference,
                    "ReferenceBean of @DubboReference-annotated interface must be rebuilt");
            assertEquals(2, ANNOTATED_REFERENCE_CREATED.get());
            assertSame(AnnotatedReferenceApi.class, newAnnotatedReference.getInterface());

            assertSame(oldReference, context.getBean("demoReferenceBean", ReferenceBean.class));
            assertEquals(1, DEMO_REFERENCE_CREATED.get());
        }
    }

    // ------------------------------------------------------------------
    // no-op / 异常隔离 / 空输入
    // ------------------------------------------------------------------

    @Test
    void unannotatedClassesAreNoOp() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            ServiceBean<?> oldDemo = context.getBean("demoServiceBean", ServiceBean.class);
            ReferenceBean<?> oldReference = context.getBean("demoReferenceBean", ReferenceBean.class);
            PlainBean oldPlain = context.getBean(PlainBean.class);

            SpringDubboRefresher.refreshForClasses(List.of(PlainBean.class, String.class));

            assertSame(oldDemo, context.getBean("demoServiceBean", ServiceBean.class));
            assertSame(oldReference, context.getBean("demoReferenceBean", ReferenceBean.class));
            assertSame(oldPlain, context.getBean(PlainBean.class));
            assertEquals(0, oldDemo.getUnexportCount());
            assertEquals(1, DEMO_SERVICE_BEAN_CREATED.get());
            assertEquals(1, DEMO_REFERENCE_CREATED.get());
            assertEquals(1, PLAIN_BEAN_CREATED.get());
        }
    }

    @Test
    void unexportFailureIsIsolatedToSingleBean() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            ServiceBean<?> oldBad = context.getBean("badServiceBean", ServiceBean.class);
            ServiceBean<?> oldDemo = context.getBean("demoServiceBean", ServiceBean.class);

            // 一个接着一个隔离：BadServiceImpl 的 unexport 抛异常不应阻断 DemoServiceImpl 刷新
            SpringDubboRefresher.refreshForClasses(List.of(BadServiceImpl.class, DemoServiceImpl.class));

            // 失败 Bean：unexport 被尝试过、未重建（保持原实例）
            assertEquals(1, oldBad.getUnexportCount());
            assertSame(oldBad, context.getBean("badServiceBean", ServiceBean.class),
                    "ServiceBean whose unexport failed must be skipped and kept");
            assertEquals(1, BAD_SERVICE_BEAN_CREATED.get());

            // 另一个 Bean 正常刷新
            assertEquals(1, oldDemo.getUnexportCount());
            assertNotSame(oldDemo, context.getBean("demoServiceBean", ServiceBean.class),
                    "healthy ServiceBean must still be rebuilt");
            assertEquals(2, DEMO_SERVICE_BEAN_CREATED.get());
        }
    }

    @Test
    void refreshIsSafeWhenContextHasNoDubboBeans() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(PlainBeanOnlyConfig.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            PlainBean plain = context.getBean(PlainBean.class);
            SpringDubboRefresher.refreshForClasses(List.of(DemoServiceImpl.class, ReferenceHolder.class));

            assertSame(plain, context.getBean(PlainBean.class));
            assertEquals(1, PLAIN_BEAN_CREATED.get());
        }
    }

    @Test
    void refreshHandlesNullAndEmptyInputs() {
        SpringDubboRefresher.refreshForClasses(null);
        SpringDubboRefresher.refreshForClasses(Collections.emptyList());
        SpringDubboRefresher.refreshForClasses(Collections.singletonList(null));
    }

    @Configuration(proxyBeanMethods = false)
    static class PlainBeanOnlyConfig {
        @Bean
        PlainBean plainBean() {
            PLAIN_BEAN_CREATED.incrementAndGet();
            return new PlainBean();
        }
    }

    private static AnnotationConfigApplicationContext newContext() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(DubboTestConfig.class);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }
}
