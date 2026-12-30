package lab.watt.hotreload.plugin.spring;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.dynamic.datasource.annotation.DSTransactional;
import com.baomidou.dynamic.datasource.aop.DynamicDataSourceAnnotationAdvisor;
import com.baomidou.dynamic.datasource.aop.DynamicDataSourceAnnotationInterceptor;
import com.baomidou.dynamic.datasource.aop.DynamicDatasourceNamedInterceptor;
import com.baomidou.dynamic.datasource.aop.DynamicLocalTransactionInterceptor;
import com.baomidou.dynamic.datasource.processor.DsProcessor;
import com.baomidou.dynamic.datasource.support.DataSourceClassResolver;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringDynamicDataSourceRefresherTest {

    static class PlainBean {
    }

    @Configuration(proxyBeanMethods = false)
    static class PlainConfig {
        @Bean
        PlainBean plainBean() {
            return new PlainBean();
        }
    }

    static class DsService {
        @DS("a")
        public String read() {
            return "a";
        }

        @DSTransactional
        public String tx() {
            return "tx";
        }
    }

    static final class TestDsProcessor extends DsProcessor {
        @Override
        public boolean matches(String key) {
            return true;
        }

        @Override
        public String doDetermineDatasource(MethodInvocation invocation, String key) {
            return key;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DsAdvisorConfig {
        @Bean
        DsProcessor dsProcessor() {
            return new TestDsProcessor();
        }

        @Bean
        DynamicDataSourceAnnotationAdvisor dsAdvisor(DsProcessor processor) {
            return new DynamicDataSourceAnnotationAdvisor(
                    new DynamicDataSourceAnnotationInterceptor(false, processor), DS.class);
        }

        @Bean
        DynamicDataSourceAnnotationAdvisor txAdvisor(DsProcessor processor) {
            return new DynamicDataSourceAnnotationAdvisor(
                    new DynamicLocalTransactionInterceptor(false), DSTransactional.class);
        }
    }

    // ------------------------------------------------------------------
    // 1. 通过 Advisor Bean 路径定位 resolver 并清空 dsCache/dsTransactionalCache
    // ------------------------------------------------------------------

    @Test
    void clearsResolverCachesThroughAdvisorBeans() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(DsAdvisorConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object dsAdvisor = context.getBean("dsAdvisor");
            Object dsInterceptor = SpringFieldSupport.readField(dsAdvisor, "advice");
            DataSourceClassResolver dsResolver = resolverOf(dsInterceptor);
            Object txAdvisor = context.getBean("txAdvisor");
            Object txInterceptor = SpringFieldSupport.readField(txAdvisor, "advice");
            DataSourceClassResolver txResolver = resolverOf(txInterceptor);

            DsService service = new DsService();
            warm(dsResolver, service);
            warm(txResolver, service);
            assertFalse(cacheOf(dsResolver, "dsCache").isEmpty());
            assertFalse(cacheOf(dsResolver, "dsTransactionalCache").isEmpty());
            assertFalse(cacheOf(txResolver, "dsCache").isEmpty());
            assertFalse(cacheOf(txResolver, "dsTransactionalCache").isEmpty());

            SpringDynamicDataSourceRefresher.refreshForClasses(List.of(DsService.class));

            assertTrue(cacheOf(dsResolver, "dsCache").isEmpty());
            assertTrue(cacheOf(dsResolver, "dsTransactionalCache").isEmpty());
            assertTrue(cacheOf(txResolver, "dsCache").isEmpty());
            assertTrue(cacheOf(txResolver, "dsTransactionalCache").isEmpty());

            // 清理后再次解析会重新填充缓存
            warm(dsResolver, service);
            assertFalse(cacheOf(dsResolver, "dsCache").isEmpty());
            assertFalse(cacheOf(dsResolver, "dsTransactionalCache").isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 2. 通过 Spring AOP 代理的 Advisor 链路径定位 resolver
    // ------------------------------------------------------------------

    @Test
    void clearsResolverCachesThroughAdvisedProxyAdvisors() throws Exception {
        DsService target = new DsService();
        DynamicDataSourceAnnotationInterceptor interceptor =
                new DynamicDataSourceAnnotationInterceptor(false, new TestDsProcessor());
        DataSourceClassResolver resolver = resolverOf(interceptor);
        warm(resolver, target);
        assertFalse(cacheOf(resolver, "dsCache").isEmpty());
        assertFalse(cacheOf(resolver, "dsTransactionalCache").isEmpty());

        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.addAdvisor(new DynamicDataSourceAnnotationAdvisor(interceptor, DS.class));
        Object proxy = proxyFactory.getProxy();
        assertTrue(proxy instanceof Advised);

        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            context.getBeanFactory().registerSingleton("dsServiceProxy", proxy);

            SpringDynamicDataSourceRefresher.refreshForClasses(List.of(DsService.class));

            assertTrue(cacheOf(resolver, "dsCache").isEmpty());
            assertTrue(cacheOf(resolver, "dsTransactionalCache").isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 3. 直接注册的拦截器 Bean（DynamicLocalTransactionInterceptor / NamedInterceptor）
    // ------------------------------------------------------------------

    @Test
    void clearsResolverCachesOnDirectInterceptorBeans() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            DynamicLocalTransactionInterceptor txInterceptor = new DynamicLocalTransactionInterceptor(false);
            DataSourceClassResolver resolver = resolverOf(txInterceptor);
            warm(resolver, new DsService());
            assertFalse(cacheOf(resolver, "dsCache").isEmpty());
            assertFalse(cacheOf(resolver, "dsTransactionalCache").isEmpty());
            context.getBeanFactory().registerSingleton("localTxInterceptor", txInterceptor);
            context.getBeanFactory().registerSingleton("namedInterceptor",
                    new DynamicDatasourceNamedInterceptor(new TestDsProcessor()));

            assertDoesNotThrow(() ->
                    SpringDynamicDataSourceRefresher.refreshForClasses(List.of(DsService.class)));

            assertTrue(cacheOf(resolver, "dsCache").isEmpty());
            assertTrue(cacheOf(resolver, "dsTransactionalCache").isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 4. 普通上下文 / 无 resolver 上下文 / 空输入安全跳过
    // ------------------------------------------------------------------

    @Test
    void toleratesContextWithoutDynamicDataSourceResolversAndEmptyInput() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            assertDoesNotThrow(() -> SpringDynamicDataSourceRefresher.refreshForClasses(List.of(PlainBean.class)));
            assertDoesNotThrow(() -> SpringDynamicDataSourceRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringDynamicDataSourceRefresher.refreshForClasses(null));
            assertNotNull(context.getBean(PlainBean.class));
        }
    }

    // ------------------------------------------------------------------
    // 5. 类存在守卫：上下文类加载器看不到 dynamic-datasource 时安全跳过
    // ------------------------------------------------------------------

    @Test
    void skipsSafelyWhenDynamicDataSourceClassesAreNotLoadable() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(DsAdvisorConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Object dsInterceptor = SpringFieldSupport.readField(context.getBean("dsAdvisor"), "advice");
            DataSourceClassResolver resolver = resolverOf(dsInterceptor);
            warm(resolver, new DsService());
            assertFalse(cacheOf(resolver, "dsCache").isEmpty());

            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringDynamicDataSourceRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("com.baomidou.dynamic.datasource.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() ->
                        SpringDynamicDataSourceRefresher.refreshForClasses(List.of(DsService.class)));
                // 类不可加载时跳过清理，缓存保持原样
                assertFalse(cacheOf(resolver, "dsCache").isEmpty());
            } finally {
                context.setClassLoader(original);
            }
        }
    }

    // ------------------------------------------------------------------
    // 6. 单项/单字段失败隔离：一个 resolver 的 dsCache 清理抛错不影响其事务缓存与其它 resolver
    // ------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void isolatesFailingResolverFieldAndContinuesWithOtherResolvers() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            DsService service = new DsService();
            DynamicDataSourceAnnotationInterceptor first =
                    new DynamicDataSourceAnnotationInterceptor(false, new TestDsProcessor());
            DynamicDataSourceAnnotationInterceptor second =
                    new DynamicDataSourceAnnotationInterceptor(false, new TestDsProcessor());
            DataSourceClassResolver firstResolver = resolverOf(first);
            DataSourceClassResolver secondResolver = resolverOf(second);
            warm(firstResolver, service);
            warm(secondResolver, service);

            Map<?, ?> originalDsCache = cacheOf(firstResolver, "dsCache");
            Map<Object, Object> copy = new HashMap<>();
            for (Map.Entry<?, ?> entry : originalDsCache.entrySet()) {
                copy.put(entry.getKey(), entry.getValue());
            }
            Map<Object, Object> unmodifiable = Collections.unmodifiableMap(copy);
            assertTrue(SpringFieldSupport.writeField(firstResolver, "dsCache", unmodifiable));
            assertFalse(cacheOf(firstResolver, "dsCache").isEmpty());
            assertFalse(cacheOf(firstResolver, "dsTransactionalCache").isEmpty());
            assertFalse(cacheOf(secondResolver, "dsCache").isEmpty());
            assertFalse(cacheOf(secondResolver, "dsTransactionalCache").isEmpty());

            context.getBeanFactory().registerSingleton("firstDsInterceptor", first);
            context.getBeanFactory().registerSingleton("secondDsInterceptor", second);

            SpringDynamicDataSourceRefresher.refreshForClasses(List.of(DsService.class));

            // 第一个 resolver 的 dsCache 清理失败（不可变 Map），但 dsTransactionalCache 仍被清空
            assertFalse(cacheOf(firstResolver, "dsCache").isEmpty());
            assertTrue(cacheOf(firstResolver, "dsTransactionalCache").isEmpty());
            // 第二个 resolver 不受影响，两个缓存均被清空
            assertTrue(cacheOf(secondResolver, "dsCache").isEmpty());
            assertTrue(cacheOf(secondResolver, "dsTransactionalCache").isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static DataSourceClassResolver resolverOf(Object interceptor) {
        Object resolver = SpringFieldSupport.readField(interceptor, "dataSourceClassResolver");
        assertNotNull(resolver, "dataSourceClassResolver should be present on " + interceptor.getClass().getName());
        assertTrue(resolver instanceof DataSourceClassResolver);
        return (DataSourceClassResolver) resolver;
    }

    private static Map<?, ?> cacheOf(Object resolver, String fieldName) {
        Object value = SpringFieldSupport.readField(resolver, fieldName);
        assertNotNull(value, "cache field " + fieldName + " should exist on " + resolver.getClass().getName());
        assertTrue(value instanceof Map<?, ?>, "cache field " + fieldName + " should be a Map");
        return (Map<?, ?>) value;
    }

    private static void warm(DataSourceClassResolver resolver, DsService service) throws Exception {
        Method read = DsService.class.getMethod("read");
        Method tx = DsService.class.getMethod("tx");
        assertEquals("a", resolver.findKey(read, service, DS.class));
        assertNotNull(resolver.findTransactionalInfo(tx, service, DSTransactional.class));
    }
}
