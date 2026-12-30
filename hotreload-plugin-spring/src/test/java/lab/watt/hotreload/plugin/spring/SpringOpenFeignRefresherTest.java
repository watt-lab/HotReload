package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.FeignClientFactoryBean;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringOpenFeignRefresher} 回归测试：使用与 Spring Cloud OpenFeign 4.x 同包名/同签名的测试桩，
 * 放入真实 {@link GenericApplicationContext}，验证 {@code @FeignClient} 接口重定义后仅对应
 * {@code FeignClientFactoryBean} Bean 被销毁并重建代理。
 */
class SpringOpenFeignRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    @FeignClient(name = "demo-client", contextId = "demoClient", url = "http://localhost:8080")
    interface DemoClient {
        String hello();
    }

    @FeignClient(name = "second-client", contextId = "secondClient")
    interface SecondClient {
        String ping();
    }

    interface PlainClient {
        String plain();
    }

    @FeignClient(name = "class-client")
    static class AnnotatedClass {
        public String value() {
            return "class";
        }
    }

    static class OtherBean {
        public String value() {
            return "other";
        }
    }

    @BeforeEach
    void resetBefore() {
        FeignClientFactoryBean.resetTestHooks();
    }

    @AfterEach
    void resetAfter() {
        FeignClientFactoryBean.resetTestHooks();
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void rebuildsFeignClientProxyAfterClassRedefined() {
        try (GenericApplicationContext context = newGenericContext()) {
            registerClient(context, "demoClient", DemoClient.class, "demo-client", "demoClient");
            context.registerBean("otherBean", OtherBean.class, OtherBean::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Object oldFactory = context.getBean("&demoClient");
            DemoClient oldProxy = (DemoClient) context.getBean("demoClient");
            Object oldOther = context.getBean("otherBean");
            String oldResult = oldProxy.hello();
            assertTrue(oldResult.contains("demo-client"), oldResult);
            assertTrue(oldResult.contains("#gen1"), oldResult);

            SpringOpenFeignRefresher.refreshForClasses(List.of(DemoClient.class));

            Object newFactory = context.getBean("&demoClient");
            DemoClient newProxy = (DemoClient) context.getBean("demoClient");
            String newResult = newProxy.hello();
            assertNotSame(oldFactory, newFactory);
            assertNotSame(oldProxy, newProxy);
            assertNotEquals(oldResult, newResult);
            assertTrue(newResult.contains("demo-client"), newResult);
            assertTrue(newResult.contains("#gen2"), newResult);
            assertSame(oldOther, context.getBean("otherBean"));
            assertSame(newProxy, context.getBean("demoClient"));
        }
    }

    @Test
    void rebuildsOnlyMatchingClientAndLeavesOthersUntouched() {
        try (GenericApplicationContext context = newGenericContext()) {
            registerClient(context, "demoClient", DemoClient.class, "demo-client", "demoClient");
            registerClient(context, "secondClient", SecondClient.class, "second-client", "secondClient");
            registerClient(context, "plainClient", PlainClient.class, "plain-client", "plainClient");
            context.registerBean("annotatedClass", AnnotatedClass.class, AnnotatedClass::new);
            context.registerBean("otherBean", OtherBean.class, OtherBean::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Object oldDemo = context.getBean("demoClient");
            Object oldSecond = context.getBean("secondClient");
            Object oldPlain = context.getBean("plainClient");
            Object oldAnnotated = context.getBean("annotatedClass");
            Object oldOther = context.getBean("otherBean");

            // 非接口（即使带 @FeignClient）不重建
            SpringOpenFeignRefresher.refreshForClasses(List.of(AnnotatedClass.class));
            assertSame(oldAnnotated, context.getBean("annotatedClass"));
            assertSame(oldDemo, context.getBean("demoClient"));

            // 无 @FeignClient 的接口不重建
            SpringOpenFeignRefresher.refreshForClasses(List.of(PlainClient.class));
            assertSame(oldPlain, context.getBean("plainClient"));

            // 只重建 DemoClient，SecondClient / PlainClient / 普通 Bean 不受影响
            SpringOpenFeignRefresher.refreshForClasses(List.of(DemoClient.class));
            assertNotSame(oldDemo, context.getBean("demoClient"));
            assertSame(oldSecond, context.getBean("secondClient"));
            assertSame(oldPlain, context.getBean("plainClient"));
            assertSame(oldAnnotated, context.getBean("annotatedClass"));
            assertSame(oldOther, context.getBean("otherBean"));
        }
    }

    @Test
    void rebuildsMatchingClientInEveryActiveContext() {
        try (GenericApplicationContext first = newGenericContext();
             GenericApplicationContext second = newGenericContext()) {
            registerClient(first, "demoClient", DemoClient.class, "demo-client", "demoClient");
            first.refresh();
            SpringContextRegistry.registerContext(first);
            registerClient(second, "demoClient", DemoClient.class, "demo-client", "demoClient");
            second.refresh();
            SpringContextRegistry.registerContext(second);

            Object oldFirst = first.getBean("demoClient");
            Object oldSecond = second.getBean("demoClient");

            SpringOpenFeignRefresher.refreshForClasses(List.of(DemoClient.class));

            Object newFirst = first.getBean("demoClient");
            Object newSecond = second.getBean("demoClient");
            assertNotSame(oldFirst, newFirst);
            assertNotSame(oldSecond, newSecond);
            assertNotSame(newFirst, newSecond);
        }
    }

    @Test
    void skipsSafelyWhenOpenFeignClassesAreNotLoadable() {
        try (GenericApplicationContext context = newGenericContext()) {
            registerClient(context, "demoClient", DemoClient.class, "demo-client", "demoClient");
            context.registerBean("otherBean", OtherBean.class, OtherBean::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Object oldProxy = context.getBean("demoClient");

            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringOpenFeignRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("org.springframework.cloud.openfeign.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() -> SpringOpenFeignRefresher.refreshForClasses(List.of(DemoClient.class)));
                assertSame(oldProxy, context.getBean("demoClient"));
            } finally {
                context.setClassLoader(original);
            }
        }
    }

    @Test
    void isolatesSingleClientRebuildFailure() {
        try (GenericApplicationContext context = newGenericContext()) {
            registerClient(context, "demoClient", DemoClient.class, "demo-client", "demoClient");
            registerClient(context, "secondClient", SecondClient.class, "second-client", "secondClient");
            context.registerBean("otherBean", OtherBean.class, OtherBean::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Object oldSecond = context.getBean("secondClient");
            Object oldOther = context.getBean("otherBean");
            Object oldDemo = context.getBean("demoClient");
            assertNotNull(oldDemo);
            FeignClientFactoryBean.failOnRebuild("demo-client");

            assertDoesNotThrow(() -> SpringOpenFeignRefresher.refreshForClasses(
                    List.of(DemoClient.class, SecondClient.class)));

            // 失败后上下文仍可用：解除故障注入后再次获取会生成新代理
            FeignClientFactoryBean.resetTestHooks();
            Object recoveredDemo = context.getBean("demoClient");
            assertNotNull(recoveredDemo);
            assertNotSame(oldDemo, recoveredDemo);
            Object newSecond = context.getBean("secondClient");
            assertNotSame(oldSecond, newSecond);
            SecondClient secondProxy = (SecondClient) newSecond;
            assertTrue(secondProxy.ping().contains("second-client"));
            assertSame(oldOther, context.getBean("otherBean"));
            assertTrue(context.isActive());
        }
    }

    @Test
    void emptyAndUnrelatedInputsAreNoOp() {
        try (GenericApplicationContext context = newGenericContext()) {
            registerClient(context, "demoClient", DemoClient.class, "demo-client", "demoClient");
            context.registerBean("otherBean", OtherBean.class, OtherBean::new);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Object oldProxy = context.getBean("demoClient");
            Object oldOther = context.getBean("otherBean");

            assertDoesNotThrow(() -> SpringOpenFeignRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringOpenFeignRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringOpenFeignRefresher.refreshForClasses(
                    List.of(OtherBean.class, String.class)));

            assertSame(oldProxy, context.getBean("demoClient"));
            assertSame(oldOther, context.getBean("otherBean"));
            assertEquals("other", ((OtherBean) oldOther).value());
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static GenericApplicationContext newGenericContext() {
        return new GenericApplicationContext();
    }

    private static void registerClient(GenericApplicationContext context,
                                       String beanName,
                                       Class<?> clientType,
                                       String name,
                                       String contextId) {
        context.registerBean(beanName, FeignClientFactoryBean.class, () -> {
            FeignClientFactoryBean factoryBean = new FeignClientFactoryBean();
            factoryBean.setType(clientType);
            factoryBean.setName(name);
            factoryBean.setContextId(contextId);
            return factoryBean;
        });
    }
}
