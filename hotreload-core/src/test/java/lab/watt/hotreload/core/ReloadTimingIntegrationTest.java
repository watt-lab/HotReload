package lab.watt.hotreload.core;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分阶段耗时记录与卡顿 watchdog 集成测试：
 * 资源变更重载应采集 debounce/插件刷新/总耗时并写入状态文件；
 * 超过 stall-timeout-ms 的慢重载仍应正常结束（不杀线程），watchdog 只输出一次线程栈。
 */
class ReloadTimingIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void recordsReloadTimingsAndWritesStatusFile() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path resource = root.resolve("app.yml");
        Files.writeString(resource, "a=1", StandardCharsets.UTF_8);
        Path statusFile = tempDir.resolve("status.properties");
        SleeperPlugin plugin = new SleeperPlugin("demo-plugin", 30);
        ReloadCoordinator coordinator = newCoordinator(root, statusFile, 60L, plugin);
        try {
            coordinator.onFileChange(new FileChange(resource, root, FileChangeKind.MODIFY));
            awaitReloaded(statusFile, 3000);

            ReloadTimings timings = coordinator.lastTimings();
            assertNotNull(timings);
            assertTrue(timings.debounceMs() >= 50L, "防抖等待应至少约等于 debounce: " + timings);
            assertTrue(timings.totalMs() > 0L, "总耗时应大于 0");
            assertTrue(timings.pluginRefreshMs() >= 25L,
                    "插件刷新耗时应覆盖插件睡眠: " + timings.pluginRefreshMs());
            assertTrue(timings.pluginTimings().get("demo-plugin") >= 30L,
                    "逐插件耗时应记录插件名与毫秒");
            Properties status = load(statusFile);
            assertNotNull(status.getProperty("timings.total"), "状态文件应写入 timings.total");
            assertTrue(Long.parseLong(status.getProperty("timings.total")) > 0L,
                    "状态文件中的 timings.total 应为正数: " + status.getProperty("timings.total"));
            assertNotNull(status.getProperty("timings.phaseA"), "状态文件应写入 Phase A 耗时");
            assertNotNull(status.getProperty("timings.debounce"), "状态文件应写入防抖耗时");
            assertNotNull(status.getProperty("timings.pluginNames"),
                    "状态文件应写入逐插件名称");
            assertNotNull(status.getProperty("timings.pluginTimes"), "状态文件应写入逐插件耗时");
        } finally {
            coordinator.close();
        }
    }

    @Test
    void slowReloadStillCompletesWhenWatchdogFires() throws Exception {
        // 卡顿阈值远小于插件睡眠时间：watchdog 触发线程栈转储后重载必须继续正常结束
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path resource = root.resolve("app.yml");
        Files.writeString(resource, "a=1", StandardCharsets.UTF_8);
        Path statusFile = tempDir.resolve("status.properties");
        SleeperPlugin plugin = new SleeperPlugin("slow-plugin", 250);
        ReloadCoordinator coordinator = newCoordinator(root, statusFile, 60L, plugin, 30L);
        try {
            long generationBefore = coordinator.awaitReloadComplete(0L, 0L).generation();
            coordinator.onFileChange(new FileChange(resource, root, FileChangeKind.MODIFY));
            ReloadCoordinator.AwaitResult result = coordinator.awaitReloadComplete(0L, 3000L);
            assertTrue(result.completed(), "超过 stall 阈值的重载仍应正常结束");
            assertTrue(result.generation() > generationBefore, "flush generation 应递增");

            ReloadTimings timings = coordinator.lastTimings();
            assertTrue(timings.totalMs() >= 200L,
                    "总耗时应覆盖插件睡眠（watchdog 不允许中断重载）: " + timings.totalMs());
            assertTrue(timings.pluginTimings().get("slow-plugin") >= 250L,
                    "逐插件耗时应记录插件名与毫秒");
        } finally {
            coordinator.close();
        }
    }

    @Test
    void slowReloadHintRuleOnlyForEnhancedModeAndSlowTotals() {
        Deque<Long> trend = new ArrayDeque<>(List.of(1000L, 1300L, 1700L));
        assertTrue(ReloadCoordinator.slowReloadHintWanted("enhanced", trend, 2200L),
                "增强模式 + 单次总耗时长应提示");
        assertTrue(ReloadCoordinator.slowReloadHintWanted("enhanced", trend, 1700L),
                "增强模式 + 连续多轮变慢应提示");
        assertFalse(ReloadCoordinator.slowReloadHintWanted("standard", trend, 2200L),
                "standard 模式不应提示");
        assertFalse(ReloadCoordinator.slowReloadHintWanted("enhanced",
                new ArrayDeque<>(List.of(10L, 12L, 15L)), 20L),
                "耗时短且未达趋势阈值不应提示");
        assertFalse(ReloadCoordinator.slowReloadHintWanted("enhanced",
                new ArrayDeque<>(List.of(1000L, 900L, 800L)), 700L),
                "耗时缩短（没有变慢）不应提示");
    }

    private ReloadCoordinator newCoordinator(Path root, Path statusFile, long debounce,
                                            ReloadPlugin... plugins) {
        return newCoordinator(root, statusFile, debounce, null, 0L, plugins);
    }

    private ReloadCoordinator newCoordinator(Path root, Path statusFile, long debounce,
                                            long stallTimeoutMs, ReloadPlugin... plugins) {
        return newCoordinator(root, statusFile, debounce, null, stallTimeoutMs, plugins);
    }

    private ReloadCoordinator newCoordinator(Path root, Path statusFile, long debounce,
                                            SleeperPlugin sleeper, long stallTimeoutMs,
                                            ReloadPlugin... plugins) {
        List<ReloadPlugin> all = new ArrayList<>();
        if (sleeper != null) {
            all.add(sleeper);
        }
        all.addAll(List.of(plugins));
        System.setProperty("hotreload.watch", root.toString());
        System.setProperty("hotreload.debounce", String.valueOf(debounce));
        System.setProperty("hotreload.status-file", statusFile.toString());
        System.clearProperty("hotreload.build-marker");
        if (stallTimeoutMs > 0L) {
            System.setProperty("hotreload.stall-timeout-ms", String.valueOf(stallTimeoutMs));
        } else {
            System.clearProperty("hotreload.stall-timeout-ms");
        }
        HotReloadConfig config = HotReloadConfig.load();
        StatusReporter.configure(statusFile, "standard");
        PluginEnvironment environment = new PluginEnvironment(stubInstrumentation(), List.of(root), java.util.Map.of());
        PluginManager manager = new PluginManager(environment, all);
        manager.init();
        return new ReloadCoordinator(config,
                new ClassRedefinitionEngine(stubInstrumentation(), List.of(root)), manager);
    }

    private static void awaitReloaded(Path statusFile, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if ("reloaded".equals(load(statusFile).getProperty("status"))) {
                return;
            }
            Thread.sleep(20L);
        }
        assertTrue("reloaded".equals(load(statusFile).getProperty("status")),
                "状态文件应在超时前变为 reloaded");
    }

    private static Properties load(Path file) {
        Properties properties = new Properties();
        if (!Files.isRegularFile(file)) {
            return properties;
        }
        try (java.io.Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (Exception e) {
            return new Properties();
        }
        return properties;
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

    /** 睡眠固定毫秒后回调的测试插件。 */
    private static final class SleeperPlugin implements ReloadPlugin {
        private final String name;
        private final long sleepMs;

        private SleeperPlugin(String name, long sleepMs) {
            this.name = name;
            this.sleepMs = sleepMs;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void onResourceChanged(ResourceChangedEvent event) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void onClassesRedefined(ClassesRedefinedEvent event) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
