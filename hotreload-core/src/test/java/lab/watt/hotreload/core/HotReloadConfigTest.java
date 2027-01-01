package lab.watt.hotreload.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void stallTimeoutDefaultsAndReadsSystemProperty() {
        assertEquals(15000L, HotReloadConfig.load().stallTimeoutMs(), "卡顿 watchdog 默认阈值 15000ms");
        System.setProperty("hotreload.stall-timeout-ms", "1234");
        try {
            assertEquals(1234L, HotReloadConfig.load().stallTimeoutMs());
        } finally {
            System.clearProperty("hotreload.stall-timeout-ms");
        }
        System.setProperty("hotreload.stall-timeout-ms", "0");
        try {
            assertEquals(0L, HotReloadConfig.load().stallTimeoutMs(), "0 表示关闭 watchdog");
        } finally {
            System.clearProperty("hotreload.stall-timeout-ms");
        }
        System.setProperty("hotreload.stall-timeout-ms", "abc");
        try {
            assertEquals(15000L, HotReloadConfig.load().stallTimeoutMs(), "非法值回退默认");
        } finally {
            System.clearProperty("hotreload.stall-timeout-ms");
        }
    }

    @Test
    void perfLogAndSlowPluginThresholdDefaultsAndOverrides() {
        assertFalse(HotReloadConfig.load().perfLog(), "perf-log 默认关闭");
        assertEquals(500L, HotReloadConfig.load().slowPluginThresholdMs(), "慢插件阈值默认 500ms");
        System.setProperty("hotreload.perf-log", "true");
        System.setProperty("hotreload.slow-plugin-ms", "120");
        try {
            assertTrue(HotReloadConfig.load().perfLog());
            assertEquals(120L, HotReloadConfig.load().slowPluginThresholdMs());
        } finally {
            System.clearProperty("hotreload.perf-log");
            System.clearProperty("hotreload.slow-plugin-ms");
        }
    }

    @Test
    void extraClasspathAndWatchResourcesDefaultsEmpty() {
        assertTrue(HotReloadConfig.load().extraClasspath().isEmpty(), "extra-classpath 默认空");
        assertTrue(HotReloadConfig.load().watchResources().isEmpty(), "watch-resources 默认空");
    }

    @Test
    void readsExtraClasspathAndWatchResourcesFromSystemProperty() {
        System.setProperty("hotreload.extra-classpath", " D:/ovr/a ; D:/ovr/b ");
        System.setProperty("hotreload.watch-resources", "D:/res/c, D:/res/d");
        try {
            List<Path> extra = HotReloadConfig.load().extraClasspath();
            assertEquals(2, extra.size());
            assertEquals(Path.of("D:/ovr/a").toAbsolutePath().normalize(), extra.get(0));
            assertEquals(Path.of("D:/ovr/b").toAbsolutePath().normalize(), extra.get(1));
            List<Path> resources = HotReloadConfig.load().watchResources();
            assertEquals(2, resources.size());
            assertEquals(Path.of("D:/res/c").toAbsolutePath().normalize(), resources.get(0));
            assertEquals(Path.of("D:/res/d").toAbsolutePath().normalize(), resources.get(1));
        } finally {
            System.clearProperty("hotreload.extra-classpath");
            System.clearProperty("hotreload.watch-resources");
        }
    }
}
