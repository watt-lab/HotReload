package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.Lifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bean 刷新时 Lifecycle / SmartLifecycle 的停启：
 * 销毁前按 phase 从高到低、依赖方先停止；重建后按 phase 从低到高启动，
 * 原本未运行的 Bean 重建后保持停止，容器停止时不启动新实例。
 */
class SpringLifecycleReloadTest {

    private static final List<String> EVENTS = Collections.synchronizedList(new ArrayList<>());

    private AnnotationConfigApplicationContext context;

    static class Engine {
    }

    static class FirstWorker implements SmartLifecycle {
        private final Engine engine;
        private volatile boolean running;

        FirstWorker(Engine engine) {
            this.engine = engine;
        }

        Engine engine() {
            return engine;
        }

        @Override
        public void start() {
            running = true;
            EVENTS.add("start first");
        }

        @Override
        public void stop() {
            running = false;
            EVENTS.add("stop first");
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            callback.run();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public boolean isAutoStartup() {
            return true;
        }

        @Override
        public int getPhase() {
            return 1;
        }
    }

    static class SecondWorker implements SmartLifecycle {
        private final Engine engine;
        private volatile boolean running;

        SecondWorker(Engine engine) {
            this.engine = engine;
        }

        Engine engine() {
            return engine;
        }

        @Override
        public void start() {
            running = true;
            EVENTS.add("start second");
        }

        @Override
        public void stop() {
            running = false;
            EVENTS.add("stop second");
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            callback.run();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public boolean isAutoStartup() {
            return true;
        }

        @Override
        public int getPhase() {
            return 2;
        }
    }

    static class PlainWorker implements Lifecycle {
        private volatile boolean running;

        @Override
        public void start() {
            running = true;
            EVENTS.add("start plain");
        }

        @Override
        public void stop() {
            running = false;
            EVENTS.add("stop plain");
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class LifecycleConfig {
        @Bean
        Engine engine() {
            return new Engine();
        }

        @Bean
        FirstWorker firstWorker(Engine engine) {
            return new FirstWorker(engine);
        }

        @Bean
        SecondWorker secondWorker(Engine engine, FirstWorker firstWorker) {
            return new SecondWorker(engine);
        }

        @Bean
        PlainWorker plainWorker() {
            return new PlainWorker();
        }
    }

    @BeforeEach
    void setUp() {
        EVENTS.clear();
        context = new AnnotationConfigApplicationContext(LifecycleConfig.class);
        SpringContextRegistry.registerContext(context);
        EVENTS.clear();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void runningLifecycleBeansAreStoppedBeforeDestroyAndRestartedAfterRebuild() {
        FirstWorker first = context.getBean(FirstWorker.class);
        SecondWorker second = context.getBean(SecondWorker.class);
        PlainWorker plain = context.getBean(PlainWorker.class);
        plain.start();
        assertTrue(first.isRunning());
        assertTrue(second.isRunning());
        EVENTS.clear();

        SpringBeanRefresher.refreshForClasses(List.of(LifecycleConfig.class));

        assertEquals(List.of(
                        "stop second", "stop first", "stop plain",
                        "start plain", "start first", "start second"),
                EVENTS);
        FirstWorker newFirst = context.getBean(FirstWorker.class);
        SecondWorker newSecond = context.getBean(SecondWorker.class);
        PlainWorker newPlain = context.getBean(PlainWorker.class);
        assertNotSame(first, newFirst);
        assertNotSame(second, newSecond);
        assertNotSame(plain, newPlain);
        assertFalse(first.isRunning());
        assertFalse(second.isRunning());
        assertFalse(plain.isRunning());
        assertTrue(newFirst.isRunning());
        assertTrue(newSecond.isRunning());
        assertTrue(newPlain.isRunning());
        assertNotSame(first.engine(), newFirst.engine());
        assertTrue(newSecond.engine() == newFirst.engine());
    }

    @Test
    void lifecycleBeanThatWasNotRunningStaysStoppedAfterRebuild() {
        FirstWorker first = context.getBean(FirstWorker.class);
        SecondWorker second = context.getBean(SecondWorker.class);
        first.stop();
        assertFalse(first.isRunning());
        EVENTS.clear();

        SpringBeanRefresher.refreshForClasses(List.of(LifecycleConfig.class));

        assertEquals(List.of("stop second", "start second"), EVENTS);
        FirstWorker newFirst = context.getBean(FirstWorker.class);
        SecondWorker newSecond = context.getBean(SecondWorker.class);
        assertNotSame(first, newFirst);
        assertFalse(newFirst.isRunning());
        assertTrue(newSecond.isRunning());
    }

    @Test
    void stoppedContextDoesNotStartRebuiltLifecycleBeans() {
        context.stop();
        EVENTS.clear();

        SpringBeanRefresher.refreshForClasses(List.of(LifecycleConfig.class));

        assertEquals(Collections.emptyList(), EVENTS);
        FirstWorker newFirst = context.getBean(FirstWorker.class);
        SecondWorker newSecond = context.getBean(SecondWorker.class);
        assertFalse(newFirst.isRunning());
        assertFalse(newSecond.isRunning());

        context.start();
        assertTrue(newFirst.isRunning());
        assertTrue(newSecond.isRunning());
    }
}
