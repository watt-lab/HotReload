package lab.watt.hotreload.core;

import lab.watt.hotreload.core.redefine.RedefinitionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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

    private static Properties load(Path file) throws Exception {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }
}
