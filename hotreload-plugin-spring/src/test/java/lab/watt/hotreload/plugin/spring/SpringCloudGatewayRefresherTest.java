package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringCloudGatewayRefresher} 回归测试：验证 gateway 配置变更时原地重绑
 * {@code GatewayProperties}（不销毁 Bean / 路由链）并发布 {@code RefreshRoutesEvent}，
 * 以及旧前缀到 Spring Cloud Gateway 5 新前缀的镜像。
 */
class SpringCloudGatewayRefresherTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    static class RouteLocatorBean {
        private final GatewayProperties properties;

        RouteLocatorBean(GatewayProperties properties) {
            this.properties = properties;
        }

        String currentUri() {
            return properties.getUri();
        }
    }

    /**
     * 模拟 Spring Boot 的配置绑定：调用 postProcessBeforeInitialization 时按当前 Environment
     * 重新读取 gateway 路由 uri 写回 GatewayProperties。
     */
    static class TestBindingPostProcessor extends ConfigurationPropertiesBindingPostProcessor {
        private final Environment environment;
        final AtomicInteger rebinds = new AtomicInteger();

        TestBindingPostProcessor(Environment environment) {
            this.environment = environment;
        }

        @Override
        public Object postProcessBeforeInitialization(Object bean, String beanName) {
            if (bean instanceof GatewayProperties properties) {
                properties.setUri(environment.getProperty("spring.cloud.gateway.routes[0].uri"));
                rebinds.incrementAndGet();
            }
            return bean;
        }
    }

    @Configuration
    static class GatewayTestConfig {
        @Bean
        GatewayProperties gatewayProperties() {
            return new GatewayProperties();
        }

        @Bean
        RouteLocatorBean routeLocator(GatewayProperties gatewayProperties) {
            return new RouteLocatorBean(gatewayProperties);
        }

        @Bean
        TestBindingPostProcessor bindingPostProcessor(Environment environment) {
            return new TestBindingPostProcessor(environment);
        }
    }

    @ConfigurationProperties("spring.cloud.gateway.server.webflux")
    static class NewPrefixPropertiesBean {
        @Value("${spring.cloud.gateway.server.webflux.routes[0].uri:}")
        String uri;
    }

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void detectsGatewayKeysForLegacyAndNewPrefix() {
        assertTrue(SpringCloudGatewayRefresher.affectsRoutes(List.of("spring.cloud.gateway.routes[0].uri")));
        assertTrue(SpringCloudGatewayRefresher.affectsRoutes(
                List.of("spring.cloud.gateway.server.webflux.routes[0].id")));
        assertTrue(SpringCloudGatewayRefresher.affectsRoutes(List.of("spring.cloud.gateway")));
        assertFalse(SpringCloudGatewayRefresher.affectsRoutes(
                List.of("server.port", "spring.datasource.url", "spring.cloud.gatewayx.foo")));
        assertFalse(SpringCloudGatewayRefresher.affectsRoutes(List.of()));
    }

    @Test
    void mirrorsLegacyPrefixKeysForGateway5() {
        Map<String, String> legacy = new LinkedHashMap<>();
        legacy.put("spring.cloud.gateway.routes[0].uri", "http://a");
        legacy.put("spring.cloud.gateway.server.webflux.routes[1].uri", "http://b");
        legacy.put("server.port", "8080");
        Map<String, String> mirrored = SpringCloudGatewayRefresher.withLegacyPrefixMirrored(legacy);

        assertEquals("http://a", mirrored.get("spring.cloud.gateway.server.webflux.routes[0].uri"));
        assertEquals("http://b", mirrored.get("spring.cloud.gateway.server.webflux.routes[1].uri"));
        assertFalse(mirrored.containsKey("spring.cloud.gateway.server.webflux.server.port"));
        assertEquals("http://a", mirrored.get("spring.cloud.gateway.routes[0].uri"));
        assertEquals(4, mirrored.size());

        Map<String, String> onlyNew = Map.of(
                "spring.cloud.gateway.server.webflux.routes[0].uri", "http://new");
        assertSame(onlyNew, SpringCloudGatewayRefresher.withLegacyPrefixMirrored(onlyNew));
    }

    @Test
    void rebindsInPlaceAndPublishesRefreshRoutesEvent(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("gateway-refresh-a.yml");
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(GatewayTestConfig.class)) {
            List<Object> events = new CopyOnWriteArrayList<>();
            context.addApplicationListener(event -> {
                if (event instanceof RefreshRoutesEvent) {
                    events.add(event);
                }
            });
            SpringContextRegistry.registerContext(context);

            GatewayProperties properties = context.getBean(GatewayProperties.class);
            RouteLocatorBean locator = context.getBean(RouteLocatorBean.class);
            TestBindingPostProcessor binding = context.getBean(TestBindingPostProcessor.class);
            properties.setUri("http://initial");
            assertEquals("http://initial", locator.currentUri());
            assertEquals(0, events.size());

            Files.writeString(file, "spring:\n  cloud:\n    gateway:\n      routes:\n"
                    + "        - id: demo\n          uri: http://localhost:8081\n");
            SpringConfigRefresher.refresh(List.of(file));

            assertEquals(1, events.size());
            assertSame(context, ((RefreshRoutesEvent) events.get(0)).getSource());
            // Bean 原地重绑：GatewayProperties 与依赖它的路由 Bean 都不被销毁重建
            assertSame(properties, context.getBean(GatewayProperties.class));
            assertSame(locator, context.getBean(RouteLocatorBean.class));
            assertEquals(1, binding.rebinds.get());
            assertEquals("http://localhost:8081", properties.getUri());
            assertEquals("http://localhost:8081", locator.currentUri());

            Files.writeString(file, "spring:\n  cloud:\n    gateway:\n      routes:\n"
                    + "        - id: demo\n          uri: http://localhost:8082\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals(2, events.size());
            assertEquals(2, binding.rebinds.get());
            assertEquals("http://localhost:8082", locator.currentUri());
            assertSame(properties, context.getBean(GatewayProperties.class));

            // 无关配置变更不触发 gateway 重绑/事件
            Path other = directory.resolve("gateway-other-a.yml");
            Files.writeString(other, "demo:\n  foo: bar\n");
            SpringConfigRefresher.refresh(List.of(other));
            assertEquals(2, events.size());
            assertEquals(2, binding.rebinds.get());
            assertEquals("http://localhost:8082", locator.currentUri());

            // 删除配置文件：路由键被删除同样触发重绑（uri 回退为空）并发布事件
            Files.delete(file);
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals(3, events.size());
            assertEquals(3, binding.rebinds.get());
            assertNull(properties.getUri());
            assertSame(locator, context.getBean(RouteLocatorBean.class));
        }
    }

    @Test
    void legacyPrefixYamlRefreshesNewPrefixBinding(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("gateway-refresh-b.yml");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            List<Object> events = new CopyOnWriteArrayList<>();
            context.addApplicationListener(event -> {
                if (event instanceof RefreshRoutesEvent) {
                    events.add(event);
                }
            });
            context.registerBean("newPrefixProperties", NewPrefixPropertiesBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Files.writeString(file, "spring:\n  cloud:\n    gateway:\n      routes:\n"
                    + "        - id: legacy\n          uri: http://legacy:8080\n");
            SpringConfigRefresher.refresh(List.of(file));

            NewPrefixPropertiesBean bean = context.getBean(NewPrefixPropertiesBean.class);
            assertNotNull(bean);
            assertEquals("http://legacy:8080", bean.uri);
            assertEquals(1, events.size());
        }
    }
}
