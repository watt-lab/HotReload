package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringConfigRefresherTest {
    static class ConfigBean {
        @Value("${reloadtest.greeting:default}") String greeting;
    }

    @Test
    void reloadsMultiDocumentYamlRespectingActiveProfiles(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("application.yml");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("dev");
            context.registerBean("configBean", ConfigBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            assertEquals("default", context.getBean(ConfigBean.class).greeting);

            // 多文档 YAML（含 --- 与 on-profile 分档段，与真实 application.yml 一致）应能解析
            Files.writeString(file,
                    "reloadtest:\n  greeting: base\n"
                            + "---\n"
                            + "spring:\n  config:\n    activate:\n      on-profile: dev\n"
                            + "reloadtest:\n  greeting: dev-value\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("dev-value", context.getBean(ConfigBean.class).greeting);

            // 未激活 profile 的文档不得覆盖基础值
            Files.writeString(file,
                    "reloadtest:\n  greeting: base2\n"
                            + "---\n"
                            + "spring:\n  config:\n    activate:\n      on-profile: prod\n"
                            + "reloadtest:\n  greeting: prod-value\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("base2", context.getBean(ConfigBean.class).greeting);
        }
    }

    @Test
    void parseFailureLogsRootCauseAndStackInsteadOfOnlyInvocationTargetException(@TempDir Path directory)
            throws Exception {
        Path file = directory.resolve("application.yml");
        Files.writeString(file, "reloadtest: [unterminated\n");
        PrintStream original = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            SpringConfigRefresher.refresh(List.of(file));
        } finally {
            System.setErr(original);
        }
        String output = err.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("cannot parse config file"), output);
        assertTrue(output.contains("org.yaml.snakeyaml"), "应输出 SnakeYAML 根因: " + output);
        assertTrue(output.contains("    at "), "应包含关键堆栈: " + output);
        assertFalse(output.contains("cannot parse config file " + file + ": java.lang.reflect.InvocationTargetException"),
                "不应只打印裸 InvocationTargetException: " + output);
    }

    @Test
    void warnsRestartRequiredForStartupOnlyServerConfig(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("application.yml");
        Files.writeString(file, "server:\n  tomcat:\n    threads:\n      max: 128\n");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            SpringContextRegistry.registerContext(context);
            PrintStream original = System.err;
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            try {
                SpringConfigRefresher.refresh(List.of(file));
            } finally {
                System.setErr(original);
            }
            String output = err.toString(StandardCharsets.UTF_8);
            assertTrue(output.contains("restart required"), output);
            assertTrue(output.contains("server.tomcat.threads.max"), output);
        }
    }

    @Test
    void reloadsYamlAndFallsBackWhenKeyOrFileIsRemoved(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("reloadtest.yml");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("configBean", ConfigBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);
            assertEquals("default", context.getBean(ConfigBean.class).greeting);

            Files.writeString(file, "reloadtest:\n  greeting: hello\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("hello", context.getBean(ConfigBean.class).greeting);

            Files.writeString(file, "reloadtest:\n  greeting: updated\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("updated", context.getBean(ConfigBean.class).greeting);

            Files.writeString(file, "reloadtest: [unterminated\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("updated", context.getBean(ConfigBean.class).greeting);

            Files.writeString(file, "reloadtest:\n  other: value\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("default", context.getBean(ConfigBean.class).greeting);

            Files.writeString(file, "reloadtest:\n  greeting: again\n");
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("again", context.getBean(ConfigBean.class).greeting);
            Files.delete(file);
            SpringConfigRefresher.refresh(List.of(file));
            assertEquals("default", context.getBean(ConfigBean.class).greeting);
        }
    }
}
