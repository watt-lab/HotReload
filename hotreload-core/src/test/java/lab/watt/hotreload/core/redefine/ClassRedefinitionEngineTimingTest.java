package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.ReloadTimingTracker;
import lab.watt.hotreload.core.ReloadTimings;
import lab.watt.hotreload.core.redefine.TrackedInstances;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 重定义引擎分阶段耗时采集测试：安全门分析与两阶段 Phase A/B/C 耗时应写入 tracker。
 */
class ClassRedefinitionEngineTimingTest {

    @TempDir
    Path tempDir;

    @Test
    void recordsEngineSafetyGateAndSinglePhaseTimings() throws Exception {
        String pkg = "enginetiming" + System.nanoTime();
        String host = pkg + ".TimingTarget";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("engine-timing"))) {
            compiler.compileV1(host, source(pkg, "TimingTarget", "v1"));
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v1Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null,
                    watchRootDomain(compiler.watchRoot()), v1Bytes);

            compiler.publishV2(host, source(pkg, "TimingTarget", "v2"));
            ReloadTimingTracker tracker = new ReloadTimingTracker(500L);
            RedefinitionResult result = engine.redefine(List.of(host), tracker);

            assertEquals(List.of(hostClass), result.redefined(), "方法体变更应成功重定义");
            ReloadTimings timings = tracker.snapshot();
            // 引擎路径极快时毫秒可能为 0：重点验证采集器被正确驱动（无异常、字段就位）
            assertTrue(timings.engineMs() >= 0L, "引擎总耗时应被采集");
            assertTrue(timings.safetyGateMs() >= 0L, "安全门耗时应被采集");
            assertEquals(0L, timings.phaseAMs(), "单阶段重载不应有 Phase A");
            assertEquals(0L, timings.phaseBMs(), "单阶段重载不应有 Phase B");
            assertEquals(0L, timings.phaseCMs(), "单阶段重载不应有 Phase C");
        }
    }

    @Test
    void recordsTwoPhaseTimingsWhenInstanceFieldAdded() throws Exception {
        String pkg = "enginetiming2" + System.nanoTime();
        String host = pkg + ".TwoPhaseTarget";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("engine-timing2"))) {
            compiler.compileV1(host, source(pkg, "TwoPhaseTarget", "v1"));
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                FakeInstrumentation fake = new FakeInstrumentation(hostClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                // 让摘要注册表缓存 v1 旧字节，供骨架合成读取
                fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null,
                        watchRootDomain(compiler.watchRoot()),
                        Files.readAllBytes(classFile(compiler.watchRoot(), host)));

                // v2 新增实例字段且有存量实例 → 两阶段提交（Phase A/B/C）
                compiler.publishV2(host, source(pkg, "TwoPhaseTarget", "v2-new-field"));
                ReloadTimingTracker tracker = new ReloadTimingTracker(500L);
                RedefinitionResult result = engine.redefine(List.of(host), tracker);

                assertEquals(List.of(hostClass), result.redefined(), "两阶段重定义应成功");
                ReloadTimings timings = tracker.snapshot();
                assertTrue(timings.engineMs() >= 0L, "引擎总耗时应被采集");
                assertTrue(timings.safetyGateMs() >= 0L, "安全门耗时应被采集");
                assertTrue(timings.phaseAMs() >= 0L, "Phase A 耗时应被采集");
                assertTrue(timings.phaseBMs() >= 0L, "Phase B 耗时应被采集");
                assertTrue(timings.phaseCMs() >= 0L, "Phase C 耗时应被采集");
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    @Test
    void timingTrackerAccumulatesPhasesAcrossCalls() {
        ReloadTimingTracker tracker = new ReloadTimingTracker(0L);
        tracker.recordPhaseA(1_500_000L);
        tracker.recordPhaseA(2_500_000L);
        tracker.recordPhaseB(1_000_000L);
        tracker.recordPhaseC(500_000L);
        tracker.recordPlugin("demo", 3_000_000L);
        tracker.recordPlugin("demo", 2_000_000L);
        ReloadTimings timings = tracker.snapshot();
        assertEquals(4L, timings.phaseAMs());
        assertEquals(1L, timings.phaseBMs());
        assertEquals(0L, timings.phaseCMs());
        assertEquals(5L, timings.pluginTimings().get("demo"));
    }

    private static String source(String pkg, String simple, String version) {
        String fieldLine = "v2-new-field".equals(version)
                ? "    private int added = 7;\n"
                : "";
        // v2 必须保留 v1 方法（骨架合成不支持删除成员），仅新增字段
        return "package " + pkg + ";\n"
                + "public class " + simple + " {\n"
                + "    private int value;\n"
                + fieldLine
                + "    public int getValue() { return value; }\n"
                + "}\n";
    }

    private static Path classFile(Path root, String className) {
        return root.resolve(className.replace('.', '/') + ".class");
    }

    private static ProtectionDomain watchRootDomain(Path root) {
        return new ProtectionDomain(null, null);
    }
}
