package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringMessageSourceRefreshTest {

    static class PlainBean {
    }

    @Configuration(proxyBeanMethods = false)
    static class PlainConfig {
        @Bean
        PlainBean plainBean() {
            return new PlainBean();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ResourceBundleConfig {
        @Bean
        ResourceBundleMessageSource messageSource() {
            ResourceBundleMessageSource source = new ResourceBundleMessageSource();
            source.setBasename("messages");
            source.setFallbackToSystemLocale(false);
            return source;
        }
    }

    // ------------------------------------------------------------------
    // ResourceBundleMessageSource
    // ------------------------------------------------------------------

    @Test
    void resourceBundleMessageSourceReloadsBaseBundleAfterResourceChange() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-base-");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            Path file = dir.resolve("messages.properties");
            write(file, "greeting=Hello\nwelcome=Hello {0}\n");
            try (AnnotationConfigApplicationContext context = createContext(ResourceBundleConfig.class, loader)) {
                ResourceBundleMessageSource source = context.getBean(ResourceBundleMessageSource.class);
                assertEquals("Hello", source.getMessage("greeting", null, Locale.US));
                assertEquals("Hello Ada", source.getMessage("welcome", new Object[]{"Ada"}, Locale.US));

                Map<?, ?> cachedResourceBundles = mapOf(source, "cachedResourceBundles");
                Map<?, ?> cachedBundleMessageFormats = mapOf(source, "cachedBundleMessageFormats");
                assertFalse(cachedResourceBundles.isEmpty());
                assertFalse(cachedBundleMessageFormats.isEmpty());

                write(file, "greeting=Hi there\nwelcome=Hi {0}\n");
                SpringCacheRefresher.refreshMessageResources(List.of(file));

                assertTrue(cachedResourceBundles.isEmpty());
                assertTrue(cachedBundleMessageFormats.isEmpty());
                assertEquals("Hi there", source.getMessage("greeting", null, Locale.US));
                assertEquals("Hi Ada", source.getMessage("welcome", new Object[]{"Ada"}, Locale.US));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void resourceBundleMessageSourceReloadsLocalizedBundleAfterResourceChange() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-loc-");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            write(dir.resolve("messages.properties"), "greeting=Base\n");
            Path zh = dir.resolve("messages_zh_CN.properties");
            write(zh, "greeting=Old Chinese\n");
            try (AnnotationConfigApplicationContext context = createContext(ResourceBundleConfig.class, loader)) {
                ResourceBundleMessageSource source = context.getBean(ResourceBundleMessageSource.class);
                assertEquals("Old Chinese", source.getMessage("greeting", null, Locale.SIMPLIFIED_CHINESE));
                assertEquals("Base", source.getMessage("greeting", null, Locale.ROOT));

                write(zh, "greeting=New Chinese\n");
                SpringCacheRefresher.refreshMessageResources(List.of(zh));

                assertEquals("New Chinese", source.getMessage("greeting", null, Locale.SIMPLIFIED_CHINESE));
                assertEquals("Base", source.getMessage("greeting", null, Locale.ROOT));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    // ------------------------------------------------------------------
    // ReloadableResourceBundleMessageSource
    // ------------------------------------------------------------------

    @Test
    void reloadableResourceBundleMessageSourceReloadsBaseBundleAfterResourceChange() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-reloadable-");
        try {
            Path file = dir.resolve("messages.properties");
            write(file, "greeting=Old\n");
            try (AnnotationConfigApplicationContext context = createReloadableContext(dir)) {
                ReloadableResourceBundleMessageSource source =
                        context.getBean(ReloadableResourceBundleMessageSource.class);
                assertEquals("Old", source.getMessage("greeting", null, Locale.ROOT));

                Map<?, ?> cachedProperties = mapOf(source, "cachedProperties");
                assertFalse(cachedProperties.isEmpty());

                write(file, "greeting=New\n");
                SpringCacheRefresher.refreshMessageResources(List.of(file));

                assertTrue(cachedProperties.isEmpty());
                assertEquals("New", source.getMessage("greeting", null, Locale.ROOT));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void reloadableResourceBundleMessageSourceReloadsLocalizedBundleAfterResourceChange() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-reloadable-loc-");
        try {
            write(dir.resolve("messages.properties"), "greeting=Base\n");
            Path zh = dir.resolve("messages_zh_CN.properties");
            write(zh, "greeting=Old Chinese\n");
            try (AnnotationConfigApplicationContext context = createReloadableContext(dir)) {
                ReloadableResourceBundleMessageSource source =
                        context.getBean(ReloadableResourceBundleMessageSource.class);
                assertEquals("Old Chinese", source.getMessage("greeting", null, Locale.SIMPLIFIED_CHINESE));

                write(zh, "greeting=New Chinese\n");
                SpringCacheRefresher.refreshMessageResources(List.of(zh));

                assertEquals("New Chinese", source.getMessage("greeting", null, Locale.SIMPLIFIED_CHINESE));
                assertEquals("Base", source.getMessage("greeting", null, Locale.ROOT));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    // ------------------------------------------------------------------
    // 多上下文 / 无 MessageSource / 保守清理 / 非 properties
    // ------------------------------------------------------------------

    @Test
    void messageResourceRefreshHandlesMultipleContextsAndMissingMessageSource() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-multi-");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            Path file = dir.resolve("messages.properties");
            write(file, "greeting=One\n");
            try (AnnotationConfigApplicationContext withSource = createContext(ResourceBundleConfig.class, loader);
                 AnnotationConfigApplicationContext withoutSource = createContext(PlainConfig.class, loader)) {
                ResourceBundleMessageSource source = withSource.getBean(ResourceBundleMessageSource.class);
                assertEquals("One", source.getMessage("greeting", null, Locale.ROOT));

                write(file, "greeting=Two\n");
                assertDoesNotThrow(() -> SpringCacheRefresher.refreshMessageResources(List.of(file)));

                assertEquals("Two", source.getMessage("greeting", null, Locale.ROOT));
                assertNotNull(withoutSource.getBean(PlainBean.class));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void messageResourceRefreshConservativelyClearsWhenBasenameCannotBeDetermined() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-unknown-");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            Path file = dir.resolve("messages.properties");
            write(file, "greeting=Before\n");
            Path unrelated = dir.resolve("custom.properties");
            write(unrelated, "custom=value\n");
            try (AnnotationConfigApplicationContext context = createContext(ResourceBundleConfig.class, loader)) {
                ResourceBundleMessageSource source = context.getBean(ResourceBundleMessageSource.class);
                assertEquals("Before", source.getMessage("greeting", null, Locale.US));
                Map<?, ?> cachedResourceBundles = mapOf(source, "cachedResourceBundles");
                assertFalse(cachedResourceBundles.isEmpty());

                write(file, "greeting=After\n");
                // custom.properties 不属于 messages basename，无法判定归属 -> 保守清理所有上下文 MessageSource
                SpringCacheRefresher.refreshMessageResources(List.of(unrelated));

                assertTrue(cachedResourceBundles.isEmpty());
                assertEquals("After", source.getMessage("greeting", null, Locale.US));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void nonPropertiesChangesAreIgnoredSafely() {
        assertDoesNotThrow(() -> SpringCacheRefresher.refreshMessageResources(null));
        assertDoesNotThrow(() -> SpringCacheRefresher.refreshMessageResources(List.of()));
        assertDoesNotThrow(() -> SpringCacheRefresher.refreshMessageResources(
                List.of(Path.of("application.yml"), Path.of("beans.xml"), Path.of("notes.txt"))));
    }

    // ------------------------------------------------------------------
    // 类重定义路径回归
    // ------------------------------------------------------------------

    @Test
    void classRedefinitionStillClearsMessageSourceCache() throws Exception {
        Path dir = Files.createTempDirectory("hotreload-msgs-class-");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            Path file = dir.resolve("messages.properties");
            write(file, "greeting=Before\n");
            try (AnnotationConfigApplicationContext context = createContext(ResourceBundleConfig.class, loader)) {
                ResourceBundleMessageSource source = context.getBean(ResourceBundleMessageSource.class);
                assertEquals("Before", source.getMessage("greeting", null, Locale.US));
                Map<?, ?> cachedResourceBundles = mapOf(source, "cachedResourceBundles");
                assertFalse(cachedResourceBundles.isEmpty());

                write(file, "greeting=After\n");
                SpringCacheRefresher.refreshForClasses(List.of(PlainBean.class));

                assertTrue(cachedResourceBundles.isEmpty());
                assertEquals("After", source.getMessage("greeting", null, Locale.US));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static AnnotationConfigApplicationContext createContext(Class<?> config, ClassLoader classLoader) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setClassLoader(classLoader);
        context.register(config);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    private static AnnotationConfigApplicationContext createReloadableContext(Path dir) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        String basename = dir.toUri().toString() + "messages";
        context.registerBean("messageSource", ReloadableResourceBundleMessageSource.class, () -> {
            ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
            source.setBasename(basename);
            source.setFallbackToSystemLocale(false);
            return source;
        });
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static Map<?, ?> mapOf(Object target, String fieldName) {
        Object value = SpringFieldSupport.readField(target, fieldName);
        assertNotNull(value, "field " + fieldName + " should exist on " + target.getClass().getName());
        assertTrue(value instanceof Map<?, ?>, "field " + fieldName + " should be a Map");
        return (Map<?, ?>) value;
    }

    private static void deleteRecursively(Path root) {
        if (root == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 尽力清理
                }
            });
        } catch (IOException ignored) {
            // 尽力清理
        }
    }
}
