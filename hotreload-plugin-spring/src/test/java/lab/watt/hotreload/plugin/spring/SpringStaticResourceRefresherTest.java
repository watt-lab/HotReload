package lab.watt.hotreload.plugin.spring;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.CachingResourceTransformer;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.servlet.resource.ResourceResolver;
import org.springframework.web.servlet.resource.ResourceTransformer;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.ResourceUrlProvider;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringStaticResourceRefresherTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1. 真实 Spring Web 上下文：清缓存后浏览器可拿到新内容
    // ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class StaticResourceConfig implements WebMvcConfigurer {

        static volatile Path resourceDir;

        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/static/**")
                    .addResourceLocations(resourceDir.toUri().toString())
                    .setUseLastModified(false)
                    .resourceChain(true)
                    .addTransformer(new ContentFreezingTransformer());
        }
    }

    /**
     * 模拟真实资源链中的转换器（如 CssLinkResourceTransformer）：把读取到的内容固化为内存资源，
     * 使 CachingResourceTransformer 缓存的是旧字节，便于观察缓存导致的旧内容。
     */
    static class ContentFreezingTransformer implements ResourceTransformer {
        @Override
        public Resource transform(HttpServletRequest request, Resource resource,
                                  ResourceTransformerChain transformerChain) throws IOException {
            Resource transformed = transformerChain.transform(request, resource);
            try (InputStream in = transformed.getInputStream()) {
                return new ByteArrayResource(in.readAllBytes(), transformed.getFilename());
            }
        }
    }

    @Test
    void refreshesStaticResourceServedBySpringMvc() throws Exception {
        Path js = tempDir.resolve("hello.js");
        Files.writeString(js, "old-js");
        Path css = tempDir.resolve("style.CSS");
        Files.writeString(css, "old-css");

        try (AnnotationConfigWebApplicationContext context = startWebContext(tempDir)) {
            MockServletContext servletContext = new MockServletContext();
            ResourceHttpRequestHandler handler = staticResourceHandler(context);
            CachingResourceResolver resolver = findResolver(handler);
            CachingResourceTransformer transformer = findTransformer(handler);
            Cache resolverCache = resolver.getCache();
            Cache transformerCache = transformer.getCache();

            assertTrue(nativeEntries(resolverCache).isEmpty());
            assertEquals("old-js", fetch(handler, servletContext, "/static/hello.js", "/hello.js"));
            assertFalse(nativeEntries(resolverCache).isEmpty());
            assertFalse(nativeEntries(transformerCache).isEmpty());

            // 第二次请求命中缓存
            assertEquals("old-js", fetch(handler, servletContext, "/static/hello.js", "/hello.js"));

            // 文件已改但未触发刷新：仍返回缓存中的旧内容
            Files.writeString(js, "new-js");
            assertEquals("old-js", fetch(handler, servletContext, "/static/hello.js", "/hello.js"));

            SpringStaticResourceRefresher.refresh(List.of(js));

            assertTrue(nativeEntries(resolverCache).isEmpty());
            assertTrue(nativeEntries(transformerCache).isEmpty());
            assertEquals("new-js", fetch(handler, servletContext, "/static/hello.js", "/hello.js"));

            // 大写扩展名（.CSS）同样触发清理
            assertEquals("old-css", fetch(handler, servletContext, "/static/style.CSS", "/style.CSS"));
            assertFalse(nativeEntries(resolverCache).isEmpty());
            Files.writeString(css, "new-css");
            assertEquals("old-css", fetch(handler, servletContext, "/static/style.CSS", "/style.CSS"));
            SpringStaticResourceRefresher.refresh(List.of(css));
            assertEquals("new-css", fetch(handler, servletContext, "/static/style.CSS", "/style.CSS"));
        }
    }

    @Test
    void doesNotClearCacheForNonStaticResources() throws Exception {
        Path js = tempDir.resolve("app.js");
        Files.writeString(js, "old-app");

        try (AnnotationConfigWebApplicationContext context = startWebContext(tempDir)) {
            MockServletContext servletContext = new MockServletContext();
            ResourceHttpRequestHandler handler = staticResourceHandler(context);
            Cache resolverCache = findResolver(handler).getCache();

            assertEquals("old-app", fetch(handler, servletContext, "/static/app.js", "/app.js"));
            assertFalse(nativeEntries(resolverCache).isEmpty());

            Files.writeString(js, "new-app");
            List<Path> nonStatic = List.of(
                    tempDir.resolve("application.properties"),
                    tempDir.resolve("App.class"),
                    tempDir.resolve("mvc.xml"));
            for (Path path : nonStatic) {
                SpringStaticResourceRefresher.refresh(List.of(path));
                assertFalse(nativeEntries(resolverCache).isEmpty(),
                        "非静态资源不应清理缓存: " + path);
                assertEquals("old-app", fetch(handler, servletContext, "/static/app.js", "/app.js"),
                        "非静态资源不应使缓存失效: " + path);
            }
        }
    }

    // ------------------------------------------------------------------
    // 2. 扩展名匹配
    // ------------------------------------------------------------------

    @Test
    void matchesStaticResourceExtensionsCaseInsensitively() {
        String[] staticNames = {
                "index.html", "INDEX.HTML", "page.htm", "app.js", "APP.JS", "style.css", "THEME.CSS",
                "logo.png", "photo.JPG", "photo.jpeg", "anim.GIF", "icon.svg", "favicon.ICO",
                "font.woff", "font.woff2", "font.ttf", "bundle.js.map"
        };
        for (String name : staticNames) {
            assertTrue(SpringStaticResourceRefresher.isStaticResource(Path.of("static", name)), name);
        }

        String[] nonStaticNames = {
                "application.properties", "App.class", "mvc.xml", "data.json", "script.js.bak",
                "notes.txt", "style.css.map.gz", "README"
        };
        for (String name : nonStaticNames) {
            assertFalse(SpringStaticResourceRefresher.isStaticResource(Path.of("config", name)), name);
        }

        assertFalse(SpringStaticResourceRefresher.isStaticResource(null));
        assertFalse(SpringStaticResourceRefresher.containsStaticResource(null));
        assertFalse(SpringStaticResourceRefresher.containsStaticResource(List.of()));
        assertTrue(SpringStaticResourceRefresher.containsStaticResource(
                List.of(Path.of("a.properties"), Path.of("b.JS"))));
    }

    // ------------------------------------------------------------------
    // 3. 无上下文 / 无 Web Bean 安全跳过
    // ------------------------------------------------------------------

    static class PlainBean {
    }

    @Configuration(proxyBeanMethods = false)
    static class PlainConfig {
        @Bean
        PlainBean plainBean() {
            return new PlainBean();
        }
    }

    @Test
    void skipsSafelyWithoutContextsOrWebBeans() {
        closeAllActiveContexts();

        assertDoesNotThrow(() -> SpringStaticResourceRefresher.refresh(List.of(Path.of("app.js"))));
        assertDoesNotThrow(() -> SpringStaticResourceRefresher.refresh(null));
        assertDoesNotThrow(() -> SpringStaticResourceRefresher.refresh(List.of()));

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(PlainConfig.class)) {
            SpringContextRegistry.registerContext(context);
            assertDoesNotThrow(() -> SpringStaticResourceRefresher.refresh(List.of(Path.of("app.js"))));
            assertTrue(context.isActive());
        }
    }

    // ------------------------------------------------------------------
    // 4. 单 Bean 异常隔离
    // ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    static class BrokenBeansConfig {

        @Bean
        ResourceUrlProvider failingResourceUrlProvider() {
            return new ResourceUrlProvider() {
                @Override
                public Map<String, ResourceHttpRequestHandler> getHandlerMap() {
                    throw new IllegalStateException("boom-handler-map");
                }
            };
        }

        @Bean
        CachingResourceResolver failingResolver() {
            return new CachingResourceResolver(new ConcurrentMapCache("failing")) {
                @Override
                public Cache getCache() {
                    throw new IllegalStateException("boom-cache");
                }
            };
        }

        @Bean
        CachingResourceResolver goodResolver() {
            return new CachingResourceResolver(new ConcurrentMapCache("good-resolver"));
        }

        @Bean
        CachingResourceTransformer goodTransformer() {
            return new CachingResourceTransformer(new ConcurrentMapCache("good-transformer"));
        }
    }

    @Test
    void isolatesFailedBeansAndStillClearsOthers() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(BrokenBeansConfig.class)) {
            SpringContextRegistry.registerContext(context);
            CachingResourceResolver goodResolver = context.getBean("goodResolver", CachingResourceResolver.class);
            CachingResourceTransformer goodTransformer =
                    context.getBean("goodTransformer", CachingResourceTransformer.class);
            goodResolver.getCache().put("resolvedResource:app.js", "stale");
            goodTransformer.getCache().put("app.js", "stale");
            assertNotNull(goodResolver.getCache().get("resolvedResource:app.js"));
            assertNotNull(goodTransformer.getCache().get("app.js"));

            assertDoesNotThrow(() -> SpringStaticResourceRefresher.refresh(List.of(Path.of("app.js"))));

            assertNull(goodResolver.getCache().get("resolvedResource:app.js"));
            assertNull(goodTransformer.getCache().get("app.js"));
            assertTrue(context.isActive());
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private AnnotationConfigWebApplicationContext startWebContext(Path dir) {
        StaticResourceConfig.resourceDir = dir;
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(StaticResourceConfig.class);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    private static ResourceHttpRequestHandler staticResourceHandler(AnnotationConfigWebApplicationContext context) {
        ResourceUrlProvider urlProvider = context.getBean(ResourceUrlProvider.class);
        assertFalse(urlProvider.getHandlerMap().isEmpty(), "ResourceUrlProvider 应自动发现静态资源 handler");
        Object handler = urlProvider.getHandlerMap().values().iterator().next();
        assertTrue(handler instanceof ResourceHttpRequestHandler);
        return (ResourceHttpRequestHandler) handler;
    }

    private static CachingResourceResolver findResolver(ResourceHttpRequestHandler handler) {
        for (ResourceResolver resolver : handler.getResourceResolvers()) {
            if (resolver instanceof CachingResourceResolver caching) {
                return caching;
            }
        }
        throw new AssertionError("未找到 CachingResourceResolver: " + handler.getResourceResolvers());
    }

    private static CachingResourceTransformer findTransformer(ResourceHttpRequestHandler handler) {
        for (ResourceTransformer transformer : handler.getResourceTransformers()) {
            if (transformer instanceof CachingResourceTransformer caching) {
                return caching;
            }
        }
        throw new AssertionError("未找到 CachingResourceTransformer: " + handler.getResourceTransformers());
    }

    private static Map<?, ?> nativeEntries(Cache cache) {
        Object nativeCache = cache.getNativeCache();
        assertTrue(nativeCache instanceof Map<?, ?>, "Cache 底层应为 Map: " + nativeCache);
        return (Map<?, ?>) nativeCache;
    }

    private static String fetch(ResourceHttpRequestHandler handler, MockServletContext servletContext,
                                String requestUri, String pathWithinMapping) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(servletContext, "GET", requestUri);
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, pathWithinMapping);
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.handleRequest(request, response);
        return response.getContentAsString();
    }

    private static void closeAllActiveContexts() {
        for (ConfigurableApplicationContext context : SpringContextRegistry.getActiveContexts()) {
            try {
                context.close();
            } catch (Throwable ignored) {
                // 清理测试上下文失败不影响断言
            }
        }
    }
}
