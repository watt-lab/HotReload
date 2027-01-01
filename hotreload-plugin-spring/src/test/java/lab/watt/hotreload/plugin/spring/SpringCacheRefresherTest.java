package lab.watt.hotreload.plugin.spring;

import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.aopalliance.aop.Advice;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.junit.jupiter.api.Test;
import org.springframework.aop.Advisor;
import org.springframework.aop.aspectj.AspectJExpressionPointcut;
import org.springframework.aop.aspectj.annotation.AnnotationAwareAspectJAutoProxyCreator;
import org.springframework.aop.aspectj.annotation.AspectJAdvisorFactory;
import org.springframework.aop.aspectj.annotation.BeanFactoryAspectJAdvisorsBuilder;
import org.springframework.aop.aspectj.annotation.MetadataAwareAspectInstanceFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.cache.interceptor.CacheInterceptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringCacheRefresherTest {

    static class PlainBean {
    }

    @Configuration(proxyBeanMethods = false)
    static class PlainConfig {
        @Bean
        PlainBean plainBean() {
            return new PlainBean();
        }
    }

    // ------------------------------------------------------------------
    // 1. 注入点缓存
    // ------------------------------------------------------------------

    static class Dependency {
    }

    static class InjectionTarget {
        @Autowired
        Dependency dependency;
    }

    static class OtherInjectionTarget {
        @Autowired
        Dependency dependency;
    }

    @Configuration(proxyBeanMethods = false)
    static class InjectionConfig {
        @Bean
        Dependency dependency() {
            return new Dependency();
        }

        @Bean
        InjectionTarget injectionTarget() {
            return new InjectionTarget();
        }

        @Bean
        OtherInjectionTarget otherInjectionTarget() {
            return new OtherInjectionTarget();
        }
    }

    @Test
    void clearsAutowiredInjectionCacheOnlyForChangedClass() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(InjectionConfig.class)) {
            SpringContextRegistry.registerContext(context);
            AutowiredAnnotationBeanPostProcessor processor =
                    context.getBean(AutowiredAnnotationBeanPostProcessor.class);
            Map<?, ?> cache = mapOf(processor, "injectionMetadataCache");
            assertTrue(containsInjectionTarget(cache, InjectionTarget.class));
            assertTrue(containsInjectionTarget(cache, OtherInjectionTarget.class));

            SpringCacheRefresher.refreshForClasses(List.of(InjectionTarget.class));

            assertFalse(containsInjectionTarget(cache, InjectionTarget.class));
            assertTrue(containsInjectionTarget(cache, OtherInjectionTarget.class));
        }
    }

    private static boolean containsInjectionTarget(Map<?, ?> cache, Class<?> targetClass) {
        for (Object value : cache.values()) {
            if (value == null) {
                continue;
            }
            Object target = SpringFieldSupport.readField(value, "targetClass");
            if (target == targetClass) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 2. @Transactional 属性缓存
    // ------------------------------------------------------------------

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

    static class TxService {
        @Transactional
        public String work() {
            return "done";
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TxConfig {
        @Bean
        PlatformTransactionManager transactionManager() {
            return new StubTransactionManager();
        }

        @Bean
        TxService txService() {
            return new TxService();
        }
    }

    @Test
    void clearsTransactionAttributeCache() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TxConfig.class)) {
            SpringContextRegistry.registerContext(context);
            TxService service = context.getBean(TxService.class);
            assertEquals("done", service.work());

            TransactionInterceptor interceptor = context.getBean(TransactionInterceptor.class);
            Object source = SpringFieldSupport.readField(interceptor, "transactionAttributeSource");
            assertNotNull(source);
            Map<?, ?> attributeCache = mapOf(source, "attributeCache");
            assertFalse(attributeCache.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(TxService.class));

            assertTrue(attributeCache.isEmpty());

            assertEquals("done", service.work());
            assertFalse(attributeCache.isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 3. @Cacheable 元数据缓存
    // ------------------------------------------------------------------

    static class CachingService {
        @Cacheable(cacheNames = "items")
        public String item(String key) {
            return "value-" + key;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCaching
    static class CacheConfig {
        @Bean
        ConcurrentMapCacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }

        @Bean
        CachingService cachingService() {
            return new CachingService();
        }
    }

    @Test
    void clearsCacheAspectMetadataCache() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(CacheConfig.class)) {
            SpringContextRegistry.registerContext(context);
            CachingService service = context.getBean(CachingService.class);
            assertEquals("value-a", service.item("a"));

            CacheInterceptor interceptor = context.getBean(CacheInterceptor.class);
            Map<?, ?> metadataCache = mapOf(interceptor, "metadataCache");
            assertFalse(metadataCache.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(CachingService.class));

            assertTrue(metadataCache.isEmpty());

            service.item("b");
            assertFalse(metadataCache.isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 4. @Async 执行器缓存
    // ------------------------------------------------------------------

    static class AsyncService {
        @Async
        public void run() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAsync
    static class AsyncConfig {
        @Bean(name = "taskExecutor")
        TaskExecutor taskExecutor() {
            return new SyncTaskExecutor();
        }

        @Bean
        AsyncService asyncService() {
            return new AsyncService();
        }
    }

    @Test
    void clearsAsyncExecutorCache() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(AsyncConfig.class)) {
            SpringContextRegistry.registerContext(context);
            AsyncService service = context.getBean(AsyncService.class);
            service.run();

            AsyncAnnotationBeanPostProcessor processor = context.getBean(AsyncAnnotationBeanPostProcessor.class);
            Object advisor = SpringFieldSupport.readField(processor, "advisor");
            assertNotNull(advisor);
            Object advice = SpringFieldSupport.readField(advisor, "advice");
            assertNotNull(advice);
            Map<?, ?> executors = mapOf(advice, "executors");
            assertFalse(executors.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(AsyncService.class));

            assertTrue(executors.isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 5. @Aspect advisor 缓存
    // ------------------------------------------------------------------

    /** 测试类路径不含 aspectjweaver，用不触发 AspectJ 表达式解析的最小 AspectJAdvisorFactory 桩。 */
    static final class StubAspectJAdvisorFactory implements AspectJAdvisorFactory {
        @Override
        public boolean isAspect(Class<?> clazz) {
            return false;
        }

        @Override
        public void validate(Class<?> aspectClass) {
        }

        @Override
        public List<Advisor> getAdvisors(MetadataAwareAspectInstanceFactory factory) {
            return List.of();
        }

        @Override
        public Advisor getAdvisor(Method candidateAdviceMethod, MetadataAwareAspectInstanceFactory factory,
                                  int order, String aspectName) {
            return null;
        }

        @Override
        public Advice getAdvice(Method candidateAdviceMethod, AspectJExpressionPointcut pointcut,
                                MetadataAwareAspectInstanceFactory factory, int order, String aspectName) {
            return null;
        }
    }

    @Test
    void invalidatesAspectJAdvisorIndexWithoutPoisoningBuilder() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            // 测试类路径不含 aspectjweaver，直接构造真实的创建器与 builder，避免初始化 AspectJ 表达式解析器
            AnnotationAwareAspectJAutoProxyCreator creator = new AnnotationAwareAspectJAutoProxyCreator();
            BeanFactoryAspectJAdvisorsBuilder builder =
                    new BeanFactoryAspectJAdvisorsBuilder(context.getBeanFactory(), new StubAspectJAdvisorFactory());
            assertTrue(SpringFieldSupport.writeField(creator, "aspectJAdvisorsBuilder", builder));
            context.getBeanFactory().registerSingleton("testAspectJAutoProxyCreator", creator);

            // 模拟 Spring 首次 buildAspectJAdvisors() 后的状态：索引非空 + 缓存有内容
            // （singleton aspect 的 advisors 只进 advisorsCache，aspectFactoryCache 为空）
            assertTrue(SpringFieldSupport.writeField(builder, "aspectBeanNames", List.of("dummyAspect")));
            Map<Object, Object> advisorsCache = rawMapField(builder, "advisorsCache");
            advisorsCache.put("dummyAspect", List.of());
            assertFalse(advisorsCache.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(PlainBean.class));

            assertNull(SpringFieldSupport.readField(builder, "aspectBeanNames"),
                    "应重置 aspectBeanNames 索引，让下次 buildAspectJAdvisors() 全量重建");
            // 回归：旧实现清空缓存但保留 aspectBeanNames，下次构建切面 advisor 时会抛
            // IllegalStateException: Factory must not be null，导致之后所有 Bean 创建失败
            assertDoesNotThrow(() -> builder.buildAspectJAdvisors());
            assertEquals(List.of(), builder.buildAspectJAdvisors());
        }
    }

    // ------------------------------------------------------------------
    // 6. 方法安全元数据缓存
    // ------------------------------------------------------------------

    static class PreAuthorizeService {
        @PreAuthorize("permitAll()")
        public String secret() {
            return "secret";
        }
    }

    /** 模拟 Spring Security 7 的 registry 缓存字段（cachedAttributes / cachedManagers）。 */
    static final class TestSecurityRegistry {
        final Map<Object, Object> cachedAttributes = new ConcurrentHashMap<>();
        final Map<Object, Object> cachedManagers = new ConcurrentHashMap<>();
    }

    /** 模拟 Spring Security 7 持有 registry 的 AuthorizationManager（类继承安全接口，会被清理器识别）。 */
    static final class TestSecurityManager implements AuthorizationManager<Object> {
        final TestSecurityRegistry registry = new TestSecurityRegistry();

        @Override
        public AuthorizationResult authorize(Supplier<? extends Authentication> authentication, Object object) {
            return new AuthorizationDecision(true);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean
        PreAuthorizeService preAuthorizeService() {
            return new PreAuthorizeService();
        }

        @Bean
        TestSecurityManager testSecurityManager() {
            return new TestSecurityManager();
        }
    }

    @Test
    void clearsMethodSecurityMetadataCaches() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            SpringContextRegistry.registerContext(context);
            PreAuthorizeService service = context.getBean(PreAuthorizeService.class);
            assertEquals("secret", service.secret());

            // Spring Security 7：真实拦截器延迟创建，经 PrePostMethodSecurityConfiguration 的
            // preAuthorizeAuthorizationManager 定位 registry（清理器通过安全对象图同样可达）
            Object securityConfiguration = context.getBean("_prePostMethodSecurityConfiguration");
            Object manager = SpringFieldSupport.readField(securityConfiguration, "preAuthorizeAuthorizationManager");
            assertNotNull(manager);
            Object registry = SpringFieldSupport.readField(manager, "registry");
            assertNotNull(registry);
            Map<?, ?> cachedAttributes = mapOf(registry, "cachedAttributes");
            assertFalse(cachedAttributes.isEmpty());

            TestSecurityManager testManager = context.getBean(TestSecurityManager.class);
            testManager.registry.cachedAttributes.put("marker", "marker");
            testManager.registry.cachedManagers.put("marker", "marker");
            assertFalse(testManager.registry.cachedManagers.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(PreAuthorizeService.class));

            assertTrue(cachedAttributes.isEmpty());
            assertTrue(testManager.registry.cachedAttributes.isEmpty());
            assertTrue(testManager.registry.cachedManagers.isEmpty());

            assertEquals("secret", service.secret());
            assertFalse(cachedAttributes.isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 7. Hibernate Validator 元数据缓存
    // ------------------------------------------------------------------

    static class ValidatedEntity {
        @NotBlank
        String name;
    }

    static class OtherValidatedEntity {
        @NotBlank
        String title;
    }

    @Configuration(proxyBeanMethods = false)
    static class ValidatorConfig {
        @Bean
        LocalValidatorFactoryBean validator() {
            LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
            // 测试类路径不含 Jakarta EL 实现，使用无需 EL 的参数插值器
            validator.setMessageInterpolator(new ParameterMessageInterpolator());
            return validator;
        }
    }

    @Test
    void clearsValidatorBeanMetadataCacheForChangedClass() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(ValidatorConfig.class)) {
            SpringContextRegistry.registerContext(context);
            Validator validator = context.getBean(Validator.class);
            assertFalse(validator.validate(new ValidatedEntity()).isEmpty());
            assertFalse(validator.validate(new OtherValidatedEntity()).isEmpty());

            LocalValidatorFactoryBean localValidator = context.getBean(LocalValidatorFactoryBean.class);
            Object targetValidator = SpringFieldSupport.readField(localValidator, "targetValidator");
            assertNotNull(targetValidator);
            Object beanMetaDataManager = SpringFieldSupport.readField(targetValidator, "beanMetaDataManager");
            assertNotNull(beanMetaDataManager);
            Map<?, ?> beanMetaDataCache = mapOf(beanMetaDataManager, "beanMetaDataCache");
            assertTrue(beanMetaDataCache.containsKey(ValidatedEntity.class));
            assertTrue(beanMetaDataCache.containsKey(OtherValidatedEntity.class));

            SpringCacheRefresher.refreshForClasses(List.of(ValidatedEntity.class));

            assertFalse(beanMetaDataCache.containsKey(ValidatedEntity.class));
            assertTrue(beanMetaDataCache.containsKey(OtherValidatedEntity.class));
        }
    }

    // ------------------------------------------------------------------
    // 8. 缺失可选依赖 / 空输入隔离
    // ------------------------------------------------------------------

    @Test
    void refreshForClassesToleratesMissingOptionalDependenciesAndEmptyInput() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            assertDoesNotThrow(() -> SpringCacheRefresher.refreshForClasses(List.of(PlainConfig.class)));
            assertDoesNotThrow(() -> SpringCacheRefresher.refreshForClasses(List.of(PlainBean.class)));
            assertDoesNotThrow(() -> SpringCacheRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringCacheRefresher.refreshForClasses(null));
            assertNotNull(context.getBean(PlainBean.class));
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static Map<?, ?> mapOf(Object target, String fieldName) {
        Object value = SpringFieldSupport.readField(target, fieldName);
        assertNotNull(value, "field " + fieldName + " should exist on " + target.getClass().getName());
        assertTrue(value instanceof Map<?, ?>, "field " + fieldName + " should be a Map");
        return (Map<?, ?>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> rawMapField(Object target, String fieldName) {
        return (Map<Object, Object>) mapOf(target, fieldName);
    }
}
