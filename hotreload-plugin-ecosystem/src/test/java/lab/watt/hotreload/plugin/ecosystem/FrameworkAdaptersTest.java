package lab.watt.hotreload.plugin.ecosystem;

import de.hybris.platform.core.Registry;
import groovy.lang.GroovySystem;
import io.quarkus.arc.Arc;
import io.quarkus.arc.impl.ArcContainerImpl;
import io.quarkus.runtime.configuration.ConfigUtils;
import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.plugin.spring.SpringContextRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.noear.solon.Solon;
import org.noear.solon.core.AppContext;
import org.springframework.context.support.GenericApplicationContext;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 框架适配器测试（Solon / Grails / Quarkus / SAP Commerce stub 模拟）：
 * 验证反射清理逻辑真实生效、异常隔离以及缺失/无上下文场景安全跳过。
 */
class FrameworkAdaptersTest {

    public static class Sample {
        public String hello() {
            return "hello";
        }
    }

    public static class Other {
    }

    public static class KeyedContext {
        private final Map<Object, Object> registry = new HashMap<>();

        public Map<Object, Object> registry() {
            return registry;
        }
    }

    public static class FailingMap extends HashMap<Object, Object> {
        @Override
        public void clear() {
            throw new IllegalStateException("simulated map clear failure");
        }
    }

    public static class FailingFieldContext {
        private final Map<Object, Object> failingCache = new FailingMap();
        private final Map<Object, Object> healthyCache = new HashMap<>();

        public Map<Object, Object> failingCache() {
            return failingCache;
        }

        public Map<Object, Object> healthyCache() {
            return healthyCache;
        }
    }

    public static class FakeGrailsApplication {
        private final Map<String, Object> artefactCache = new HashMap<>();
        private final Map<String, Object> converterCache = new HashMap<>();
        private final Map<String, Object> unrelated = new HashMap<>();

        public Map<String, Object> artefactCache() {
            return artefactCache;
        }

        public Map<String, Object> converterCache() {
            return converterCache;
        }

        public Map<String, Object> unrelated() {
            return unrelated;
        }
    }

    public static class FakeSapApplicationContext {
        private final Map<String, Object> typeSystemCache = new HashMap<>();
        private final Map<String, Object> cache = new HashMap<>();
        private final Map<String, Object> beanDefinitions = new HashMap<>();

        public Map<String, Object> typeSystemCache() {
            return typeSystemCache;
        }

        public Map<String, Object> cache() {
            return cache;
        }

        public Map<String, Object> beanDefinitions() {
            return beanDefinitions;
        }
    }

    private final List<GenericApplicationContext> contexts = new ArrayList<>();

    @BeforeEach
    void resetStubs() {
        Solon.reset();
        GroovySystem.reset();
        Arc.reset();
        Registry.reset();
    }

    @AfterEach
    void cleanup() {
        for (GenericApplicationContext context : contexts) {
            try {
                context.close();
            } catch (Throwable ignored) {
                // 测试收尾关闭失败不影响其它测试
            }
        }
        contexts.clear();
        resetStubs();
    }

    @Test
    void clearsSolonAppContextAndBeanContainerCaches() {
        AppContext context = new AppContext();
        context.methodCache().put(Sample.class, new Object());
        context.beanCache().put("sample", new Object());
        context.beanContainer().beanMap().put("sampleBean", new Object());
        context.beanContainer().typeCache().put(Sample.class, new Object());
        Solon.setContext(context);

        FrameworkAdapters.refreshForClasses(List.of(Sample.class));

        assertTrue(context.methodCache().isEmpty(), "methodCache should be cleared");
        assertTrue(context.beanCache().isEmpty(), "beanCache should be cleared");
        assertTrue(context.beanContainer().beanMap().isEmpty(), "BeanContainer.beanMap should be cleared");
        assertTrue(context.beanContainer().typeCache().isEmpty(), "BeanContainer.typeCache should be cleared");
    }

    @Test
    void solonRemovesChangedClassKeysFromNonCacheMap() throws Exception {
        KeyedContext context = new KeyedContext();
        context.registry().put(Sample.class, "class");
        context.registry().put(Sample.class.getMethod("hello"), "method");
        context.registry().put(Sample.class.getName(), "string");
        context.registry().put(Other.class, "other-class");
        context.registry().put(Other.class.getName(), "other-string");
        Solon.setContext(context);

        FrameworkAdapters.refreshForClasses(List.of(Sample.class));

        assertEquals(Set.of(Other.class, Other.class.getName()), context.registry().keySet());
    }

    @Test
    void grailsRemovesGroovyMetaClassForChangedClasses() {
        FrameworkAdapters.refreshForClasses(List.of(Sample.class, Other.class));

        assertTrue(GroovySystem.removedMetaClasses().contains(Sample.class));
        assertTrue(GroovySystem.removedMetaClasses().contains(Other.class));
    }

    @Test
    void grailsClearsGrailsApplicationBeanCaches() {
        FakeGrailsApplication application = new FakeGrailsApplication();
        application.artefactCache().put("a", new Object());
        application.converterCache().put("c", new Object());
        application.unrelated().put("u", new Object());

        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("grailsApplication", FakeGrailsApplication.class, () -> application);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        contexts.add(context);

        FrameworkAdapters.refreshForClasses(List.of(Sample.class));

        assertTrue(application.artefactCache().isEmpty(), "artefactCache should be cleared");
        assertTrue(application.converterCache().isEmpty(), "converterCache should be cleared");
        assertFalse(application.unrelated().isEmpty(), "unrelated Map must not be cleared");
    }

    @Test
    void quarkusClearsArcContainerAndConfigCaches() {
        ArcContainerImpl container = new ArcContainerImpl();
        container.cache().put(Sample.class, new Object());
        container.resolverCache().add("sample");
        container.beanInstances().put("sampleBean", new Object());
        Arc.setContainer(container);
        ConfigUtils.configCache.put("key", new Object());
        ConfigUtils.configValues.put("value", new Object());

        FrameworkAdapters.refreshForClasses(List.of(Sample.class));

        assertTrue(container.cache().isEmpty(), "ArcContainerImpl cache should be cleared");
        assertTrue(container.resolverCache().isEmpty(), "ArcContainerImpl resolverCache should be cleared");
        assertFalse(container.beanInstances().isEmpty(), "core beanInstances table must not be cleared");
        assertTrue(ConfigUtils.configCache.isEmpty(), "ConfigUtils.configCache should be cleared");
        assertFalse(ConfigUtils.configValues.isEmpty(), "non-cache static map must not be cleared");
    }

    @Test
    void sapClearsRegistryAndApplicationContextCaches() {
        Registry.registryCache.put("registry", new Object());
        FakeSapApplicationContext applicationContext = new FakeSapApplicationContext();
        applicationContext.typeSystemCache().put("Type", new Object());
        applicationContext.cache().put("key", new Object());
        applicationContext.beanDefinitions().put("bean", new Object());
        Registry.setApplicationContext(applicationContext);
        Registry.setCurrentTenant(applicationContext);

        FrameworkAdapters.refreshForClasses(List.of(Sample.class));

        assertTrue(Registry.registryCache.isEmpty(), "Registry static cache should be cleared");
        assertTrue(applicationContext.typeSystemCache().isEmpty(), "typeSystemCache should be cleared");
        assertTrue(applicationContext.cache().isEmpty(), "cache should be cleared");
        assertFalse(applicationContext.beanDefinitions().isEmpty(), "beanDefinitions must not be cleared");
    }

    @Test
    void resourceChangeTriggersSapOnlyForItemsXml() {
        FakeSapApplicationContext applicationContext = new FakeSapApplicationContext();
        applicationContext.cache().put("key", new Object());
        Registry.setApplicationContext(applicationContext);

        FrameworkAdapters.onResourceChanged(List.of(Path.of("resources/application.properties")));
        assertFalse(applicationContext.cache().isEmpty(), "unrelated resource must not clear SAP caches");

        FrameworkAdapters.onResourceChanged(List.of(Path.of("resources/core-items.xml")));
        assertTrue(applicationContext.cache().isEmpty(), "items.xml should trigger SAP cache cleanup");
    }

    @Test
    void grailsResourceChangeClearsGrailsApplicationBeanCaches() {
        FakeGrailsApplication application = new FakeGrailsApplication();
        application.artefactCache().put("a", new Object());
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("grailsApplication", FakeGrailsApplication.class, () -> application);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        contexts.add(context);

        FrameworkAdapters.onResourceChanged(List.of(Path.of("grails-app/conf/resources.groovy")));

        assertTrue(application.artefactCache().isEmpty(), "Grails resource change should clear bean caches");
        assertTrue(GrailsFrameworkAdapter.containsGrailsResource(
                List.of(Path.of("grails-app/views/index.gsp"))));
        assertFalse(GrailsFrameworkAdapter.containsGrailsResource(
                List.of(Path.of("src/main/resources/application.properties"))));
    }

    @Test
    void failingAdapterDoesNotPreventOtherAdapters() {
        Solon.setFailOnContext(true);
        ArcContainerImpl container = new ArcContainerImpl();
        container.cache().put(Sample.class, new Object());
        Arc.setContainer(container);
        FakeSapApplicationContext sapContext = new FakeSapApplicationContext();
        sapContext.cache().put("key", new Object());
        Registry.setApplicationContext(sapContext);

        assertDoesNotThrow(() -> FrameworkAdapters.refreshForClasses(List.of(Sample.class)));

        assertTrue(GroovySystem.removedMetaClasses().contains(Sample.class),
                "Grails adapter should still run when Solon fails");
        assertTrue(container.cache().isEmpty(), "Quarkus adapter should still run when Solon fails");
        assertTrue(sapContext.cache().isEmpty(), "SAP adapter should still run when Solon fails");
    }

    @Test
    void failingCacheFieldIsIsolatedWithinAdapterAndAcrossAdapters() {
        FailingFieldContext solonContext = new FailingFieldContext();
        solonContext.failingCache().put("a", new Object());
        solonContext.healthyCache().put("b", new Object());
        Solon.setContext(solonContext);
        ArcContainerImpl container = new ArcContainerImpl();
        container.cache().put(Sample.class, new Object());
        Arc.setContainer(container);

        assertDoesNotThrow(() -> FrameworkAdapters.refreshForClasses(List.of(Sample.class)));

        assertFalse(solonContext.failingCache().isEmpty(), "failing map cannot be cleared");
        assertTrue(solonContext.healthyCache().isEmpty(), "healthy Solon map should still be cleared");
        assertTrue(container.cache().isEmpty(), "Quarkus adapter should still clear its cache");
    }

    @Test
    void invalidOrEmptyInputsAreSafe() {
        assertDoesNotThrow(() -> FrameworkAdapters.refreshForClasses(null));
        assertDoesNotThrow(() -> FrameworkAdapters.refreshForClasses(List.of()));
        assertDoesNotThrow(() -> FrameworkAdapters.onResourceChanged(null));
        assertDoesNotThrow(() -> FrameworkAdapters.onResourceChanged(List.of()));
        // 无活跃 Solon 上下文 / Quarkus 容器 / SAP Registry 上下文时不抛异常
        assertDoesNotThrow(() -> FrameworkAdapters.refreshForClasses(List.of(Sample.class)));
    }

    @Test
    void pluginClassRedefinedEventTriggersFrameworkAdapters() {
        AppContext context = new AppContext();
        context.methodCache().put(Sample.class, new Object());
        Solon.setContext(context);

        EcosystemReloadPlugin plugin = new EcosystemReloadPlugin();
        plugin.init(new PluginEnvironment(null, List.of(), Map.of()));
        plugin.onClassesRedefined(new ClassesRedefinedEvent(List.of(Sample.class)));

        assertTrue(context.methodCache().isEmpty(), "plugin event should trigger Solon cache cleanup");
    }
}
