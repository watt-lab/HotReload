package lab.watt.hotreload.core.plugin;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ClassFilesDeletedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginManagerTest {

    @Test
    void disabledPluginIsNotInitializedAndReceivesNoEvents() {
        FakePlugin spring = new FakePlugin("spring");
        FakePlugin mybatis = new FakePlugin("mybatis-plus");
        FakePlugin ecosystem = new FakePlugin("ecosystem");
        PluginEnvironment environment = new PluginEnvironment(null, List.of(), Map.of());
        PluginManager manager = new PluginManager(environment, List.of(spring, mybatis, ecosystem),
                HotReloadConfig.parseDisabledPluginNames("SPRING; mybatis-plus"));

        manager.init();

        assertEquals(0, spring.initCalls);
        assertEquals(0, spring.eventCalls());
        assertEquals(0, mybatis.initCalls);
        assertEquals(0, mybatis.eventCalls());
        assertEquals(1, ecosystem.initCalls);
        assertEquals(List.of(ecosystem), manager.plugins());

        manager.fireClassesRedefined(new ClassesRedefinedEvent(List.of()));
        manager.fireResourceChanged(new ResourceChangedEvent(List.of(Path.of("application.yml"))));
        manager.fireClassFilesAdded(new ClassFilesAddedEvent(List.of("demo.NewClass")));
        manager.fireClassFilesDeleted(new ClassFilesDeletedEvent(List.of("demo.OldClass")));

        assertEquals(4, ecosystem.eventCalls());
        assertEquals(List.of("redefined", "resource", "added", "deleted"), ecosystem.events);
        assertEquals(0, spring.eventCalls());
        assertEquals(0, mybatis.eventCalls());
    }

    @Test
    void disabledPluginsResolvedFromEnvironmentProperties() {
        FakePlugin spring = new FakePlugin("Spring");
        FakePlugin mybatis = new FakePlugin("mybatis-plus");
        PluginEnvironment environment = new PluginEnvironment(null, List.of(),
                Map.of("hotreload.disabled-plugins", " spring , ; MYBATIS-PLUS ,, "));
        PluginManager manager = new PluginManager(environment, List.of(spring, mybatis));

        manager.init();

        assertEquals(0, spring.initCalls);
        assertEquals(0, mybatis.initCalls);
        assertTrue(manager.plugins().isEmpty());
    }

    @Test
    void disabledPluginsParsedFromSystemPropertyFallback() {
        System.setProperty("hotreload.disabled-plugins", "spring");
        try {
            FakePlugin spring = new FakePlugin("spring");
            FakePlugin ecosystem = new FakePlugin("ecosystem");
            PluginEnvironment environment = new PluginEnvironment(null, List.of(), Map.of());
            PluginManager manager = new PluginManager(environment, List.of(spring, ecosystem));

            manager.init();

            assertEquals(0, spring.initCalls);
            assertEquals(1, ecosystem.initCalls);
            assertEquals(List.of(ecosystem), manager.plugins());
        } finally {
            System.clearProperty("hotreload.disabled-plugins");
        }
    }

    @Test
    void unknownDisabledPluginNameIsIgnored() {
        FakePlugin spring = new FakePlugin("spring");
        PluginEnvironment environment = new PluginEnvironment(null, List.of(), Map.of());
        PluginManager manager = new PluginManager(environment, List.of(spring),
                Set.of("no-such-plugin"));

        manager.init();

        assertEquals(1, spring.initCalls);
        assertEquals(List.of(spring), manager.plugins());

        manager.fireResourceChanged(new ResourceChangedEvent(List.of(Path.of("a.yml"))));
        assertEquals(1, spring.eventCalls());
    }

    @Test
    void allPluginsActiveWhenNothingDisabled() {
        FakePlugin spring = new FakePlugin("spring");
        FakePlugin mybatis = new FakePlugin("mybatis-plus");
        PluginEnvironment environment = new PluginEnvironment(null, List.of(), Map.of());
        PluginManager manager = new PluginManager(environment, List.of(spring, mybatis),
                Set.of());

        manager.init();
        manager.fireClassesRedefined(new ClassesRedefinedEvent(List.of()));

        assertEquals(1, spring.initCalls);
        assertEquals(1, mybatis.initCalls);
        assertEquals(1, spring.eventCalls());
        assertEquals(1, mybatis.eventCalls());
        assertEquals(List.of(spring, mybatis), manager.plugins());
    }

    private static final class FakePlugin implements ReloadPlugin {
        private final String name;
        private int initCalls;
        private final List<String> events = new ArrayList<>();

        private FakePlugin(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void init(PluginEnvironment environment) {
            initCalls++;
        }

        @Override
        public void onClassesRedefined(ClassesRedefinedEvent event) {
            events.add("redefined");
        }

        @Override
        public void onResourceChanged(ResourceChangedEvent event) {
            events.add("resource");
        }

        @Override
        public void onClassFilesAdded(ClassFilesAddedEvent event) {
            events.add("added");
        }

        @Override
        public void onClassFilesDeleted(ClassFilesDeletedEvent event) {
            events.add("deleted");
        }

        private int eventCalls() {
            return events.size();
        }
    }
}
