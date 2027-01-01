package lab.watt.hotreload.core;

import lab.watt.hotreload.core.redefine.RedefinitionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class StatusReporterTest {

    @Test
    void writesStartedReloadedAndFailedStatus(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("status.properties");
        StatusReporter.configure(file, "enhanced");
        Properties started = load(file);
        assertEquals("started", started.getProperty("status"));
        assertEquals("enhanced", started.getProperty("mode"));
        assertEquals("", started.getProperty("outcomes"));

        StatusReporter.report(List.of("a.B"), List.of("app.yml"), List.of(), List.of());
        Properties reloaded = load(file);
        assertEquals("reloaded", reloaded.getProperty("status"));
        assertEquals("a.B", reloaded.getProperty("redefined"));
        assertEquals("app.yml", reloaded.getProperty("resources"));
        assertEquals("", reloaded.getProperty("outcomes"));

        StatusReporter.report(List.of(), List.of(), List.of("a.B: boom"), List.of("a.B: 需要 JBR"));
        Properties failed = load(file);
        assertEquals("failed", failed.getProperty("status"));
        assertEquals("a.B: boom", failed.getProperty("failed"));
        assertEquals("a.B: 需要 JBR", failed.getProperty("hints"));
        long seqStarted = Long.parseLong(started.getProperty("seq"));
        long seqFailed = Long.parseLong(failed.getProperty("seq"));
        assertEquals(seqStarted + 2, seqFailed);
    }

    @Test
    void writesOutcomesAsSingleLineProperty(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("status.properties");
        StatusReporter.configure(file, "standard");
        StatusReporter.report(List.of("a.B"), List.of("app.yml"), List.of("c.D: boom"),
                List.of("c.D: 需要 JBR"),
                List.of(new RedefinitionResult.Outcome("a.B", "applied", "redefined"),
                        new RedefinitionResult.Outcome("c.D", "rejected", "boom\n需要 JBR"),
                        new RedefinitionResult.Outcome("e.F", "skipped", "unchanged or not loaded")));
        Properties properties = load(file);
        assertEquals("failed", properties.getProperty("status"));
        String outcomes = properties.getProperty("outcomes");
        assertEquals("a.B|applied|redefined; c.D|rejected|boom 需要 JBR; e.F|skipped|unchanged or not loaded",
                outcomes);
        assertFalse(outcomes.contains("\n"));
        assertFalse(outcomes.contains("\r"));
    }

    @Test
    void writesReloadTimingsAsTimingsProperties(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("status.properties");
        StatusReporter.configure(file, "standard");
        StatusReporter.report(List.of("a.B"), List.of(), List.of(), List.of(), List.of(),
                new ReloadTimings(400L, 1L, 80L, 10L, 30L, 5L, 20L, 8L, 123L,
                        orderedPluginTimings()));
        Properties properties = load(file);
        assertEquals("400", properties.getProperty("timings.debounce"));
        assertEquals("1", properties.getProperty("timings.collect"));
        assertEquals("80", properties.getProperty("timings.engine"));
        assertEquals("10", properties.getProperty("timings.safetyGate"));
        assertEquals("30", properties.getProperty("timings.phaseA"));
        assertEquals("5", properties.getProperty("timings.phaseB"));
        assertEquals("20", properties.getProperty("timings.phaseC"));
        assertEquals("8", properties.getProperty("timings.plugins"));
        assertEquals("123", properties.getProperty("timings.total"));
        assertEquals("2", properties.getProperty("timings.pluginCount"));
        assertEquals("livereload,spring", properties.getProperty("timings.pluginNames"));
        assertEquals("2,6", properties.getProperty("timings.pluginTimes"));

        ReloadTimings roundtrip = ReloadTimings.load(properties);
        assertEquals(123L, roundtrip.totalMs());
        assertEquals(400L, roundtrip.debounceMs());
        assertEquals(orderedPluginTimings(), roundtrip.pluginTimings());
    }

    /** 保序插件计时（避免 Map.of 迭代顺序不稳定导致断言偶发失败）。 */
    private static Map<String, Long> orderedPluginTimings() {
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("livereload", 2L);
        map.put("spring", 6L);
        return map;
    }

    @Test
    void persistsStartupTimingsAcrossReports(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("status.properties");
        StatusReporter.configure(file, "standard");
        StatusReporter.report(List.of("a.B"), List.of(), List.of(), List.of());
        assertNull(load(file).getProperty("startupTimings"), "未设置时无该属性");

        StatusReporter.setStartupTimings("config=1,plugins=2,watch=3,control=4");
        StatusReporter.report(List.of(), List.of(), List.of(), List.of());
        Properties properties = load(file);
        assertEquals("config=1,plugins=2,watch=3,control=4", properties.getProperty("startupTimings"));

        StatusReporter.setStartupTimings(null);
        StatusReporter.report(List.of(), List.of(), List.of(), List.of());
        assertNull(load(file).getProperty("startupTimings"), "清除后不再写入");
    }

    private static Properties load(Path file) throws Exception {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }
}
