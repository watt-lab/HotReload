package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.BeanFactoryAnnotationUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Lookup;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.context.annotation.ScopedProxyMode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring 边界场景（对齐 HotSwapAgent 2.0.5）：
 * <ul>
 *     <li>{@code @Lookup} 方法注入在 Bean 刷新/重建后仍解析到新 Bean；</li>
 *     <li>{@code @Scope(proxyMode = INTERFACES / TARGET_CLASS)} 作用域代理在底层类刷新后仍可用，
 *         旧代理引用继续解析新目标，代理 Bean 本身保持稳定；</li>
 *     <li>{@code @Bean} 方法上的 {@code @Qualifier} / {@code @Order} 元数据在配置类刷新重建后仍生效。</li>
 * </ul>
 */
class SpringBoundaryReloadTest {

    // ------------------------------------------------------------------
    // 1. @Lookup 方法注入
    // ------------------------------------------------------------------

    static class LookupTarget {
        private static final AtomicInteger SEQUENCE = new AtomicInteger();
        final int sequence = SEQUENCE.incrementAndGet();

        String version() {
            return "target-" + sequence;
        }
    }

    @Component
    @Scope(BeanDefinition.SCOPE_PROTOTYPE)
    static class PrototypeLookupTarget extends LookupTarget {
    }

    @Component
    static class SingletonLookupTarget extends LookupTarget {
    }

    @Component
    static class PrototypeLookupClient {
        @Lookup
        protected PrototypeLookupTarget lookupTarget() {
            throw new UnsupportedOperationException("由 Spring Lookup 拦截器覆盖");
        }

        PrototypeLookupTarget currentTarget() {
            return lookupTarget();
        }
    }

    @Component
    static class SingletonLookupClient {
        @Lookup
        protected SingletonLookupTarget lookupTarget() {
            throw new UnsupportedOperationException("由 Spring Lookup 拦截器覆盖");
        }

        SingletonLookupTarget currentTarget() {
            return lookupTarget();
        }
    }

    @Test
    void lookupMethodKeepsResolvingNewBeansAfterRefresh() {
        try (AnnotationConfigApplicationContext prototypeContext = new AnnotationConfigApplicationContext(
                PrototypeLookupTarget.class, PrototypeLookupClient.class)) {
            SpringContextRegistry.registerContext(prototypeContext);
            PrototypeLookupClient client = prototypeContext.getBean(PrototypeLookupClient.class);
            PrototypeLookupTarget first = client.currentTarget();
            PrototypeLookupTarget second = client.currentTarget();
            assertNotNull(first);
            assertNotSame(first, second, "prototype 目标的 @Lookup 每次应解析新实例");

            // 模拟类重定义后的刷新：客户端与目标类都刷新
            SpringBeanRefresher.refreshForClasses(
                    List.of(PrototypeLookupClient.class, PrototypeLookupTarget.class));
            SpringCacheRefresher.refreshForClasses(
                    List.of(PrototypeLookupClient.class, PrototypeLookupTarget.class));

            PrototypeLookupClient refreshed = prototypeContext.getBean(PrototypeLookupClient.class);
            assertNotSame(client, refreshed, "被刷新类的客户端单例应重建");
            PrototypeLookupTarget afterRefresh = refreshed.currentTarget();
            assertNotNull(afterRefresh);
            assertNotSame(first, afterRefresh, "重建后的 @Lookup 应解析新 Bean");
            assertNotSame(second, afterRefresh);
            PrototypeLookupTarget fromOldReference = client.currentTarget();
            assertNotNull(fromOldReference, "旧客户端引用上的 @Lookup 仍应可用");
            assertNotSame(first, fromOldReference, "旧客户端引用的 @Lookup 也应解析到新 Bean");
            assertNotSame(afterRefresh, fromOldReference, "prototype 目标每次解析新实例");
        }

        try (AnnotationConfigApplicationContext singletonContext = new AnnotationConfigApplicationContext(
                SingletonLookupTarget.class, SingletonLookupClient.class)) {
            SpringContextRegistry.registerContext(singletonContext);
            SingletonLookupClient client = singletonContext.getBean(SingletonLookupClient.class);
            SingletonLookupTarget before = client.currentTarget();
            assertSame(before, singletonContext.getBean(SingletonLookupTarget.class),
                    "@Lookup 默认按类型解析到当前单例");

            SpringBeanRefresher.refreshForClasses(List.of(SingletonLookupTarget.class));
            SpringCacheRefresher.refreshForClasses(List.of(SingletonLookupTarget.class));

            SingletonLookupTarget after = client.currentTarget();
            assertNotNull(after);
            assertNotSame(before, after, "@Lookup 应解析到刷新后重建的新单例");
            assertSame(after, singletonContext.getBean(SingletonLookupTarget.class),
                    "@Lookup 解析结果应与容器当前单例一致");
        }
    }

    // ------------------------------------------------------------------
    // 2. 作用域代理（scoped proxy）
    // ------------------------------------------------------------------

    interface ScopedApi {
        int sequence();

        String kind();
    }

    static class PlainInterfaceScopedService implements ScopedApi {
        private static final AtomicInteger SEQUENCE = new AtomicInteger();
        private final int sequence = SEQUENCE.incrementAndGet();

        @Override
        public int sequence() {
            return sequence;
        }

        @Override
        public String kind() {
            return "interface-scoped";
        }
    }

    static class PlainTargetClassScopedService {
        private static final AtomicInteger SEQUENCE = new AtomicInteger();
        private final int sequence = SEQUENCE.incrementAndGet();

        public int sequence() {
            return sequence;
        }

        public String kind() {
            return "target-class-scoped";
        }
    }

    @Component
    @Scope(value = BeanDefinition.SCOPE_PROTOTYPE, proxyMode = ScopedProxyMode.INTERFACES)
    static class ComponentInterfaceScopedService implements ScopedApi {
        private static final AtomicInteger SEQUENCE = new AtomicInteger();
        private final int sequence = SEQUENCE.incrementAndGet();

        @Override
        public int sequence() {
            return sequence;
        }

        @Override
        public String kind() {
            return "component-interface-scoped";
        }
    }

    @Component
    @Scope(value = BeanDefinition.SCOPE_PROTOTYPE, proxyMode = ScopedProxyMode.TARGET_CLASS)
    static class ComponentTargetClassScopedService {
        private static final AtomicInteger SEQUENCE = new AtomicInteger();
        private final int sequence = SEQUENCE.incrementAndGet();

        public int sequence() {
            return sequence;
        }

        public String kind() {
            return "component-target-class-scoped";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ScopedProxyConfig {
        @Bean
        @Scope(value = BeanDefinition.SCOPE_PROTOTYPE, proxyMode = ScopedProxyMode.INTERFACES)
        PlainInterfaceScopedService interfaceScoped() {
            return new PlainInterfaceScopedService();
        }

        @Bean
        @Scope(value = BeanDefinition.SCOPE_PROTOTYPE, proxyMode = ScopedProxyMode.TARGET_CLASS)
        PlainTargetClassScopedService targetClassScoped() {
            return new PlainTargetClassScopedService();
        }
    }

    @Test
    void scopedProxyBeanMethodsRemainUsableAfterTargetClassRefresh() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(ScopedProxyConfig.class)) {
            SpringContextRegistry.registerContext(context);
            ScopedApi interfaceProxy = context.getBean("interfaceScoped", ScopedApi.class);
            PlainTargetClassScopedService targetClassProxy =
                    context.getBean("targetClassScoped", PlainTargetClassScopedService.class);

            int interfaceBefore1 = interfaceProxy.sequence();
            int interfaceBefore2 = interfaceProxy.sequence();
            assertNotEquals(interfaceBefore1, interfaceBefore2, "作用域代理每次调用应解析新的 prototype 实例");
            int targetClassBefore1 = targetClassProxy.sequence();
            int targetClassBefore2 = targetClassProxy.sequence();
            assertNotEquals(targetClassBefore1, targetClassBefore2, "作用域代理每次调用应解析新的 prototype 实例");

            SpringBeanRefresher.refreshForClasses(
                    List.of(PlainInterfaceScopedService.class, PlainTargetClassScopedService.class));
            SpringCacheRefresher.refreshForClasses(
                    List.of(PlainInterfaceScopedService.class, PlainTargetClassScopedService.class));

            assertTrue(context.containsBean("interfaceScoped"), "INTERFACES 代理 Bean 应保留");
            assertTrue(context.containsBean("scopedTarget.interfaceScoped"), "INTERFACES 目标 Bean 应保留");
            assertTrue(context.containsBean("targetClassScoped"), "TARGET_CLASS 代理 Bean 应保留");
            assertTrue(context.containsBean("scopedTarget.targetClassScoped"), "TARGET_CLASS 目标 Bean 应保留");

            ScopedApi interfaceProxyAfter = context.getBean("interfaceScoped", ScopedApi.class);
            PlainTargetClassScopedService targetClassProxyAfter =
                    context.getBean("targetClassScoped", PlainTargetClassScopedService.class);
            assertSame(interfaceProxy, interfaceProxyAfter, "作用域代理单例应在刷新后保持稳定");
            assertSame(targetClassProxy, targetClassProxyAfter, "TARGET_CLASS 作用域代理单例应在刷新后保持稳定");

            int interfaceAfter = interfaceProxy.sequence();
            int targetClassAfter = targetClassProxy.sequence();
            assertNotEquals(interfaceBefore1, interfaceAfter, "旧代理引用应继续解析新目标 Bean");
            assertNotEquals(targetClassBefore1, targetClassAfter, "旧代理引用应继续解析新目标 Bean");
            assertEquals("interface-scoped", interfaceProxyAfter.kind());
            assertEquals("target-class-scoped", targetClassProxyAfter.kind());
        }
    }

    @Test
    void componentScopedProxiesRemainUsableAfterRefresh() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(
                ComponentInterfaceScopedService.class, ComponentTargetClassScopedService.class)) {
            SpringContextRegistry.registerContext(context);
            ScopedApi interfaceProxy = context.getBean(ScopedApi.class);
            ComponentTargetClassScopedService targetClassProxy =
                    context.getBean(ComponentTargetClassScopedService.class);

            int interfaceBefore = interfaceProxy.sequence();
            int targetClassBefore = targetClassProxy.sequence();

            SpringBeanRefresher.refreshForClasses(List.of(
                    ComponentInterfaceScopedService.class, ComponentTargetClassScopedService.class));
            SpringCacheRefresher.refreshForClasses(List.of(
                    ComponentInterfaceScopedService.class, ComponentTargetClassScopedService.class));

            assertTrue(hasScopedTarget(context, "ComponentInterfaceScopedService"),
                    "INTERFACES 目标 Bean 应保留: " + List.of(context.getBeanDefinitionNames()));
            assertTrue(hasScopedTarget(context, "ComponentTargetClassScopedService"),
                    "TARGET_CLASS 目标 Bean 应保留: " + List.of(context.getBeanDefinitionNames()));
            assertTrue(hasBeanEndingWith(context, "ComponentInterfaceScopedService"),
                    "INTERFACES 代理 Bean 应保留: " + List.of(context.getBeanDefinitionNames()));
            assertTrue(hasBeanEndingWith(context, "ComponentTargetClassScopedService"),
                    "TARGET_CLASS 代理 Bean 应保留: " + List.of(context.getBeanDefinitionNames()));
            assertSame(interfaceProxy, context.getBean(ScopedApi.class),
                    "INTERFACES 作用域代理单例应在刷新后保持稳定");
            assertSame(targetClassProxy, context.getBean(ComponentTargetClassScopedService.class),
                    "TARGET_CLASS 作用域代理单例应在刷新后保持稳定");
            assertNotEquals(interfaceBefore, interfaceProxy.sequence(), "旧代理引用应继续解析新目标 Bean");
            assertNotEquals(targetClassBefore, targetClassProxy.sequence(), "旧代理引用应继续解析新目标 Bean");
            assertEquals("component-interface-scoped", interfaceProxy.kind());
            assertEquals("component-target-class-scoped", targetClassProxy.kind());
        }
    }

    // ------------------------------------------------------------------
    // 3. @Bean 方法上的 @Qualifier / @Order 元数据
    // ------------------------------------------------------------------

    interface Plugin {
        String id();
    }

    static class AlphaPlugin implements Plugin {
        @Override
        public String id() {
            return "alpha";
        }
    }

    static class BetaPlugin implements Plugin {
        @Override
        public String id() {
            return "beta";
        }
    }

    static class PluginConsumer {
        private final List<Plugin> ordered;
        private final Plugin secondary;

        PluginConsumer(List<Plugin> ordered, Plugin secondary) {
            this.ordered = ordered;
            this.secondary = secondary;
        }

        List<String> orderedIds() {
            return ordered.stream().map(Plugin::id).collect(Collectors.toList());
        }

        Plugin secondary() {
            return secondary;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class MetadataConfig {
        @Bean
        @Qualifier("primaryPlugin")
        @Order(1)
        Plugin alphaPlugin() {
            return new AlphaPlugin();
        }

        @Bean
        @Qualifier("secondaryPlugin")
        @Order(2)
        Plugin betaPlugin() {
            return new BetaPlugin();
        }

        @Bean
        PluginConsumer pluginConsumer(@Qualifier("primaryPlugin") Plugin alpha,
                                      @Qualifier("secondaryPlugin") Plugin beta,
                                      List<Plugin> ordered) {
            return new PluginConsumer(ordered, beta);
        }
    }

    @Test
    void beanMethodQualifierAndOrderMetadataSurviveConfigRefresh() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(MetadataConfig.class)) {
            SpringContextRegistry.registerContext(context);
            DefaultListableBeanFactory factory = (DefaultListableBeanFactory) context.getBeanFactory();
            assertMetadata(context, factory);
            Object alphaBefore = context.getBean("alphaPlugin");
            PluginConsumer consumerBefore = context.getBean(PluginConsumer.class);

            // 模拟 @Configuration 类重定义后的刷新：配置类与其 @Bean 产物全部重建
            SpringBeanRefresher.refreshForClasses(List.of(MetadataConfig.class));
            SpringCacheRefresher.refreshForClasses(List.of(MetadataConfig.class));

            assertNotSame(alphaBefore, context.getBean("alphaPlugin"), "@Bean 产物应随配置类刷新重建");
            PluginConsumer consumerAfter = context.getBean(PluginConsumer.class);
            assertNotSame(consumerBefore, consumerAfter, "依赖 @Bean 产物的消费者应随之重建");
            assertMetadata(context, factory);
        }
    }

    private static boolean hasScopedTarget(AnnotationConfigApplicationContext context, String classSimpleName) {
        for (String name : context.getBeanDefinitionNames()) {
            if (name.startsWith("scopedTarget.") && name.endsWith(classSimpleName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBeanEndingWith(AnnotationConfigApplicationContext context, String classSimpleName) {
        for (String name : context.getBeanDefinitionNames()) {
            if (!name.startsWith("scopedTarget.") && name.endsWith(classSimpleName)) {
                return true;
            }
        }
        return false;
    }

    private static void assertMetadata(AnnotationConfigApplicationContext context,
                                       DefaultListableBeanFactory factory) {
        PluginConsumer consumer = context.getBean(PluginConsumer.class);
        assertEquals(List.of("alpha", "beta"), consumer.orderedIds(),
                "List 注入应按 @Bean 方法上的 @Order 排序");
        assertEquals("beta", consumer.secondary().id(), "构造器 @Qualifier 应匹配到 betaPlugin");
        assertEquals("alpha", BeanFactoryAnnotationUtils
                        .qualifiedBeanOfType(factory, Plugin.class, "primaryPlugin").id(),
                "@Bean 方法上的 @Qualifier 应可被按限定符解析");
        assertEquals("beta", BeanFactoryAnnotationUtils
                        .qualifiedBeanOfType(factory, Plugin.class, "secondaryPlugin").id(),
                "@Bean 方法上的 @Qualifier 应可被按限定符解析");
        assertTrue(context.getBean("alphaPlugin") instanceof AlphaPlugin);
        assertTrue(context.getBean("betaPlugin") instanceof BetaPlugin);
        assertEquals(1, factory.getOrder("alphaPlugin"), "@Bean 方法上的 @Order 应被工厂识别");
        assertEquals(2, factory.getOrder("betaPlugin"), "@Bean 方法上的 @Order 应被工厂识别");
    }
}
