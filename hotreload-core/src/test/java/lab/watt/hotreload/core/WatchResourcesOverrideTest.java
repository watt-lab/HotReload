package lab.watt.hotreload.core;

import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.watch.DirectoryWatcher;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部资源目录（hotreload.watch-resources）测试：监听目录中资源文件变化触发资源刷新事件，
 * 确保 Thymeleaf/FreeMarker/静态资源/配置读取最新内容后触发现有刷新流程。
 */
class WatchResourcesOverrideTest {

    @TempDir
    Path tempDir;

    @Test
    void resourceChangeInWatchedResourceDirTriggersResourceEvent() throws Exception {
        Path resourceRoot = Files.createDirectories(tempDir.resolve("resources"));
        Path template = resourceRoot.resolve("templates/hello.html");
        Files.createDirectories(template.getParent());
        Files.writeString(template, "<h1>v1</h1>", StandardCharsets.UTF_8);

        CapturingPlugin plugin = new CapturingPlugin();
        PluginEnvironment environment = new PluginEnvironment(stubInstrumentation(), List.of(resourceRoot), Map.of());
        PluginManager plugins = new PluginManager(environment, List.<ReloadPlugin>of(plugin));
        plugins.init();

        HotReloadConfig config = configWithDebounce(200L);
        ClassRedefinitionEngine engine =
                new ClassRedefinitionEngine(stubInstrumentation(), List.of(resourceRoot), List.of());
        ReloadCoordinator coordinator = new ReloadCoordinator(config, engine, plugins);
        try (DirectoryWatcher watcher = new DirectoryWatcher(List.of(resourceRoot), coordinator::onFileChange)) {
            watcher.start();
            // 修改外部资源目录中的模板文件，触发资源刷新事件
            Files.writeString(template, "<h1>v2</h1>", StandardCharsets.UTF_8);
            await(() -> !plugin.resourceEvents.isEmpty(), 5000);
        } finally {
            coordinator.close();
        }
        assertTrue(!plugin.resourceEvents.isEmpty(), "资源变化应触发 onResourceChanged 事件");
        ResourceChangedEvent event = plugin.resourceEvents.get(0);
        assertTrue(event.paths().stream().anyMatch(p -> p.getFileName().toString().equals("hello.html")),
                "事件应包含变更的资源文件: " + event.paths());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static HotReloadConfig configWithDebounce(long debounce) {
        System.setProperty("hotreload.debounce", String.valueOf(debounce));
        System.setProperty("hotreload.reset-statics", "false");
        try {
            return HotReloadConfig.load();
        } finally {
            System.clearProperty("hotreload.debounce");
            System.clearProperty("hotreload.reset-statics");
        }
    }

    private static Instrumentation stubInstrumentation() {
        return (Instrumentation) Proxy.newProxyInstance(Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    if (returnType == void.class) {
                        return null;
                    }
                    if (returnType.isArray()) {
                        return Array.newInstance(returnType.getComponentType(), 0);
                    }
                    return null;
                });
    }

    private static void await(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertTrue(condition.getAsBoolean(), "condition not met within " + timeoutMillis + "ms");
    }

    private static final class CapturingPlugin implements ReloadPlugin {
        private final List<ResourceChangedEvent> resourceEvents = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "capturing";
        }

        @Override
        public void init(PluginEnvironment environment) {
            // no-op
        }

        @Override
        public void onResourceChanged(ResourceChangedEvent event) {
            resourceEvents.add(event);
        }
    }
}
