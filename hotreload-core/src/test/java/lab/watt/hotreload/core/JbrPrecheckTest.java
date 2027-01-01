package lab.watt.hotreload.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JBR 预检纯函数测试：覆盖 JBR/增强、JFR、G1/CodeCache、Async Stack Traces、TieredStopAtLevel 等分支。
 */
class JbrPrecheckTest {

    @Test
    void notJbrWithEnhancedFlagWarnsAndRunsMethodBody() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition"), false);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_NOT_JBR".equals(w.code())));
        assertEquals(JbrPrecheck.MODE_METHOD_BODY, result.runMode());
        // enhanced 反映参数是否存在；非 JBR 下实际运行模式仍为 method-body
        assertTrue(result.enhanced());
    }

    @Test
    void jbrWithoutEnhancedAdvisesStructureMode() {
        JbrPrecheck.Result result = JbrPrecheck.run(List.of(), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_NO_ENHANCED".equals(w.code())));
        assertEquals(JbrPrecheck.MODE_METHOD_BODY, result.runMode());
    }

    @Test
    void jbrEnhancedAndJfrWarns() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:StartFlightRecording=duration=60s"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_JFR".equals(w.code())));
        assertEquals(JbrPrecheck.MODE_STRUCTURE, result.runMode());
    }

    @Test
    void jbrEnhancedAndG1WarnsCodeCache() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:+UseG1GC"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_CODECACHE".equals(w.code())));
    }

    @Test
    void jbrEnhancedG1WithCodeCacheMitigationIsClean() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:+UseG1GC",
                        "-XX:ReservedCodeCacheSize=512m", "-XX:+UseCodeCacheFlushing",
                        "-XX:TieredStopAtLevel=1"), true);
        assertFalse(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_CODECACHE".equals(w.code())));
        assertFalse(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_CODECACHE_SIZE".equals(w.code())));
    }

    @Test
    void useCodeCacheFlushingLastFlagWins() {
        assertTrue(JbrPrecheck.hasUseCodeCacheFlushing(List.of("-XX:+UseCodeCacheFlushing")));
        assertFalse(JbrPrecheck.hasUseCodeCacheFlushing(
                List.of("-XX:+UseCodeCacheFlushing", "-XX:-UseCodeCacheFlushing")));
    }

    @Test
    void jbrEnhancedWithSmallReservedCodeCacheWarns() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:ReservedCodeCacheSize=128m"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_CODECACHE_SIZE".equals(w.code())));
    }

    @Test
    void jbrEnhancedWithAsyncStackTracesWarns() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:+UseAsyncStackTraces"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_ASYNC_STACK".equals(w.code())));
    }

    @Test
    void jbrEnhancedWithIdeaDebuggerAgentWarns() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition",
                        "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:5005",
                        "-javaagent:/opt/idea/lib/idea_rt.jar=54321"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_ASYNC_STACK".equals(w.code())));
    }

    @Test
    void jbrEnhancedWithNormalIdeaRunAgentIsClean() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:TieredStopAtLevel=1",
                        "-XX:ReservedCodeCacheSize=512m", "-XX:+UseCodeCacheFlushing",
                        "-javaagent:/opt/idea/lib/idea_rt.jar=54321"), true);
        assertFalse(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_ASYNC_STACK".equals(w.code())));
    }

    @Test
    void jbrEnhancedWithoutTieredAdvisesPerformance() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition"), true);
        assertTrue(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_TIERED".equals(w.code())));
    }

    @Test
    void jbrEnhancedWithTieredOneIsClean() {
        JbrPrecheck.Result result = JbrPrecheck.run(
                List.of("-XX:+AllowEnhancedClassRedefinition", "-XX:TieredStopAtLevel=1"), true);
        assertFalse(result.warnings().stream().anyMatch(w -> "JBR_PRECHECK_TIERED".equals(w.code())));
        assertEquals(JbrPrecheck.MODE_STRUCTURE, result.runMode());
    }

    @Test
    void g1DetectedByDefaultWhenNoGcFlag() {
        assertTrue(JbrPrecheck.isG1(List.of("-Xmx512m")));
    }

    @Test
    void g1NotDetectedWhenExplicitlyDisabled() {
        assertFalse(JbrPrecheck.isG1(List.of("-XX:-UseG1GC", "-XX:+UseZGC")));
    }

    @Test
    void reservedCodeCacheParsedInMb() {
        assertEquals(512, JbrPrecheck.reservedCodeCacheMb(List.of("-XX:ReservedCodeCacheSize=512m")));
        assertEquals(1024, JbrPrecheck.reservedCodeCacheMb(List.of("-XX:ReservedCodeCacheSize=1g")));
        assertEquals(0, JbrPrecheck.reservedCodeCacheMb(List.of()));
    }

    @Test
    void jfrDetectedFromFlightRecorderOptions() {
        assertTrue(JbrPrecheck.hasJfr(List.of("-XX:FlightRecorderOptions=stackdepth=128")));
    }
}
