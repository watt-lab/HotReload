package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SpringConfigRefresherTest {
    static class ConfigBean {
        @Value("${reloadtest.greeting:default}") String greeting;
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
