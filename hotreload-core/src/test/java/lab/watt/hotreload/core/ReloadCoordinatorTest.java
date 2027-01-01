package lab.watt.hotreload.core;

import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.redefine.RedefinitionResult;
import lab.watt.hotreload.core.redefine.RedefinitionResult.Outcome;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Reader;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ReloadCoordinator 的 build marker 立即 flush 与逐类 outcome 派生测试。
 */
class ReloadCoordinatorTest {

    @TempDir
    Path tempDir;

    @Test
    void buildMarkerFlushesPendingChangesWithoutWaitingDebounce() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path resource = root.resolve("app.yml");
        Files.writeString(resource, "a=1", StandardCharsets.UTF_8);
        Path marker = tempDir.resolve("build.done");
        Path statusFile = tempDir.resolve("status.properties");
        ReloadCoordinator coordinator = newCoordinator(root, marker, statusFile, 4000L);
        try {
            coordinator.onFileChange(new FileChange(resource, root, FileChangeKind.MODIFY));
            Thread.sleep(250);
            Properties before = load(statusFile);
            assertEquals("started", before.getProperty("status"));
            assertEquals("", before.getProperty("resources"));

            Files.writeString(marker, "build-1", StandardCharsets.UTF_8);
            await(() -> {
                Properties status = load(statusFile);
                return "reloaded".equals(status.getProperty("status"))
                        && status.getProperty("resources", "").contains("app.yml");
            }, 2500);
        } finally {
            coordinator.close();
            clearProperties();
        }
    }

    @Test
    void markerArrivingBeforeChangesTriggersImmediateFlush() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path resource = root.resolve("application.properties");
        Files.writeString(resource, "a=1", StandardCharsets.UTF_8);
        Path marker = tempDir.resolve("build.done");
        Path statusFile = tempDir.resolve("status.properties");
        ReloadCoordinator coordinator = newCoordinator(root, marker, statusFile, 4000L);
        try {
            Files.writeString(marker, "build-1", StandardCharsets.UTF_8);
            // 确定性观察 marker（此时无 pending 变更，记录 marker 信号）
            coordinator.pollBuildMarker();
            coordinator.onFileChange(new FileChange(resource, root, FileChangeKind.MODIFY));
            await(() -> {
                Properties status = load(statusFile);
                return "reloaded".equals(status.getProperty("status"))
                        && status.getProperty("resources", "").contains("application.properties");
            }, 2000);
        } finally {
            coordinator.close();
            clearProperties();
        }
    }

    @Test
    void derivesPerClassOutcomesFromRedefinitionResult() {
        Set<String> requested = new LinkedHashSet<>(List.of("java.lang.String", "x.Bad", "x.Unchanged"));
        RedefinitionResult result = new RedefinitionResult(
                List.of(String.class), List.of("x.Skip"), List.of("x.Bad: boom"), List.of("x.Bad: 需要 JBR"));
        List<Outcome> outcomes = ReloadCoordinator.deriveOutcomes(requested, result);
        assertEquals(List.of(
                new Outcome("java.lang.String", "applied", "redefined"),
                new Outcome("x.Bad", "rejected", "boom；需要 JBR"),
                new Outcome("x.Unchanged", "skipped", "unchanged or not loaded"),
                new Outcome("x.Skip", "skipped", "skipped (not loaded, unchanged or unresolved)")),
                outcomes);
    }

    @Test
    void prefersEngineProvidedOutcomesAndSupplementsRequestedClasses() {
        RedefinitionResult result = new RedefinitionResult(List.of(), List.of(), List.of(), List.of(),
                List.of(new Outcome("x.A", "applied", "custom reason")));
        List<Outcome> outcomes = ReloadCoordinator.deriveOutcomes(
                new LinkedHashSet<>(List.of("x.A", "x.B")), result);
        assertEquals(List.of(
                new Outcome("x.A", "applied", "custom reason"),
                new Outcome("x.B", "skipped", "unchanged or not loaded")),
                outcomes);
    }

    @Test
    void awaitReloadCompleteReturnsFalseBeforeAnyFlush() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path statusFile = tempDir.resolve("status.properties");
        ReloadCoordinator coordinator = newCoordinator(root, null, statusFile, 4000L);
        try {
            ReloadCoordinator.AwaitResult result = coordinator.awaitReloadComplete(0, 100);
            assertEquals(false, result.completed());
            assertEquals(0L, result.generation());
        } finally {
            coordinator.close();
            clearProperties();
        }
    }

    @Test
    void awaitReloadCompleteWaitsForFlushCompletion() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path resource = root.resolve("app.yml");
        Files.writeString(resource, "a=1", StandardCharsets.UTF_8);
        Path statusFile = tempDir.resolve("status.properties");
        // 不使用 build marker（立即 flush 会与 await 产生竞态），用普通防抖保证 await 先于 flush 到达
        ReloadCoordinator coordinator = newCoordinator(root, null, statusFile, 4000L);
        try {
            coordinator.onFileChange(new FileChange(resource, root, FileChangeKind.MODIFY));
            ReloadCoordinator.AwaitResult result = coordinator.awaitReloadComplete(0, 6000);
            assertEquals(true, result.completed());
            assertTrue(result.generation() > 0);
            assertEquals(0, result.summary().failed(), "资源变更不应产生失败");
        } finally {
            coordinator.close();
            clearProperties();
        }
    }

    private ReloadCoordinator newCoordinator(Path root, Path marker, Path statusFile, long debounce) {
        System.setProperty("hotreload.watch", root.toString());
        System.setProperty("hotreload.debounce", String.valueOf(debounce));
        System.setProperty("hotreload.status-file", statusFile.toString());
        System.setProperty("hotreload.reset-statics", "false");
        if (marker == null) {
            System.clearProperty("hotreload.build-marker");
        } else {
            System.setProperty("hotreload.build-marker", marker.toString());
        }
        HotReloadConfig config = HotReloadConfig.load();
        StatusReporter.configure(statusFile, "standard");
        ClassRedefinitionEngine engine = new ClassRedefinitionEngine(stubInstrumentation(), List.of(root));
        return new ReloadCoordinator(config, engine, new PluginManager(null));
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

    private static void clearProperties() {
        System.clearProperty("hotreload.watch");
        System.clearProperty("hotreload.debounce");
        System.clearProperty("hotreload.status-file");
        System.clearProperty("hotreload.reset-statics");
        System.clearProperty("hotreload.build-marker");
    }

    private static void await(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "condition not met within " + timeoutMillis + "ms");
    }

    private static Properties load(Path file) {
        Properties properties = new Properties();
        if (!Files.isRegularFile(file)) {
            return properties;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | RuntimeException e) {
            return new Properties();
        }
        return properties;
    }
}
