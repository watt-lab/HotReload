package lab.watt.hotreload.plugin.spring;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.annotation.Order;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class SpringSecurityReloadTest {
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class Config {
        static boolean allow;
        static boolean fail;

        @Bean
        SecurityFilterChain appChain(HttpSecurity http) throws Exception {
            if (fail) throw new IllegalStateException("intentional rebuild failure");
            http.authorizeHttpRequests(auth -> {
                if (allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            });
            return http.build();
        }
    }

    @RestController
    static class Controller {
        @GetMapping("/protected") String protectedEndpoint() { return "ok"; }
        @GetMapping("/other") String otherEndpoint() { return "other"; }
    }

    static class ChainConsumer {
        final SecurityFilterChain chain;
        ChainConsumer(SecurityFilterChain chain) { this.chain = chain; }
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    static class ProxiedConfig {
        @Bean SecurityFilterChain appChain(HttpSecurity http) throws Exception {
            if (Config.fail) throw new IllegalStateException("intentional proxied rebuild failure");
            return http.authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class MixedConfig {
        @Bean String otherBean() {
            return Config.allow ? "other-true" : "other-false";
        }

        @Bean SecurityFilterChain appChain(HttpSecurity http) throws Exception {
            if (Config.fail) throw new IllegalStateException("intentional mixed rebuild failure");
            return http.authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    static class ChainDependency {
        boolean allow() {
            return Config.allow;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class ParameterizedConfig {
        static ChainDependency lastDependency;

        @Bean ChainDependency chainDependency() {
            return new ChainDependency();
        }

        @Bean SecurityFilterChain appChain(HttpSecurity http, ChainDependency dependency) throws Exception {
            if (Config.fail) throw new IllegalStateException("intentional parameterized rebuild failure");
            lastDependency = dependency;
            return http.authorizeHttpRequests(auth -> {
                if (dependency.allow()) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    @Configuration(proxyBeanMethods = true)
    @EnableWebMvc
    @EnableWebSecurity
    static class ProxiedParameterizedConfig {
        static ChainDependency lastDependency;

        @Bean ChainDependency chainDependency() {
            return new ChainDependency();
        }

        @Bean SecurityFilterChain appChain(HttpSecurity http, ChainDependency dependency) throws Exception {
            lastDependency = dependency;
            return http.authorizeHttpRequests(auth -> {
                if (dependency.allow()) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    static class MissingDependency {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class MissingParameterConfig {
        @Bean MissingDependency missingDependency() {
            return new MissingDependency();
        }

        @Bean SecurityFilterChain appChain(HttpSecurity http, MissingDependency dependency) throws Exception {
            return http.authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class FirstSecurityConfig {
        @Bean @Order(1) SecurityFilterChain protectedChain(HttpSecurity http) throws Exception {
            return http.securityMatcher("/protected").authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class SecondSecurityConfig {
        @Bean @Order(2) SecurityFilterChain fallbackChain(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class BaseSecurityConfig {
        @Bean SecurityFilterChain inheritedChain(HttpSecurity http) throws Exception {
            if (Config.fail) throw new IllegalStateException("intentional inherited rebuild failure");
            return http.authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class ChildSecurityConfig extends BaseSecurityConfig {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class MultipleChainsConfig {
        @Bean @Order(1) SecurityFilterChain protectedChain(HttpSecurity http) throws Exception {
            return http.securityMatcher("/protected").authorizeHttpRequests(auth -> {
                if (Config.allow) auth.anyRequest().permitAll();
                else auth.anyRequest().denyAll();
            }).build();
        }
        @Bean @Order(2) SecurityFilterChain fallbackChain(HttpSecurity http) throws Exception {
            if (Config.fail) throw new IllegalStateException("intentional fallback rebuild failure");
            return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
        }
    }

    @Test
    void switchesExistingFilterAndKeepsItWhenRebuildFails() throws Exception {
        Config.allow = true;
        Config.fail = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter existingFilter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(existingFilter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(existingFilter).build();
            Object chain = context.getBean("appChain");
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(Config.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Object activeChain = ((FilterChainProxy) SpringSecurityReloadGuard.unwrap(existingFilter)).getFilterChains().get(0);
            assertNotSame(chain, activeChain);
            assertSame(activeChain, SpringSecurityFilterState.resolveBean(context.getBeanFactory(), chain, SecurityFilterChain.class));
            assertSame(chain, SpringSecurityFilterState.resolveBean(new Object(), chain, SecurityFilterChain.class));
            assertSame(chain, SpringSecurityFilterState.resolveBean(context.getBeanFactory(), chain, String.class));
            if (Boolean.getBoolean("hotreload.agent.loaded")) {
                assertSame(activeChain, context.getBean("appChain"));
                assertSame(activeChain, context.getBean(SecurityFilterChain.class));
            } else {
                assertSame(chain, context.getBean("appChain"));
            }
            Config.allow = true;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(Config.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertSame(activeChain, SpringSecurityFilterState.resolveBean(context.getBeanFactory(), chain, SecurityFilterChain.class));
            Config.fail = false;
            SpringBeanRefresher.refreshForClasses(List.of(Config.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Object latestChain = ((FilterChainProxy) SpringSecurityReloadGuard.unwrap(existingFilter)).getFilterChains().get(0);
            assertNotSame(activeChain, latestChain);
            assertSame(latestChain, SpringSecurityFilterState.resolveBean(context.getBeanFactory(), chain, SecurityFilterChain.class));
            if (Boolean.getBoolean("hotreload.agent.loaded")) {
                assertSame(latestChain, context.getBean("appChain"));
                var factory = (DefaultListableBeanFactory) context.getBeanFactory();
                factory.registerBeanDefinition("lateConsumer", new RootBeanDefinition(ChainConsumer.class));
                assertSame(latestChain, context.getBean(ChainConsumer.class).chain);
                Config.allow = false;
                SpringBeanRefresher.refreshForClasses(List.of(Config.class));
                assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
                assertSame(latestChain, context.getBean("appChain"));
            }
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void replacesChainsForProxiedConfigurationAndRetainsThemOnFailure() throws Exception {
        Config.allow = true;
        Config.fail = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ProxiedConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter existingFilter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(existingFilter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(existingFilter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(ProxiedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.allow = true;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(ProxiedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.fail = false;
            SpringBeanRefresher.refreshForClasses(List.of(ProxiedConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void rebuildsChainAndRefreshesOtherBeansForMixedConfiguration() throws Exception {
        Config.allow = true;
        Config.fail = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(MixedConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals("other-true", context.getBean("otherBean"));
            Object oldOtherBean = context.getBean("otherBean");

            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(MixedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals("other-false", context.getBean("otherBean"));
            assertNotSame(oldOtherBean, context.getBean("otherBean"));

            // 链重建失败时保留当前生效的过滤链，但普通 @Bean 仍按 Bean 刷新机制更新
            Config.allow = true;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(MixedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals("other-true", context.getBean("otherBean"));
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void rebuildsChainWithExtraInjectableParameter() throws Exception {
        Config.allow = true;
        Config.fail = false;
        ParameterizedConfig.lastDependency = null;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ParameterizedConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            ChainDependency initialDependency = context.getBean(ChainDependency.class);
            assertSame(initialDependency, ParameterizedConfig.lastDependency);

            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(ParameterizedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            ChainDependency refreshedDependency = context.getBean(ChainDependency.class);
            assertNotSame(initialDependency, refreshedDependency);
            assertSame(refreshedDependency, ParameterizedConfig.lastDependency);

            Config.allow = true;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(ParameterizedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.fail = false;
            SpringBeanRefresher.refreshForClasses(List.of(ParameterizedConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            ParameterizedConfig.lastDependency = null;
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void rebuildsProxiedChainWithExtraInjectableParameter() throws Exception {
        Config.allow = true;
        ProxiedParameterizedConfig.lastDependency = null;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ProxiedParameterizedConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            ChainDependency initialDependency = context.getBean(ChainDependency.class);
            assertSame(initialDependency, ProxiedParameterizedConfig.lastDependency);

            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(ProxiedParameterizedConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            ChainDependency refreshedDependency = context.getBean(ChainDependency.class);
            assertNotSame(initialDependency, refreshedDependency);
            assertSame(refreshedDependency, ProxiedParameterizedConfig.lastDependency);
        } finally {
            ProxiedParameterizedConfig.lastDependency = null;
            Config.allow = false;
        }
    }

    @Test
    void refusesChainRebuildWhenExtraParameterCannotBeResolved() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(MissingParameterConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());

            var factory = (DefaultListableBeanFactory) context.getBeanFactory();
            if (factory.containsSingleton("missingDependency")) {
                factory.destroySingleton("missingDependency");
            }
            factory.removeBeanDefinition("missingDependency");

            Config.allow = false;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            PrintStream originalErr = System.err;
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                SpringBeanRefresher.refreshForClasses(List.of(MissingParameterConfig.class));
            } finally {
                System.setErr(originalErr);
            }
            String logs = captured.toString(StandardCharsets.UTF_8);
            assertTrue(logs.contains("cannot resolve parameter"), logs);
            assertTrue(logs.contains("restart required"), logs);
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
        }
    }

    @Test
    void rebuildsAllChainsAndKeepsOrderWhenOneConfigurationChanges() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(FirstSecurityConfig.class, SecondSecurityConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
            List<SecurityFilterChain> before = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(2, before.size());
            SecurityFilterChain protectedBefore = before.get(0);
            SecurityFilterChain fallbackBefore = before.get(1);

            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(FirstSecurityConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
            List<SecurityFilterChain> after = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(2, after.size());
            // 全量重建：两条链都换成新实例，@Order 顺序保持不变
            assertNotSame(protectedBefore, after.get(0));
            assertNotSame(fallbackBefore, after.get(1));

            // 手动注册的链（无 Bean 定义）：全量重建时保留并参与排序（无 @Order → 排最后）
            SecurityFilterChain extra = new SecurityFilterChain() {
                @Override public boolean matches(HttpServletRequest request) { return false; }
                @Override public List<Filter> getFilters() { return List.of(); }
            };
            context.getBeanFactory().registerSingleton("extraChain", extra);
            Config.allow = true;
            SpringBeanRefresher.refreshForClasses(List.of(FirstSecurityConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            List<SecurityFilterChain> rebuilt = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(3, rebuilt.size());
            assertSame(extra, rebuilt.get(2));
        } finally {
            Config.allow = false;
        }
    }

    @Test
    void rebuildsChainDeclaredInParentConfiguration() throws Exception {
        Config.allow = true;
        Config.fail = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ChildSecurityConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            String configBeanName = null;
            for (String name : context.getBeanFactory().getBeanDefinitionNames()) {
                BeanDefinition definition = context.getBeanFactory().getBeanDefinition(name);
                if ("inheritedChain".equals(definition.getFactoryMethodName())) {
                    configBeanName = definition.getFactoryBeanName();
                    break;
                }
            }
            assertNotNull(configBeanName);
            assertTrue(configBeanName.toLowerCase().contains("child"), configBeanName);

            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(ChildSecurityConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());

            Config.allow = true;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(ChildSecurityConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.fail = false;
            SpringBeanRefresher.refreshForClasses(List.of(ChildSecurityConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void replacesChainEvenWhenApplicationBeanDependsOnIt() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, Controller.class, ChainConsumer.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(Config.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            Object activeChain = ((FilterChainProxy) SpringSecurityReloadGuard.unwrap(filter)).getFilterChains().get(0);
            SecurityFilterChain consumerChain = context.getBean(ChainConsumer.class).chain;
            assertNotNull(consumerChain);
            if (Boolean.getBoolean("hotreload.agent.loaded")) {
                assertSame(activeChain, consumerChain);
            }
        } finally {
            Config.allow = false;
        }
    }

    @Test
    void replacesMultipleChainsWithoutChangingTheirOrder() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(MultipleChainsConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
            Config.allow = false;
            Config.fail = true;
            SpringBeanRefresher.refreshForClasses(List.of(MultipleChainsConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
            Config.fail = false;
            SpringBeanRefresher.refreshForClasses(List.of(MultipleChainsConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
            if (Boolean.getBoolean("hotreload.agent.loaded")) {
                var chains = ((FilterChainProxy) SpringSecurityReloadGuard.unwrap(filter)).getFilterChains();
                assertSame(chains.get(0), context.getBean("protectedChain"));
                assertSame(chains.get(1), context.getBean("fallbackChain"));
            }
            Config.allow = true;
            SpringBeanRefresher.refreshForClasses(List.of(MultipleChainsConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Test
    void includesManuallyRegisteredChainWhenRebuilding() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(MultipleChainsConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            SecurityFilterChain extra = new SecurityFilterChain() {
                @Override public boolean matches(HttpServletRequest request) { return false; }
                @Override public List<Filter> getFilters() { return List.of(); }
            };
            context.getBeanFactory().registerSingleton("extraChain", extra);
            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(MultipleChainsConfig.class));
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            List<SecurityFilterChain> chains = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(3, chains.size());
            assertSame(extra, chains.get(2));
        } finally {
            Config.allow = false;
        }
    }

    @Test
    void requestsRemainConsistentDuringReplacement() throws Exception {
        Config.allow = true;
        Config.fail = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(SpringSecurityReloadGuard.unwrap(filter));
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            var executor = Executors.newSingleThreadExecutor();
            try {
                var requests = executor.submit(() -> {
                    for (int i = 0; i < 100; i++) {
                        int status = mvc.perform(get("/protected")).andReturn().getResponse().getStatus();
                        if (status != 200 && status != 403) throw new AssertionError("unexpected status " + status);
                    }
                    return null;
                });
                for (int i = 0; i < 4; i++) {
                    Config.allow = i % 2 != 0;
                    SpringBeanRefresher.refreshForClasses(List.of(Config.class));
                }
                requests.get(20, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
            Config.fail = false;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ExtraChainConfig {
        @Bean @Order(2) SecurityFilterChain secondaryChain(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
        }
    }

    static class ToggleChain implements SecurityFilterChain, org.springframework.core.Ordered {
        private static final Filter PASS = (request, response, chain) -> chain.doFilter(request, response);
        static volatile int orderA = 1;
        static volatile int orderB = 2;
        private final int order;

        ToggleChain(boolean first) {
            this.order = first ? orderA : orderB;
        }

        @Override public boolean matches(HttpServletRequest request) { return true; }
        @Override public List<Filter> getFilters() { return List.of(PASS); }
        @Override public int getOrder() { return order; }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class OrderableConfig {
        @Bean SecurityFilterChain chainA(HttpSecurity http) { return new ToggleChain(true); }
        @Bean SecurityFilterChain chainB(HttpSecurity http) { return new ToggleChain(false); }
    }

    @Test
    void rebuildsWithAddedAndRemovedChainDefinitions() throws Exception {
        Config.allow = true;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(FirstSecurityConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(1, ((FilterChainProxy) proxy).getFilterChains().size());

            // 新增配置类：@Bean 定义同步后全量重建会把新链并入，并按 @Order 排到正确位置
            var factory = (DefaultListableBeanFactory) context.getBeanFactory();
            factory.registerBeanDefinition("extraChainConfig", new RootBeanDefinition(ExtraChainConfig.class));
            Config.allow = false;
            SpringBeanRefresher.refreshForClasses(List.of(ExtraChainConfig.class));
            List<SecurityFilterChain> chains = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(2, chains.size());
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/other")).andReturn().getResponse().getStatus());

            // 移除新增的链定义后重建：链列表回到 1 条
            factory.removeBeanDefinition("secondaryChain");
            factory.removeBeanDefinition("extraChainConfig");
            Config.allow = true;
            SpringBeanRefresher.refreshForClasses(List.of(FirstSecurityConfig.class));
            assertEquals(1, ((FilterChainProxy) proxy).getFilterChains().size());
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            Config.allow = false;
        }
    }

    @Test
    void reordersChainsWhenRuntimeOrderChanges() throws Exception {
        ToggleChain.orderA = 1;
        ToggleChain.orderB = 2;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(OrderableConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            assertEquals(2, ((FilterChainProxy) proxy).getFilterChains().size());

            ToggleChain.orderA = 3;
            ToggleChain.orderB = 1;
            SpringBeanRefresher.refreshForClasses(List.of(OrderableConfig.class));
            List<SecurityFilterChain> after = ((FilterChainProxy) proxy).getFilterChains();
            assertEquals(2, after.size());
            assertEquals(1, ((org.springframework.core.Ordered) after.get(0)).getOrder());
            assertEquals(3, ((org.springframework.core.Ordered) after.get(1)).getOrder());
        } finally {
            ToggleChain.orderA = 1;
            ToggleChain.orderB = 2;
        }
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    static class StaticChainConfig {
        static volatile boolean allow = false;

        @Bean
        static SecurityFilterChain staticChain(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> {
                if (allow) {
                    auth.anyRequest().permitAll();
                } else {
                    auth.anyRequest().denyAll();
                }
            }).build();
        }
    }

    @Test
    void rebuildsStaticFactoryMethodInProxiedConfig() throws Exception {
        StaticChainConfig.allow = false;
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(StaticChainConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());

            StaticChainConfig.allow = true;
            SpringBeanRefresher.refreshForClasses(List.of(StaticChainConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        } finally {
            StaticChainConfig.allow = false;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class ValueChainConfig {
        @Bean
        SecurityFilterChain valueChain(HttpSecurity http, @Value("${hr.security.allow:false}") boolean allow)
                throws Exception {
            return http.authorizeHttpRequests(auth -> {
                if (allow) {
                    auth.anyRequest().permitAll();
                } else {
                    auth.anyRequest().denyAll();
                }
            }).build();
        }
    }

    @Test
    void resolvesValueAnnotatedFactoryParameterOnRebuild() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("hr-test", java.util.Map.of("hr.security.allow", "false")));
            context.register(ValueChainConfig.class, Controller.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            Filter filter = context.getBean("springSecurityFilterChain", Filter.class);
            Object proxy = SpringSecurityReloadGuard.unwrap(filter);
            if (!Boolean.getBoolean("hotreload.agent.loaded")) {
                SpringSecurityFilterState.observe(proxy);
            }
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
            assertEquals(403, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());

            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("hr-test", java.util.Map.of("hr.security.allow", "true")));
            SpringBeanRefresher.refreshForClasses(List.of(ValueChainConfig.class));
            assertEquals(200, mvc.perform(get("/protected")).andReturn().getResponse().getStatus());
        }
    }
}
