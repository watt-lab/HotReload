package lab.watt.hotreload.plugin.ecosystem;

import freemarker.cache.TemplateLoader;
import freemarker.template.Configuration;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.plugin.spring.SpringContextRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.ui.freemarker.FreeMarkerConfigurationFactoryBean;
import org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.cache.StandardCacheManager;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.FileTemplateResolver;

import java.io.File;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * US2：Thymeleaf / FreeMarker 模板缓存热重载测试（真实 Thymeleaf 3.1.5、FreeMarker 2.3.34、Spring 7.0.9）。
 */
class TemplateCacheRefresherTest {

    @TempDir
    Path tempDir;

    private final List<ConfigurableApplicationContext> contexts = new ArrayList<>();

    @AfterEach
    void closeRegisteredContexts() {
        for (ConfigurableApplicationContext context : contexts) {
            try {
                context.close();
            } catch (Throwable ignored) {
                // 测试收尾关闭失败不影响其它测试
            }
        }
        contexts.clear();
    }

    @Test
    void matchesTemplateExtensionsCaseInsensitively() {
        assertTrue(TemplateCacheRefresher.isTemplatePath(Path.of("templates/index.html")));
        assertTrue(TemplateCacheRefresher.isTemplatePath(Path.of("INDEX.HTML")));
        assertTrue(TemplateCacheRefresher.isTemplatePath(Path.of("a/b/page.htm")));
        assertTrue(TemplateCacheRefresher.isTemplatePath(Path.of("mail.FTL")));

        assertFalse(TemplateCacheRefresher.isTemplatePath(Path.of("application.properties")));
        assertFalse(TemplateCacheRefresher.isTemplatePath(Path.of("mapper.xml")));
        assertFalse(TemplateCacheRefresher.isTemplatePath(Path.of("Bean.class")));
        assertFalse(TemplateCacheRefresher.isTemplatePath(Path.of("static/app.js")));
        assertFalse(TemplateCacheRefresher.isTemplatePath(null));

        assertFalse(TemplateCacheRefresher.containsTemplatePath(null));
        assertFalse(TemplateCacheRefresher.containsTemplatePath(List.of()));
        assertTrue(TemplateCacheRefresher.containsTemplatePath(
                List.of(Path.of("application.properties"), Path.of("templates/index.html"))));
        assertFalse(TemplateCacheRefresher.containsTemplatePath(
                List.of(Path.of("application.properties"), Path.of("Bean.class"))));
    }

    @Test
    void clearsThymeleafCacheWhenHtmlTemplateChanges() throws Exception {
        Path templateFile = tempDir.resolve("page.html");
        Files.writeString(templateFile, "<p>version-1</p>", StandardCharsets.UTF_8);

        TemplateEngine engine = thymeleafEngine(tempDir);
        registerContext(context -> context.registerBean("templateEngine", TemplateEngine.class, () -> engine));

        assertEquals("<p>version-1</p>", renderThymeleaf(engine, "page"));

        Files.writeString(templateFile, "<p>version-2</p>", StandardCharsets.UTF_8);
        // 未清理缓存时仍读取旧模板，证明模板确实被缓存
        assertEquals("<p>version-1</p>", renderThymeleaf(engine, "page"));

        TemplateCacheRefresher.refresh(List.of(templateFile));

        assertEquals("<p>version-2</p>", renderThymeleaf(engine, "page"));
    }

    @Test
    void clearsFreeMarkerConfigurationCacheWhenFtlTemplateChanges() throws Exception {
        AtomicReference<String> content = new AtomicReference<>("freeMarker version-1");
        Configuration configuration = new Configuration(Configuration.VERSION_2_3_34);
        configuration.setTemplateLoader(new TemplateLoader() {
            @Override
            public Object findTemplateSource(String name) {
                return "memory-template";
            }

            @Override
            public long getLastModified(Object templateSource) {
                // 固定修改时间，确保 FreeMarker 自身不会因文件修改而重新加载，只能靠清理缓存生效
                return 1L;
            }

            @Override
            public Reader getReader(Object templateSource, String encoding) {
                return new StringReader(content.get());
            }

            @Override
            public void closeTemplateSource(Object templateSource) {
                // 内存模板无需关闭
            }
        });

        registerContext(context ->
                context.registerBean("freeMarkerConfiguration", Configuration.class, () -> configuration));

        assertEquals("freeMarker version-1", processFreeMarker(configuration, "mail.ftl", Map.of()));

        content.set("freeMarker version-2");
        assertEquals("freeMarker version-1", processFreeMarker(configuration, "mail.ftl", Map.of()));

        TemplateCacheRefresher.refresh(List.of(tempDir.resolve("mail.ftl")));

        assertEquals("freeMarker version-2", processFreeMarker(configuration, "mail.ftl", Map.of()));
    }

    @Test
    void clearsFreeMarkerConfigurationFactoryBeanCacheWhenFtlTemplateChanges() throws Exception {
        Path templateDir = Files.createDirectories(tempDir.resolve("factory-ftl"));
        Path templateFile = templateDir.resolve("mail.ftl");
        Files.writeString(templateFile, "factory ${name} version-1", StandardCharsets.UTF_8);

        FreeMarkerConfigurationFactoryBean factoryBean = new FreeMarkerConfigurationFactoryBean();
        factoryBean.setTemplateLoaderPath(templateDir.toUri().toString());
        factoryBean.afterPropertiesSet();

        GenericApplicationContext context = registerContext(ctx -> ctx.registerBean(
                "freeMarkerConfigurationFactoryBean", FreeMarkerConfigurationFactoryBean.class, () -> factoryBean));
        Configuration configuration = context.getBean(Configuration.class);
        assertNotNull(configuration);

        assertEquals("factory world version-1",
                processFreeMarker(configuration, "mail.ftl", Map.of("name", "world")));

        Files.writeString(templateFile, "factory ${name} version-2", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of(templateFile)));

        assertEquals("factory world version-2",
                processFreeMarker(configuration, "mail.ftl", Map.of("name", "world")));
    }

    @Test
    void clearsFreeMarkerConfigurerCacheWhenFtlTemplateChanges() throws Exception {
        Path templateDir = Files.createDirectories(tempDir.resolve("web-ftl"));
        Path templateFile = templateDir.resolve("page.ftl");
        Files.writeString(templateFile, "configurer ${name} version-1", StandardCharsets.UTF_8);

        FreeMarkerConfigurer configurer = new FreeMarkerConfigurer();
        configurer.setTemplateLoaderPath(templateDir.toUri().toString());
        configurer.afterPropertiesSet();

        registerContext(context -> context.registerBean(
                "freeMarkerConfigurer", FreeMarkerConfigurer.class, () -> configurer));
        Configuration configuration = configurer.getConfiguration();
        assertNotNull(configuration);

        assertEquals("configurer world version-1",
                processFreeMarker(configuration, "page.ftl", Map.of("name", "world")));

        Files.writeString(templateFile, "configurer ${name} version-2", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of(templateFile)));

        assertEquals("configurer world version-2",
                processFreeMarker(configuration, "page.ftl", Map.of("name", "world")));
    }

    @Test
    void nonTemplateResourcesDoNotClearTemplateCache() throws Exception {
        Path templateDir = Files.createDirectories(tempDir.resolve("non-template"));
        Path templateFile = templateDir.resolve("view.html");
        Files.writeString(templateFile, "<p>cached-version-1</p>", StandardCharsets.UTF_8);

        TemplateEngine engine = thymeleafEngine(templateDir);
        registerContext(context -> context.registerBean("templateEngine", TemplateEngine.class, () -> engine));

        assertEquals("<p>cached-version-1</p>", renderThymeleaf(engine, "view"));

        Files.writeString(templateFile, "<p>cached-version-2</p>", StandardCharsets.UTF_8);
        TemplateCacheRefresher.refresh(List.of(
                tempDir.resolve("application.properties"),
                tempDir.resolve("mapper.xml"),
                tempDir.resolve("Bean.class")));

        assertEquals("<p>cached-version-1</p>", renderThymeleaf(engine, "view"));

        TemplateCacheRefresher.refresh(List.of(templateFile));
        assertEquals("<p>cached-version-2</p>", renderThymeleaf(engine, "view"));
    }

    @Test
    void skipsSafelyWhenNoActiveContextOrNoTemplateBean() throws Exception {
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(null));
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of()));
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(
                Arrays.asList(null, tempDir.resolve("dir/.."))));

        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of(tempDir.resolve("page.html"))));

        registerContext(context -> context.registerBean("plainBean", String.class, () -> "plain"));
        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of(tempDir.resolve("page.html"))));
    }

    @Test
    void isolatesFailingEngineAndStillClearsHealthyEngine() throws Exception {
        Path templateDir = Files.createDirectories(tempDir.resolve("isolation"));
        Path templateFile = templateDir.resolve("page.html");
        Files.writeString(templateFile, "<p>healthy-version-1</p>", StandardCharsets.UTF_8);

        TemplateEngine healthy = thymeleafEngine(templateDir);
        StandardCacheManager failingCacheManager = new StandardCacheManager() {
            @Override
            public void clearAllCaches() {
                throw new IllegalStateException("simulated template cache failure");
            }
        };
        TemplateEngine failing = new TemplateEngine();
        failing.setCacheManager(failingCacheManager);

        registerContext(context -> {
            context.registerBean("failingEngine", TemplateEngine.class, () -> failing);
            context.registerBean("healthyEngine", TemplateEngine.class, () -> healthy);
        });

        assertEquals("<p>healthy-version-1</p>", renderThymeleaf(healthy, "page"));
        Files.writeString(templateFile, "<p>healthy-version-2</p>", StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> TemplateCacheRefresher.refresh(List.of(templateFile)));

        assertEquals("<p>healthy-version-2</p>", renderThymeleaf(healthy, "page"));
    }

    @Test
    void clearsCachesAcrossMultipleContextsAndEngines() throws Exception {
        Path dir1 = Files.createDirectories(tempDir.resolve("multi-1"));
        Path dir2 = Files.createDirectories(tempDir.resolve("multi-2"));
        Path file1 = dir1.resolve("a.html");
        Path file2 = dir2.resolve("b.html");
        Files.writeString(file1, "<p>a-version-1</p>", StandardCharsets.UTF_8);
        Files.writeString(file2, "<p>b-version-1</p>", StandardCharsets.UTF_8);

        TemplateEngine engine1 = thymeleafEngine(dir1);
        TemplateEngine engine2 = thymeleafEngine(dir2);
        TemplateEngine engine3 = thymeleafEngine(dir2);

        registerContext(context -> {
            context.registerBean("engine1", TemplateEngine.class, () -> engine1);
            context.registerBean("engine2", TemplateEngine.class, () -> engine2);
        });
        registerContext(context -> context.registerBean("engine3", TemplateEngine.class, () -> engine3));

        assertEquals("<p>a-version-1</p>", renderThymeleaf(engine1, "a"));
        assertEquals("<p>b-version-1</p>", renderThymeleaf(engine2, "b"));
        assertEquals("<p>b-version-1</p>", renderThymeleaf(engine3, "b"));

        Files.writeString(file1, "<p>a-version-2</p>", StandardCharsets.UTF_8);
        Files.writeString(file2, "<p>b-version-2</p>", StandardCharsets.UTF_8);

        TemplateCacheRefresher.refresh(List.of(file1, file2));

        assertEquals("<p>a-version-2</p>", renderThymeleaf(engine1, "a"));
        assertEquals("<p>b-version-2</p>", renderThymeleaf(engine2, "b"));
        assertEquals("<p>b-version-2</p>", renderThymeleaf(engine3, "b"));
    }

    @Test
    void pluginResourceChangedEventTriggersTemplateCacheRefresh() throws Exception {
        Path templateDir = Files.createDirectories(tempDir.resolve("plugin"));
        Path templateFile = templateDir.resolve("page.html");
        Files.writeString(templateFile, "<p>plugin-version-1</p>", StandardCharsets.UTF_8);

        TemplateEngine engine = thymeleafEngine(templateDir);
        registerContext(context -> context.registerBean("templateEngine", TemplateEngine.class, () -> engine));

        assertEquals("<p>plugin-version-1</p>", renderThymeleaf(engine, "page"));
        Files.writeString(templateFile, "<p>plugin-version-2</p>", StandardCharsets.UTF_8);

        EcosystemReloadPlugin plugin = new EcosystemReloadPlugin();
        plugin.init(new PluginEnvironment(null, List.of(), Map.of()));
        plugin.onResourceChanged(new ResourceChangedEvent(List.of(templateFile)));

        assertEquals("<p>plugin-version-2</p>", renderThymeleaf(engine, "page"));
    }

    private GenericApplicationContext registerContext(Consumer<GenericApplicationContext> configurer) {
        GenericApplicationContext context = new GenericApplicationContext();
        configurer.accept(context);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        contexts.add(context);
        return context;
    }

    private static TemplateEngine thymeleafEngine(Path templateDirectory) {
        FileTemplateResolver resolver = new FileTemplateResolver();
        resolver.setPrefix(templateDirectory.toAbsolutePath().toString() + File.separator);
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCacheable(true);
        TemplateEngine engine = new TemplateEngine();
        engine.setTemplateResolver(resolver);
        engine.setCacheManager(new StandardCacheManager());
        return engine;
    }

    private static String renderThymeleaf(TemplateEngine engine, String template) {
        return engine.process(template, new Context());
    }

    private static String processFreeMarker(Configuration configuration, String template, Map<String, Object> model)
            throws Exception {
        StringWriter writer = new StringWriter();
        configuration.getTemplate(template).process(model, writer);
        return writer.toString();
    }
}
