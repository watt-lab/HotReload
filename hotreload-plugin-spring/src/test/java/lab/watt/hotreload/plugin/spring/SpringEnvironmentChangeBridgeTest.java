package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link SpringEnvironmentChangeBridge} 回归测试：使用真实 Spring 上下文 + 测试桩
 * {@code EnvironmentChangeEvent}（与 spring-cloud-context 同包名/同 getKeys 签名），
 * 验证配置中心发布变更键事件后，绑定这些键的 {@code @Value} / {@code @ConfigurationProperties}
 * Bean 按当前 Environment 重建，无关键/空键/无键事件不重建，重复安装与重复事件幂等，异常隔离。
 */
class SpringEnvironmentChangeBridgeTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    static class DemoValueBean {
        static final AtomicInteger CREATED = new AtomicInteger();
        final int sequence;
        @Value("${demo.greeting:default}")
        String greeting;

        DemoValueBean() {
            sequence = CREATED.incrementAndGet();
        }
    }

    @ConfigurationProperties(prefix = "demo.props")
    static class DemoPropsBean {
        static final AtomicInteger CREATED = new AtomicInteger();
        final int sequence;
        String name;

        DemoPropsBean() {
            sequence = CREATED.incrementAndGet();
        }
    }

    static class UnrelatedBean {
        static final AtomicInteger CREATED = new AtomicInteger();
        final int sequence;

        UnrelatedBean() {
            sequence = CREATED.incrementAndGet();
        }
    }

    /** 模拟 Spring Boot 的配置绑定：创建 @ConfigurationProperties Bean 时按当前 Environment 绑定。 */
    static class DemoBindingPostProcessor implements BeanPostProcessor {
        private final Environment environment;

        DemoBindingPostProcessor(Environment environment) {
            this.environment = environment;
        }

        @Override
        public Object postProcessBeforeInitialization(Object bean, String beanName) {
            if (bean instanceof DemoPropsBean props) {
                props.name = environment.getProperty("demo.props.name");
            }
            return bean;
        }
    }

    static class FaultyEvent extends ApplicationEvent {
        FaultyEvent(Object source) {
            super(source);
        }

        public Set<String> getKeys() {
            throw new IllegalStateException("faulty event");
        }
    }

    static class NoKeysEvent extends ApplicationEvent {
        NoKeysEvent(Object source) {
            super(source);
        }
    }

    private static AnnotationConfigApplicationContext newContext() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean("demoValueBean", DemoValueBean.class);
        context.registerBean("demoPropsBean", DemoPropsBean.class);
        context.registerBean("unrelatedBean", UnrelatedBean.class);
        context.getBeanFactory().addBeanPostProcessor(new DemoBindingPostProcessor(context.getEnvironment()));
        context.refresh();
        return context;
    }

    private static void addConfigCenter(AnnotationConfigApplicationContext context,
                                        Map<String, Object> backing) {
        context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("config-center", backing));
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void environmentChangeEventRebuildsValueAndConfigurationPropertiesBeans() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            SpringContextRegistry.registerContext(context);
            DemoValueBean oldValue = context.getBean(DemoValueBean.class);
            DemoPropsBean oldProps = context.getBean(DemoPropsBean.class);
            UnrelatedBean unrelated = context.getBean(UnrelatedBean.class);
            assertEquals("default", oldValue.greeting);
            assertNull(oldProps.name);

            Map<String, Object> center = new HashMap<>();
            center.put("demo.greeting", "from-nacos");
            center.put("demo.props.name", "nacos-name");
            addConfigCenter(context, center);

            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting", "demo.props.name")));

            DemoValueBean newValue = context.getBean(DemoValueBean.class);
            DemoPropsBean newProps = context.getBean(DemoPropsBean.class);
            assertNotSame(oldValue, newValue);
            assertEquals("from-nacos", newValue.greeting);
            assertNotSame(oldProps, newProps);
            assertEquals("nacos-name", newProps.name);
            // 未绑定这些键的 Bean 不受影响
            assertSame(unrelated, context.getBean(UnrelatedBean.class));
        }
    }

    @Test
    void ignoresEventsWithoutKeysOrWithUnrelatedKeys() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            SpringContextRegistry.registerContext(context);
            Map<String, Object> center = new HashMap<>();
            center.put("demo.greeting", "changed");
            addConfigCenter(context, center);
            DemoValueBean before = context.getBean(DemoValueBean.class);
            DemoPropsBean beforeProps = context.getBean(DemoPropsBean.class);

            context.publishEvent(new EnvironmentChangeEvent(Set.of("some.other.key")));
            context.publishEvent(new EnvironmentChangeEvent(Set.of()));
            context.publishEvent(new EnvironmentChangeEvent(context, null));
            context.publishEvent(new NoKeysEvent(context));

            assertSame(before, context.getBean(DemoValueBean.class));
            assertSame(beforeProps, context.getBean(DemoPropsBean.class));
            assertEquals("default", before.greeting);
            assertNull(beforeProps.name);

            // 命中变更键才重建；未命中 @ConfigurationProperties 前缀的 Bean 保持不变
            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting")));
            DemoValueBean after = context.getBean(DemoValueBean.class);
            assertNotSame(before, after);
            assertEquals("changed", after.greeting);
            assertSame(beforeProps, context.getBean(DemoPropsBean.class));
        }
    }

    @Test
    void installIsIdempotentAndRepeatedEventsRebuildOncePerEvent() {
        try (AnnotationConfigApplicationContext context = newContext()) {
            SpringContextRegistry.registerContext(context);
            SpringContextRegistry.registerContext(context);
            SpringEnvironmentChangeBridge.install(context);
            SpringEnvironmentChangeBridge.install("not-a-context");
            SpringEnvironmentChangeBridge.install(null);

            Map<String, Object> center = new HashMap<>();
            center.put("demo.greeting", "v1");
            addConfigCenter(context, center);
            int before = DemoValueBean.CREATED.get();

            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting")));
            assertEquals(before + 1, DemoValueBean.CREATED.get());
            DemoValueBean first = context.getBean(DemoValueBean.class);
            assertEquals("v1", first.greeting);

            center.put("demo.greeting", "v2");
            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting")));
            assertEquals(before + 2, DemoValueBean.CREATED.get());
            DemoValueBean second = context.getBean(DemoValueBean.class);
            assertNotSame(first, second);
            assertEquals("v2", second.greeting);

            // 同一事件再来一次：结果幂等（仍为 v2），监听器只装一份 → 每次事件只重建一次
            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting")));
            assertEquals(before + 3, DemoValueBean.CREATED.get());
            assertEquals("v2", context.getBean(DemoValueBean.class).greeting);
        }
    }

    @Test
    void unregisteredContextIsNotListenedAndFaultyEventsAreIsolated() {
        // 未注册控制器：不安装监听器，事件不触发重建
        try (AnnotationConfigApplicationContext context = newContext()) {
            Map<String, Object> center = new HashMap<>();
            center.put("demo.greeting", "v1");
            addConfigCenter(context, center);
            DemoValueBean before = context.getBean(DemoValueBean.class);

            context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting")));

            assertSame(before, context.getBean(DemoValueBean.class));
            assertEquals("default", before.greeting);
        }

        // 已注册上下文：异常事件被隔离，不影响后续正常事件
        try (AnnotationConfigApplicationContext context = newContext()) {
            SpringContextRegistry.registerContext(context);
            Map<String, Object> center = new HashMap<>();
            center.put("demo.greeting", "v2");
            addConfigCenter(context, center);
            DemoValueBean before = context.getBean(DemoValueBean.class);

            assertDoesNotThrow(() -> context.publishEvent(new FaultyEvent(context)));
            assertSame(before, context.getBean(DemoValueBean.class));

            assertDoesNotThrow(() -> context.publishEvent(new EnvironmentChangeEvent(Set.of("demo.greeting"))));
            DemoValueBean after = context.getBean(DemoValueBean.class);
            assertNotSame(before, after);
            assertEquals("v2", after.greeting);
        }

        // 空输入安全
        assertDoesNotThrow(() -> {
            SpringEnvironmentChangeBridge.install(null);
            SpringEnvironmentChangeBridge.install("not-a-context");
            SpringContextRegistry.registerContext(null);
            SpringContextRegistry.registerContext("not-a-context");
            SpringConfigRefresher.refreshForChangedKeys(null);
            SpringConfigRefresher.refreshForChangedKeys(List.of());
            SpringConfigRefresher.refreshForChangedKeys(List.of("", "  "));
        });
    }
}
