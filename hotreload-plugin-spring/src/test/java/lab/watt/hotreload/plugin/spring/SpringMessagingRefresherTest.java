package lab.watt.hotreload.plugin.spring;

import org.apache.kafka.common.Metric;
import org.apache.kafka.common.MetricName;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.listener.MethodRabbitListenerEndpoint;
import org.springframework.amqp.rabbit.listener.RabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpoint;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.annotation.KafkaHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.KafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpoint;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.config.MethodKafkaListenerEndpoint;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.support.TopicPartitionOffset;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * US3（FR-020..024）消息监听器重注册回归测试。
 *
 * <p>使用真实 Spring 7 上下文 + {@code @EnableKafka}/{@code @EnableRabbit}，但通过自定义
 * {@link KafkaListenerContainerFactory}/{@link RabbitListenerContainerFactory} 返回可观察的桩容器，
 * 不连接任何 broker。断言：仅当前 Bean 的旧容器被停止并从注册表移除、新容器按最新注解参数注册、
 * 同容器其它 Bean 的容器零影响；类缺失的 JMS 路径安全跳过。</p>
 */
class SpringMessagingRefresherTest {

    private static final String JMS_PROCESSOR =
            "org.springframework.jms.annotation.JmsListenerAnnotationBeanPostProcessor";

    // ------------------------------------------------------------------
    // Kafka 测试 Bean 与配置
    // ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableKafka
    static class KafkaTestConfig {
    }

    static class KafkaBeanA {
        @KafkaListener(id = "kafka-a", topics = "${test.kafka.a.topic}")
        public void onMessage(String message) {
        }
    }

    static class KafkaBeanB {
        @KafkaListener(id = "kafka-b", topics = "${test.kafka.b.topic}")
        public void onMessage(String message) {
        }
    }

    static class KafkaMultiBean {
        @KafkaListener(id = "kafka-m1", topics = "topic-m1")
        public void first(String message) {
        }

        @KafkaListener(id = "kafka-m2", topics = "topic-m2")
        public void second(String message) {
        }

        @ComposedKafkaListener
        public void composed(String message) {
        }
    }

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @KafkaListener(id = "kafka-composed", topics = "topic-composed")
    @interface ComposedKafkaListener {
    }

    @KafkaListener(id = "kafka-class", topics = "topic-class")
    static class KafkaClassLevelBean {
        @KafkaHandler
        public void handleString(String payload) {
        }

        @KafkaHandler
        public void handleInteger(Integer payload) {
        }
    }

    // ------------------------------------------------------------------
    // Rabbit 测试 Bean 与配置
    // ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableRabbit
    static class RabbitTestConfig {
    }

    static class RabbitBeanA {
        @RabbitListener(id = "rabbit-a", queues = "${test.rabbit.a.queue}")
        public void onMessage(String message) {
        }
    }

    static class RabbitBeanB {
        @RabbitListener(id = "rabbit-b", queues = "${test.rabbit.b.queue}")
        public void onMessage(String message) {
        }
    }

    static class RabbitMultiBean {
        @RabbitListener(id = "rabbit-m1", queues = "queue-m1")
        public void first(String message) {
        }

        @RabbitListener(id = "rabbit-m2", queues = "queue-m2")
        public void second(String message) {
        }
    }

    @RabbitListener(id = "rabbit-class", queues = "queue-class")
    static class RabbitClassLevelBean {
        @RabbitHandler
        public void handleString(String payload) {
        }

        @RabbitHandler
        public void handleInteger(Integer payload) {
        }
    }

    /** 非监听器 Bean：用于覆盖“刷新普通类不影响已有监听容器”与 JMS 类缺失守卫路径。 */
    static class PlainBean {
        public void noop() {
        }
    }

    // ------------------------------------------------------------------
    // Kafka 测试
    // ------------------------------------------------------------------

    @Test
    void kafkaRefreshStopsOnlyTargetBeanContainersAndReRegistersWithNewTopic() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("test.kafka.a.topic", "topic-a-old");
        properties.put("test.kafka.b.topic", "topic-b");
        StubKafkaFactory factory = new StubKafkaFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("messaging-test", properties));
            context.getBeanFactory().registerSingleton("kafkaListenerContainerFactory", factory);
            context.register(KafkaTestConfig.class, KafkaBeanA.class, KafkaBeanB.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
            StubKafkaContainer oldA = (StubKafkaContainer) registry.getListenerContainer("kafka-a");
            StubKafkaContainer oldB = (StubKafkaContainer) registry.getListenerContainer("kafka-b");
            assertNotNull(oldA, "KafkaBeanA container should be registered on refresh");
            assertNotNull(oldB, "KafkaBeanB container should be registered on refresh");
            assertEquals(List.of("topic-a-old"), oldA.topics);
            assertEquals(List.of("topic-b"), oldB.topics);
            assertSame(context.getBean(KafkaBeanA.class), oldA.ownerBean);
            assertSame(context.getBean(KafkaBeanB.class), oldB.ownerBean);
            int createdBefore = factory.created.size();

            // 模拟类重定义后注解属性解析到新 topic
            properties.put("test.kafka.a.topic", "topic-a-new");
            SpringMessagingRefresher.refreshForClasses(List.of(KafkaBeanA.class));

            StubKafkaContainer newA = (StubKafkaContainer) registry.getListenerContainer("kafka-a");
            assertNotNull(newA, "KafkaBeanA should be re-registered");
            assertNotSame(oldA, newA, "old container must be replaced");
            assertEquals(1, oldA.stopCount, "old container of the refreshed bean must be stopped");
            assertEquals(List.of("topic-a-new"), newA.topics, "new container must use the new topic");
            assertFalse(registry.getListenerContainers().contains(oldA));
            assertEquals(createdBefore + 1, factory.created.size());

            // 其它 Bean 零误伤
            assertSame(oldB, registry.getListenerContainer("kafka-b"));
            assertEquals(0, oldB.stopCount, "container of another bean must not be stopped");
            assertEquals(List.of("topic-b"), oldB.topics);
            assertEquals(createdBefore + 1, factory.created.size());
        }
    }

    @Test
    void kafkaRefreshReRegistersMultipleMethodsAndComposedListener() {
        StubKafkaFactory factory = new StubKafkaFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("kafkaListenerContainerFactory", factory);
            context.register(KafkaTestConfig.class, KafkaMultiBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
            StubKafkaContainer old1 = (StubKafkaContainer) registry.getListenerContainer("kafka-m1");
            StubKafkaContainer old2 = (StubKafkaContainer) registry.getListenerContainer("kafka-m2");
            StubKafkaContainer oldComposed = (StubKafkaContainer) registry.getListenerContainer("kafka-composed");
            assertNotNull(old1);
            assertNotNull(old2);
            assertNotNull(oldComposed, "composed @KafkaListener annotation should be registered");
            assertEquals(List.of("topic-m1"), old1.topics);
            assertEquals(List.of("topic-m2"), old2.topics);
            assertEquals(List.of("topic-composed"), oldComposed.topics);
            int createdBefore = factory.created.size();

            SpringMessagingRefresher.refreshForClasses(List.of(KafkaMultiBean.class));

            StubKafkaContainer new1 = (StubKafkaContainer) registry.getListenerContainer("kafka-m1");
            StubKafkaContainer new2 = (StubKafkaContainer) registry.getListenerContainer("kafka-m2");
            StubKafkaContainer newComposed = (StubKafkaContainer) registry.getListenerContainer("kafka-composed");
            assertNotNull(new1);
            assertNotNull(new2);
            assertNotNull(newComposed);
            assertNotSame(old1, new1);
            assertNotSame(old2, new2);
            assertNotSame(oldComposed, newComposed);
            assertEquals(1, old1.stopCount);
            assertEquals(1, old2.stopCount);
            assertEquals(1, oldComposed.stopCount);
            assertEquals(List.of("topic-m1"), new1.topics);
            assertEquals(List.of("topic-m2"), new2.topics);
            assertEquals(List.of("topic-composed"), newComposed.topics);
            assertEquals(createdBefore + 3, factory.created.size());
        }
    }

    @Test
    void kafkaRefreshReRegistersClassLevelMultiMethodListener() {
        StubKafkaFactory factory = new StubKafkaFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("kafkaListenerContainerFactory", factory);
            context.register(KafkaTestConfig.class, KafkaClassLevelBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
            StubKafkaContainer old = (StubKafkaContainer) registry.getListenerContainer("kafka-class");
            assertNotNull(old, "class-level @KafkaListener container should be registered");
            assertEquals(List.of("topic-class"), old.topics);
            assertSame(context.getBean(KafkaClassLevelBean.class), old.ownerBean);

            SpringMessagingRefresher.refreshForClasses(List.of(KafkaClassLevelBean.class));

            StubKafkaContainer fresh = (StubKafkaContainer) registry.getListenerContainer("kafka-class");
            assertNotNull(fresh);
            assertNotSame(old, fresh);
            assertEquals(1, old.stopCount);
            assertEquals(List.of("topic-class"), fresh.topics);
            assertSame(context.getBean(KafkaClassLevelBean.class), fresh.ownerBean);
        }
    }

    // ------------------------------------------------------------------
    // Rabbit 测试
    // ------------------------------------------------------------------

    @Test
    void rabbitRefreshStopsOnlyTargetBeanContainersAndReRegistersWithNewQueue() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("test.rabbit.a.queue", "queue-a-old");
        properties.put("test.rabbit.b.queue", "queue-b");
        StubRabbitFactory factory = new StubRabbitFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("messaging-test", properties));
            context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
            context.register(RabbitTestConfig.class, RabbitBeanA.class, RabbitBeanB.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
            StubRabbitContainer oldA = (StubRabbitContainer) registry.getListenerContainer("rabbit-a");
            StubRabbitContainer oldB = (StubRabbitContainer) registry.getListenerContainer("rabbit-b");
            assertNotNull(oldA, "RabbitBeanA container should be registered on refresh");
            assertNotNull(oldB, "RabbitBeanB container should be registered on refresh");
            assertEquals(List.of("queue-a-old"), oldA.queues);
            assertEquals(List.of("queue-b"), oldB.queues);
            assertSame(context.getBean(RabbitBeanA.class), oldA.ownerBean);
            assertSame(context.getBean(RabbitBeanB.class), oldB.ownerBean);
            assertNotNull(oldA.getMessageListener(), "real Rabbit adapter should be attached to stub container");
            int createdBefore = factory.created.size();

            // 模拟类重定义后注解属性解析到新 queue
            properties.put("test.rabbit.a.queue", "queue-a-new");
            SpringMessagingRefresher.refreshForClasses(List.of(RabbitBeanA.class));

            StubRabbitContainer newA = (StubRabbitContainer) registry.getListenerContainer("rabbit-a");
            assertNotNull(newA, "RabbitBeanA should be re-registered");
            assertNotSame(oldA, newA, "old container must be replaced");
            assertEquals(1, oldA.stopCount, "old container of the refreshed bean must be stopped");
            assertEquals(List.of("queue-a-new"), newA.queues, "new container must use the new queue");
            assertFalse(registry.getListenerContainers().contains(oldA));
            assertEquals(createdBefore + 1, factory.created.size());

            // 其它 Bean 零误伤
            assertSame(oldB, registry.getListenerContainer("rabbit-b"));
            assertEquals(0, oldB.stopCount, "container of another bean must not be stopped");
            assertEquals(List.of("queue-b"), oldB.queues);
            assertEquals(createdBefore + 1, factory.created.size());
        }
    }

    @Test
    void rabbitRefreshReRegistersMultipleListenerMethods() {
        StubRabbitFactory factory = new StubRabbitFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
            context.register(RabbitTestConfig.class, RabbitMultiBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
            StubRabbitContainer old1 = (StubRabbitContainer) registry.getListenerContainer("rabbit-m1");
            StubRabbitContainer old2 = (StubRabbitContainer) registry.getListenerContainer("rabbit-m2");
            assertNotNull(old1);
            assertNotNull(old2);
            assertEquals(List.of("queue-m1"), old1.queues);
            assertEquals(List.of("queue-m2"), old2.queues);
            int createdBefore = factory.created.size();

            SpringMessagingRefresher.refreshForClasses(List.of(RabbitMultiBean.class));

            StubRabbitContainer new1 = (StubRabbitContainer) registry.getListenerContainer("rabbit-m1");
            StubRabbitContainer new2 = (StubRabbitContainer) registry.getListenerContainer("rabbit-m2");
            assertNotNull(new1);
            assertNotNull(new2);
            assertNotSame(old1, new1);
            assertNotSame(old2, new2);
            assertEquals(1, old1.stopCount);
            assertEquals(1, old2.stopCount);
            assertEquals(List.of("queue-m1"), new1.queues);
            assertEquals(List.of("queue-m2"), new2.queues);
            assertEquals(createdBefore + 2, factory.created.size());
        }
    }

    @Test
    void rabbitRefreshReRegistersClassLevelMultiMethodListener() {
        StubRabbitFactory factory = new StubRabbitFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("rabbitListenerContainerFactory", factory);
            context.register(RabbitTestConfig.class, RabbitClassLevelBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
            StubRabbitContainer old = (StubRabbitContainer) registry.getListenerContainer("rabbit-class");
            assertNotNull(old, "class-level @RabbitListener container should be registered");
            assertEquals(List.of("queue-class"), old.queues);
            assertSame(context.getBean(RabbitClassLevelBean.class), old.ownerBean);

            SpringMessagingRefresher.refreshForClasses(List.of(RabbitClassLevelBean.class));

            StubRabbitContainer fresh = (StubRabbitContainer) registry.getListenerContainer("rabbit-class");
            assertNotNull(fresh);
            assertNotSame(old, fresh);
            assertEquals(1, old.stopCount);
            assertEquals(List.of("queue-class"), fresh.queues);
            assertSame(context.getBean(RabbitClassLevelBean.class), fresh.ownerBean);
        }
    }

    // ------------------------------------------------------------------
    // JMS 守卫路径 / 非监听器类
    // ------------------------------------------------------------------

    @Test
    void jmsGuardSkipsSafelyWhenSpringJmsAbsentAndLeavesContainersUntouched() {
        boolean jmsPresent;
        try {
            Class.forName(JMS_PROCESSOR, false, SpringMessagingRefresherTest.class.getClassLoader());
            jmsPresent = true;
        } catch (ClassNotFoundException expected) {
            jmsPresent = false;
        }
        Assumptions.assumeFalse(jmsPresent, "spring-jms is present; class-presence guard path not exercised");

        StubKafkaFactory kafkaFactory = new StubKafkaFactory();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("kafkaListenerContainerFactory", kafkaFactory);
            context.register(KafkaTestConfig.class, KafkaBeanA.class, KafkaBeanB.class, PlainBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
            StubKafkaContainer oldA = (StubKafkaContainer) registry.getListenerContainer("kafka-a");
            StubKafkaContainer oldB = (StubKafkaContainer) registry.getListenerContainer("kafka-b");
            assertNotNull(oldA);
            assertNotNull(oldB);
            int createdBefore = kafkaFactory.created.size();

            // 刷新非监听器 Bean：JMS 处理器类不存在时应静默跳过，Kafka 容器不受影响
            SpringMessagingRefresher.refreshForClasses(List.of(PlainBean.class));

            assertSame(oldA, registry.getListenerContainer("kafka-a"));
            assertSame(oldB, registry.getListenerContainer("kafka-b"));
            assertEquals(0, oldA.stopCount);
            assertEquals(0, oldB.stopCount);
            assertEquals(createdBefore, kafkaFactory.created.size());

            // 刷新上下文中不存在的类也不抛异常
            SpringMessagingRefresher.refreshForClasses(List.of(String.class));
            assertSame(oldA, registry.getListenerContainer("kafka-a"));
            assertSame(oldB, registry.getListenerContainer("kafka-b"));
            assertEquals(createdBefore, kafkaFactory.created.size());
        }
    }

    @Test
    void refreshHandlesEmptyAndNullInputs() {
        SpringMessagingRefresher.refreshForClasses(Collections.emptyList());
        SpringMessagingRefresher.refreshForClasses(null);
        SpringMessagingRefresher.refreshForClasses(Collections.singletonList(null));
    }

    // ------------------------------------------------------------------
    // 桩容器 / 工厂
    // ------------------------------------------------------------------

    static final class StubKafkaListenerAdapter {
        @SuppressWarnings("unused")
        private final Object bean;

        StubKafkaListenerAdapter(Object bean) {
            this.bean = bean;
        }
    }

    static final class StubKafkaContainer implements org.springframework.kafka.listener.MessageListenerContainer {

        final String id;
        final List<String> topics;
        final Object ownerBean;
        final ContainerProperties containerProperties;
        volatile int stopCount;
        private volatile boolean running;

        StubKafkaContainer(String id, Collection<String> topics, Object ownerBean) {
            this.id = id;
            this.topics = new ArrayList<>(topics == null ? List.of() : topics);
            this.ownerBean = ownerBean;
            String[] topicArray = this.topics.isEmpty() ? new String[]{"unused"} : this.topics.toArray(new String[0]);
            this.containerProperties = new ContainerProperties(topicArray);
            this.containerProperties.setMessageListener(new StubKafkaListenerAdapter(ownerBean));
        }

        @Override
        public void setupMessageListener(Object messageListener) {
            this.containerProperties.setMessageListener(messageListener);
        }

        @Override
        public Map<String, Map<MetricName, ? extends Metric>> metrics() {
            return Collections.emptyMap();
        }

        @Override
        public ContainerProperties getContainerProperties() {
            return this.containerProperties;
        }

        @Override
        public void start() {
            this.running = true;
        }

        @Override
        public void stop() {
            this.stopCount++;
            this.running = false;
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            callback.run();
        }

        @Override
        public boolean isRunning() {
            return this.running;
        }

        @Override
        public boolean isAutoStartup() {
            return false;
        }

        @Override
        public int getPhase() {
            return SmartLifecycle.DEFAULT_PHASE;
        }

        @Override
        public void destroy() {
            stop();
        }
    }

    static final class StubKafkaFactory implements KafkaListenerContainerFactory<StubKafkaContainer> {

        final List<StubKafkaContainer> created = new CopyOnWriteArrayList<>();

        @Override
        public StubKafkaContainer createListenerContainer(KafkaListenerEndpoint endpoint) {
            Object bean = null;
            if (endpoint instanceof MethodKafkaListenerEndpoint<?, ?> methodEndpoint) {
                bean = methodEndpoint.getBean();
            }
            StubKafkaContainer container = new StubKafkaContainer(endpoint.getId(),
                    endpoint.getTopics() == null ? List.of() : endpoint.getTopics(), bean);
            this.created.add(container);
            return container;
        }

        @Override
        public StubKafkaContainer createContainer(TopicPartitionOffset... topicsAndPartitions) {
            throw new UnsupportedOperationException("not used in test");
        }

        @Override
        public StubKafkaContainer createContainer(String... topics) {
            throw new UnsupportedOperationException("not used in test");
        }

        @Override
        public StubKafkaContainer createContainer(Pattern topicPattern) {
            throw new UnsupportedOperationException("not used in test");
        }
    }

    static final class StubRabbitContainer
            implements org.springframework.amqp.rabbit.listener.MessageListenerContainer {

        final String id;
        final Object ownerBean;
        final List<String> queues = new ArrayList<>();
        private volatile Object messageListener;
        private volatile boolean running;
        volatile int stopCount;

        StubRabbitContainer(String id, Object ownerBean) {
            this.id = id;
            this.ownerBean = ownerBean;
        }

        @Override
        public void setupMessageListener(MessageListener messageListener) {
            this.messageListener = messageListener;
        }

        @Override
        public void setQueueNames(String... queues) {
            this.queues.clear();
            if (queues != null) {
                Collections.addAll(this.queues, queues);
            }
        }

        @Override
        public void setAutoStartup(boolean autoStart) {
            // stub: never auto-start so tests are deterministic without broker
        }

        @Override
        public Object getMessageListener() {
            return this.messageListener;
        }

        @Override
        public void setListenerId(String listenerId) {
            // no-op
        }

        @Override
        public void start() {
            this.running = true;
        }

        @Override
        public void stop() {
            this.stopCount++;
            this.running = false;
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            callback.run();
        }

        @Override
        public boolean isRunning() {
            return this.running;
        }

        @Override
        public boolean isAutoStartup() {
            return false;
        }

        @Override
        public int getPhase() {
            return SmartLifecycle.DEFAULT_PHASE;
        }
    }

    static final class StubRabbitFactory
            implements RabbitListenerContainerFactory<StubRabbitContainer> {

        final List<StubRabbitContainer> created = new CopyOnWriteArrayList<>();

        @Override
        public StubRabbitContainer createListenerContainer(RabbitListenerEndpoint endpoint) {
            Object bean = null;
            if (endpoint instanceof MethodRabbitListenerEndpoint methodEndpoint) {
                bean = methodEndpoint.getBean();
            }
            StubRabbitContainer container = new StubRabbitContainer(endpoint.getId(), bean);
            container.setListenerId(endpoint.getId());
            // 与 BaseRabbitListenerContainerFactory 一致：让 endpoint 设置队列并挂载真实
            // MessagingMessageListenerAdapter（其中保存目标 Bean 引用，供归属判定使用）
            endpoint.setupListenerContainer(container);
            this.created.add(container);
            return container;
        }
    }
}
