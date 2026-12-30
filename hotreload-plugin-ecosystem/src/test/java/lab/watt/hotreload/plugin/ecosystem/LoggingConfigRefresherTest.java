package lab.watt.hotreload.plugin.ecosystem;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * US4：Logback / Log4j2 配置重载测试（真实 Logback 1.5.38；本地无 log4j-core 仅测类缺失守卫路径）。
 */
class LoggingConfigRefresherTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void resetBefore() {
        loggerContext().reset();
    }

    @AfterEach
    void resetAfter() {
        loggerContext().reset();
    }

    @Test
    void reloadsLogbackWhenRootLevelChanges() throws Exception {
        Path config = tempDir.resolve("logback.xml");
        writeLogbackConfig(config, "ERROR");
        configureDirectly(config);
        assertEquals(Level.ERROR, effectiveLevel("probe-before"));
        assertFalse(LoggerFactory.getLogger("probe-before").isDebugEnabled());

        writeLogbackConfig(config, "DEBUG");
        LoggingConfigRefresher.refresh(List.of(config));

        Logger probe = (Logger) LoggerFactory.getLogger("probe-after");
        assertEquals(Level.DEBUG, probe.getEffectiveLevel());
        assertTrue(probe.isDebugEnabled());
    }

    @Test
    void reloadsLogbackSpringNamedConfig() throws Exception {
        Path config = tempDir.resolve("logback-spring.xml");
        writeLogbackConfig(config, "ERROR");
        configureDirectly(config);
        assertEquals(Level.ERROR, effectiveLevel("probe-spring-before"));

        writeLogbackConfig(config, "WARN");
        LoggingConfigRefresher.refresh(List.of(config));

        assertEquals(Level.WARN, effectiveLevel("probe-spring-after"));
    }

    @Test
    void invalidLogbackConfigKeepsPreviousConfiguration() throws Exception {
        Path config = tempDir.resolve("logback.xml");
        writeLogbackConfig(config, "INFO");
        configureDirectly(config);
        assertEquals(Level.INFO, effectiveLevel("probe-keep"));

        Files.writeString(config, "<configuration><root level=\"DEBUG\"><broken", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> LoggingConfigRefresher.refresh(List.of(config)));

        Logger kept = (Logger) LoggerFactory.getLogger("probe-keep");
        assertEquals(Level.INFO, kept.getEffectiveLevel());
        assertFalse(kept.isDebugEnabled());
        assertDoesNotThrow(() -> kept.info("old logging configuration still works"));
    }

    @Test
    void semanticalInvalidLogbackConfigKeepsPreviousConfiguration() throws Exception {
        Path config = tempDir.resolve("logback.xml");
        writeLogbackConfig(config, "INFO");
        configureDirectly(config);

        // 合法 XML 但 Logback 配置错误（appender 类不存在 → 配置阶段记录 ERROR 状态）
        Files.writeString(config,
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<configuration>\n"
                        + "  <appender name=\"BROKEN\" class=\"com.example.DoesNotExistAppender\"/>\n"
                        + "  <root level=\"DEBUG\"><appender-ref ref=\"BROKEN\"/></root>\n"
                        + "</configuration>\n",
                StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> LoggingConfigRefresher.refresh(List.of(config)));

        // 旧配置应保持不变（INFO）
        assertEquals(Level.INFO, effectiveLevel("probe-keep-2"));
    }

    @Test
    void ignoresNonLoggingResources() throws Exception {
        Path config = tempDir.resolve("logback.xml");
        writeLogbackConfig(config, "INFO");
        configureDirectly(config);

        Path application = tempDir.resolve("application.properties");
        Files.writeString(application, "server.port=8080\n", StandardCharsets.UTF_8);
        LoggingConfigRefresher.refresh(List.of(application));

        assertEquals(Level.INFO, effectiveLevel("probe-non-log"));
    }

    @Test
    void skipsMissingAndNullPathsSafely() {
        Path missing = tempDir.resolve("logback.xml");
        assertDoesNotThrow(() -> LoggingConfigRefresher.refresh(
                java.util.Arrays.asList(missing, null, tempDir.resolve("sub/log4j2.xml"))));
    }

    @Test
    void log4j2ConfigIsSafelySkippedWithoutCoreClass() throws Exception {
        Path config = tempDir.resolve("log4j2.xml");
        Files.writeString(config,
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Configuration/>\n", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> LoggingConfigRefresher.refresh(List.of(config)));
        assertDoesNotThrow(() -> LoggingConfigRefresher.refresh(List.of(tempDir.resolve("log4j2.properties"))));
    }

    private static LoggerContext loggerContext() {
        return (LoggerContext) LoggerFactory.getILoggerFactory();
    }

    private static Level effectiveLevel(String loggerName) {
        return ((Logger) LoggerFactory.getLogger(loggerName)).getEffectiveLevel();
    }

    private static void configureDirectly(Path file) throws Exception {
        LoggerContext context = loggerContext();
        context.reset();
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(file.toFile());
    }

    private static void writeLogbackConfig(Path file, String rootLevel) throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<configuration>\n"
                + "  <appender name=\"CONSOLE\" class=\"ch.qos.logback.core.ConsoleAppender\">\n"
                + "    <encoder>\n"
                + "      <pattern>%msg%n</pattern>\n"
                + "    </encoder>\n"
                + "  </appender>\n"
                + "  <root level=\"" + rootLevel + "\">\n"
                + "    <appender-ref ref=\"CONSOLE\"/>\n"
                + "  </root>\n"
                + "</configuration>\n";
        Files.writeString(file, xml, StandardCharsets.UTF_8);
    }
}
