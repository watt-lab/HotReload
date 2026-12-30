package lab.watt.hotreload.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HotReloadConfigTest {

    @Test
    void defaults() {
        HotReloadConfig config = HotReloadConfig.load();
        assertEquals(400L, config.debounceMillis());
        assertTrue(config.autoWatchClasspath());
        assertEquals("INFO", config.logLevel());
        assertNull(config.statusFile());
        assertNull(config.logFile());
        assertNull(config.buildMarkerPath());
        assertTrue(config.resolveWatchPaths().isEmpty());
    }

    @Test
    void readsBuildMarkerPathFromSystemProperty() {
        System.setProperty("hotreload.build-marker", "D:/tmp/build.done");
        try {
            assertEquals(Path.of("D:/tmp/build.done").toAbsolutePath().normalize(),
                    HotReloadConfig.load().buildMarkerPath());
        } finally {
            System.clearProperty("hotreload.build-marker");
        }
    }

    @Test
    void readsSystemProperties() {
        System.setProperty("hotreload.watch", "D:/tmp/a; D:/tmp/b");
        System.setProperty("hotreload.debounce", "150");
        System.setProperty("hotreload.status-file", "D:/tmp/status.properties");
        try {
            HotReloadConfig config = HotReloadConfig.load();
            List<Path> paths = config.resolveWatchPaths();
            assertEquals(2, paths.size());
            assertEquals("D:/tmp/a", paths.get(0).toString().replace('\\', '/'));
            assertEquals("D:/tmp/b", paths.get(1).toString().replace('\\', '/'));
            assertEquals(150L, config.debounceMillis());
            assertEquals(Path.of("D:/tmp/status.properties"), config.statusFile());
        } finally {
            System.clearProperty("hotreload.watch");
            System.clearProperty("hotreload.debounce");
            System.clearProperty("hotreload.status-file");
        }
    }

    @Test
    void controlTokenDefaultsEmptyAndReadsSystemProperty() {
        assertTrue(HotReloadConfig.load().controlToken().isEmpty());
        System.setProperty("hotreload.control-token", "  s3cret-token ");
        try {
            assertEquals("s3cret-token", HotReloadConfig.load().controlToken());
        } finally {
            System.clearProperty("hotreload.control-token");
        }
    }

    @Test
    void debounceIsClamped() {
        System.setProperty("hotreload.debounce", "10");
        try {
            assertEquals(50L, HotReloadConfig.load().debounceMillis());
        } finally {
            System.clearProperty("hotreload.debounce");
        }
    }
}
