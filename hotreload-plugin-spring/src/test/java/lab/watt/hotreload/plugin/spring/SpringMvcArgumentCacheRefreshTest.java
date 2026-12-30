package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.method.annotation.RequestParamMethodArgumentResolver;
import org.springframework.web.method.support.HandlerMethodArgumentResolverComposite;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class SpringMvcArgumentCacheRefreshTest {

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfig {
    }

    @RestController
    static class ItemController {

        @GetMapping("/items/{id}")
        public String item(@PathVariable("id") long id, @RequestParam("name") String name) {
            return id + ":" + name;
        }
    }

    @Test
    void clearsArgumentResolverCachesAndRepopulatesOnNextRequest() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(WebConfig.class, ItemController.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            assertRequest(mvc);

            RequestMappingHandlerAdapter adapter = context.getBean(RequestMappingHandlerAdapter.class);
            Object composite = SpringFieldSupport.readField(adapter, "argumentResolvers");
            assertNotNull(composite, "RequestMappingHandlerAdapter.argumentResolvers 应存在");
            Map<?, ?> argumentResolverCache = mapOf(composite, "argumentResolverCache");
            List<Map<?, ?>> namedValueCaches = namedValueCachesOf(composite);
            assertFalse(argumentResolverCache.isEmpty(), "请求后 argumentResolverCache 应非空");
            assertFalse(namedValueCaches.isEmpty(), "应找到 AbstractNamedValueMethodArgumentResolver 实现");
            assertTrue(namedValueCaches.stream().anyMatch(cache -> !cache.isEmpty()),
                    "请求后 namedValueInfoCache 应非空");

            SpringCacheRefresher.refreshForClasses(List.of(ItemController.class));

            assertTrue(argumentResolverCache.isEmpty(), "刷新后 argumentResolverCache 应被清空");
            for (Map<?, ?> cache : namedValueCaches) {
                assertTrue(cache.isEmpty(), "刷新后 namedValueInfoCache 应被清空");
            }

            assertRequest(mvc);
            assertFalse(argumentResolverCache.isEmpty(), "再次请求后 argumentResolverCache 应重新填充");
            assertTrue(namedValueCaches.stream().anyMatch(cache -> !cache.isEmpty()),
                    "再次请求后 namedValueInfoCache 应重新填充");
        }
    }

    @Test
    void clearsCachesOnStandaloneResolverAndCompositeBeans() {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(WebConfig.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            RequestParamMethodArgumentResolver resolver = new RequestParamMethodArgumentResolver(false);
            HandlerMethodArgumentResolverComposite composite = new HandlerMethodArgumentResolverComposite();
            context.getBeanFactory().registerSingleton("standaloneArgumentResolver", resolver);
            context.getBeanFactory().registerSingleton("standaloneArgumentResolverComposite", composite);
            Map<?, ?> namedValueInfoCache = mapOf(resolver, "namedValueInfoCache");
            Map<?, ?> argumentResolverCache = mapOf(composite, "argumentResolverCache");
            rawPut(namedValueInfoCache, "marker", "marker");
            rawPut(argumentResolverCache, "marker", "marker");
            assertFalse(namedValueInfoCache.isEmpty());
            assertFalse(argumentResolverCache.isEmpty());

            SpringCacheRefresher.refreshForClasses(List.of(ItemController.class));

            assertTrue(namedValueInfoCache.isEmpty(), "独立 Bean 的 namedValueInfoCache 应被清空");
            assertTrue(argumentResolverCache.isEmpty(), "独立 Bean 的 argumentResolverCache 应被清空");
        }
    }

    private static void assertRequest(MockMvc mvc) throws Exception {
        String content = mvc.perform(get("/items/7").param("name", "abc"))
                .andReturn().getResponse().getContentAsString();
        assertEquals("7:abc", content);
    }

    private static List<Map<?, ?>> namedValueCachesOf(Object composite) {
        List<Map<?, ?>> caches = new ArrayList<>();
        Object resolvers = SpringFieldSupport.readField(composite, "argumentResolvers");
        assertNotNull(resolvers, "HandlerMethodArgumentResolverComposite.argumentResolvers 应存在");
        assertTrue(resolvers instanceof Iterable<?>, "argumentResolvers 应为 Iterable");
        for (Object resolver : (Iterable<?>) resolvers) {
            if (resolver == null) {
                continue;
            }
            Object cache = SpringFieldSupport.readField(resolver, "namedValueInfoCache");
            if (cache instanceof Map<?, ?> map) {
                caches.add(map);
            }
        }
        return caches;
    }

    private static Map<?, ?> mapOf(Object target, String fieldName) {
        Object value = SpringFieldSupport.readField(target, fieldName);
        assertNotNull(value, "field " + fieldName + " should exist on " + target.getClass().getName());
        assertTrue(value instanceof Map<?, ?>, "field " + fieldName + " should be a Map");
        return (Map<?, ?>) value;
    }

    @SuppressWarnings("unchecked")
    private static void rawPut(Map<?, ?> map, Object key, Object value) {
        ((Map<Object, Object>) map).put(key, value);
    }
}
