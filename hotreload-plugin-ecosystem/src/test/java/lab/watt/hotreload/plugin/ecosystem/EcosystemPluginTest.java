package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 生态插件装配与安全路径测试：ServiceLoader 发现、init/事件空输入、缺库跳过、InstanceTracker 行为。
 */
class EcosystemPluginTest {

    @Test
    void serviceLoaderDiscoversEcosystemPlugin() {
        ServiceLoader<ReloadPlugin> loader = ServiceLoader.load(
                ReloadPlugin.class, ReloadPlugin.class.getClassLoader());
        List<ReloadPlugin> plugins = new ArrayList<>();
        for (ReloadPlugin plugin : loader) {
            plugins.add(plugin);
        }
        EcosystemReloadPlugin found = null;
        for (ReloadPlugin plugin : plugins) {
            if (plugin instanceof EcosystemReloadPlugin ecosystem) {
                found = ecosystem;
            }
        }
        assertTrue(found != null, "EcosystemReloadPlugin must be registered in META-INF/services");
        assertEquals("ecosystem", found.name());
    }

    @Test
    void pluginInitializesAndHandlesEventsSafely() {
        EcosystemReloadPlugin plugin = new EcosystemReloadPlugin();
        assertEquals("ecosystem", plugin.name());
        assertDoesNotThrow(() -> plugin.init(new PluginEnvironment(null, List.of(), Map.of())));

        assertDoesNotThrow(() -> plugin.onResourceChanged(new ResourceChangedEvent(List.of())));
        assertDoesNotThrow(() -> plugin.onResourceChanged(new ResourceChangedEvent(
                List.of(Path.of("missing-logback.xml")))));
        assertDoesNotThrow(() -> plugin.onClassesRedefined(new ClassesRedefinedEvent(List.of())));
        assertDoesNotThrow(() -> plugin.onClassesRedefined(
                new ClassesRedefinedEvent(List.of(EcosystemPluginTest.class))));
        assertDoesNotThrow(() -> plugin.onClassFilesAdded(null));
        assertDoesNotThrow(() -> plugin.onClassFilesDeleted(null));

        // 重复 init 与空事件不抛异常
        assertDoesNotThrow(() -> plugin.init(new PluginEnvironment(null, List.of(), Map.of())));
        assertDoesNotThrow(() -> plugin.onResourceChanged(null));
        assertDoesNotThrow(() -> plugin.onClassesRedefined(null));
    }

    @Test
    void instrumentationInstallWithNullIsNoop() {
        assertDoesNotThrow(() -> EcosystemInstrumentation.install(null));
        assertDoesNotThrow(() -> EcosystemInstrumentation.install(null));
    }

    @Test
    void instanceTrackerDeduplicatesAndClears() {
        InstanceTracker.clear();
        Object gson1 = new Object();
        Object gson2 = new Object();
        Object mapper = new Object();

        InstanceTracker.registerGson(null);
        InstanceTracker.registerGson(gson1);
        InstanceTracker.registerGson(gson1);
        InstanceTracker.registerGson(gson2);
        InstanceTracker.registerObjectMapper(mapper);
        InstanceTracker.registerObjectMapper(mapper);

        assertEquals(2, InstanceTracker.gsons().size());
        assertEquals(1, InstanceTracker.objectMappers().size());
        assertSame(gson1, InstanceTracker.gsons().get(0));
        assertSame(gson2, InstanceTracker.gsons().get(1));
        assertSame(mapper, InstanceTracker.objectMappers().get(0));

        List<Object> all = InstanceTracker.snapshot();
        assertEquals(3, all.size());

        InstanceTracker.clear();
        assertTrue(InstanceTracker.gsons().isEmpty());
        assertTrue(InstanceTracker.objectMappers().isEmpty());
        assertTrue(InstanceTracker.snapshot().isEmpty());
    }
}
