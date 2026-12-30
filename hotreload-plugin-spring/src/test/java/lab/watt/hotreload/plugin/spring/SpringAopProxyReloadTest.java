package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.InfrastructureProxy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring AOP JDK 动态代理 Bean 的可刷新包装：
 * 旧引用在 Bean 重建后调用新实例；单例始终复用同一个包装代理；非 Spring AOP 的 JDK 代理不包装。
 */
class SpringAopProxyReloadTest {

    interface Greeter {
        String greet();
    }

    @Component
    static class GreeterImpl implements Greeter {
        private static final AtomicInteger INSTANCES = new AtomicInteger();
        private final int instance = INSTANCES.incrementAndGet();

        @Override
        @Transactional
        public String greet() {
            return "v1-" + instance;
        }
    }

    static class ForeignHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                if ("hashCode".equals(method.getName())) {
                    return 1;
                }
                if ("equals".equals(method.getName())) {
                    return proxy == args[0];
                }
                return "foreign";
            }
            return null;
        }
    }

    interface ForeignService {
    }

    static class StubTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class ProxyConfig {
        @Bean
        PlatformTransactionManager transactionManager() {
            return new StubTransactionManager();
        }

        @Bean
        GreeterImpl greeter() {
            return new GreeterImpl();
        }

        @Bean
        ForeignService foreignProxy() {
            return (ForeignService) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ForeignService.class}, new ForeignHandler());
        }
    }

    @Test
    void keptReferenceCallsRebuiltAopProxyBeanAndSingletonKeepsOneWrapper() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(ProxyConfig.class)) {
            SpringContextRegistry.registerContext(context);
            DefaultListableBeanFactory factory = (DefaultListableBeanFactory) context.getBeanFactory();

            Object raw = context.getBean("greeter");
            assertTrue(SpringAopProxyWrapper.isSpringAopJdkProxy(raw),
                    "期望 @Transactional Bean 是 Spring AOP JDK 代理: " + raw.getClass());
            assertTrue(AopUtils.isJdkDynamicProxy(raw));

            Object wrapped = SpringAopProxyWrapper.wrap(factory, "greeter", raw);
            assertNotSame(raw, wrapped);
            assertSame(wrapped, SpringAopProxyWrapper.wrap(factory, "greeter", raw),
                    "单例应复用同一个包装代理");
            assertTrue(wrapped instanceof InfrastructureProxy);

            Greeter held = (Greeter) wrapped;
            String before = held.greet();
            assertTrue(before.startsWith("v1-"), before);
            assertTrue(held.equals(held), "包装代理应与自身相等");
            assertSame(Proxy.getInvocationHandler(wrapped),
                    ((InfrastructureProxy) wrapped).getWrappedObject(),
                    "基础设施代理 key 应稳定返回 handler");

            // 非 Spring AOP 的 JDK 代理不包装
            Object foreign = context.getBean("foreignProxy");
            assertSame(foreign, SpringAopProxyWrapper.wrap(factory, "foreignProxy", foreign));
            assertTrue(Proxy.getInvocationHandler(foreign) instanceof ForeignHandler);

            // 目标类变更触发 Bean 刷新：旧引用应调用重建后的新 Bean
            SpringBeanRefresher.refreshForClasses(List.of(GreeterImpl.class));
            String after = held.greet();
            assertNotEquals(before, after, "旧引用应调用重建后的新 Bean 实例");
            assertTrue(after.startsWith("v1-"), after);

            Object rebuiltRaw = context.getBean("greeter");
            assertNotSame(raw, rebuiltRaw, "Bean 应已重建");
            assertSame(wrapped, SpringAopProxyWrapper.wrap(factory, "greeter", rebuiltRaw),
                    "重建后单例仍复用同一个包装代理");
            assertFalse(SpringAopProxyWrapper.isSpringAopJdkProxy(wrapped));
            assertEquals(after, held.greet());
        }
    }
}
