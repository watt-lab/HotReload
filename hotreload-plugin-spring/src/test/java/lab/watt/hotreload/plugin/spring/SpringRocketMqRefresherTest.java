package lab.watt.hotreload.plugin.spring;

import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.autoconfigure.RocketMQProperties;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.apache.rocketmq.spring.support.RocketMQMessageConverter;
import org.apache.rocketmq.spring.support.RocketMQMessageListenerContainerRegistrar;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.env.MapPropertySource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RocketMQ 监听器重注册回归测试。
 *
 * <p>使用本地离线仓库真实 {@code rocketmq-spring-boot 2.3.6} 类 + 真实 Spring 7 上下文，
 * 不启动 broker：直接调用真实注册入口 {@code RocketMQMessageListenerContainerRegistrar#registerContainer}
 * 建立初始容器，只验证容器的注册 / 停止 / 移除与注解占位符参数变化，不在测试中真正启动消费者。</p>
 */
class SpringRocketMqRefresherTest {

    // ------------------------------------------------------------------
    // 测试监听器 Bean
    // ------------------------------------------------------------------

    @RocketMQMessageListener(
            consumerGroup = "${test.rmq.a.group}",
            topic = "${test.rmq.a.topic}",
            selectorExpression = "${test.rmq.a.tag}")
    static class ListenerA implements RocketMQListener<String> {
        @Override
        public void onMessage(String message) {
            // no-op
        }
    }

    @RocketMQMessageListener(
            consumerGroup = "${test.rmq.b.group}",
            topic = "${test.rmq.b.topic}",
            selectorExpression = "${test.rmq.b.tag}")
    static class ListenerB implements RocketMQListener<String> {
        @Override
        public void onMessage(String message) {
            // no-op
        }
    }

    /** 带注解但不是 RocketMQListener：模拟单 Bean 重新注册失败（registrar 会抛 IllegalStateException）。 */
    @RocketMQMessageListener(consumerGroup = "bad-group", topic = "bad-topic")
    static class BadAnnotatedListener {
        public void onMessage(String message) {
            // no-op
        }
    }

    static class PlainBean {
        public void noop() {
            // no-op
        }
    }

    // ------------------------------------------------------------------
    // 测试
    // ------------------------------------------------------------------

    @Test
    void refreshStopsOnlyTargetBeanContainersAndReRegistersWithNewAnnotationValues() throws Exception {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("test.rmq.a.group", "group-a-old");
        properties.put("test.rmq.a.topic", "topic-a-old");
        properties.put("test.rmq.a.tag", "tag-a-old");
        properties.put("test.rmq.b.group", "group-b");
        properties.put("test.rmq.b.topic", "topic-b");
        properties.put("test.rmq.b.tag", "tag-b");
        Map<String, Class<?>> beans = new LinkedHashMap<>();
        beans.put("listenerA", ListenerA.class);
        beans.put("listenerB", ListenerB.class);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            RocketMQMessageListenerContainerRegistrar registrar = setup(context, properties, beans);
            Object beanA = context.getBean("listenerA");
            Object beanB = context.getBean("listenerB");
            DefaultRocketMQListenerContainer oldA = containerFor(registrar, beanA);
            DefaultRocketMQListenerContainer oldB = containerFor(registrar, beanB);
            assertNotNull(oldA, "ListenerA container should be registered");
            assertNotNull(oldB, "ListenerB container should be registered");
            assertEquals("group-a-old", oldA.getConsumerGroup());
            assertEquals("topic-a-old", oldA.getTopic());
            assertEquals("tag-a-old", oldA.getSelectorExpression());
            assertEquals("group-b", oldB.getConsumerGroup());
            assertEquals("topic-b", oldB.getTopic());
            assertEquals("tag-b", oldB.getSelectorExpression());
            String oldContainerBeanName = containerBeanName(oldA);
            String otherContainerBeanName = containerBeanName(oldB);
            assertTrue(context.containsBean(oldContainerBeanName));
            assertTrue(context.containsBean(otherContainerBeanName));
            // 模拟运行中状态：用于观察旧容器 stop()、且另一 Bean 容器不应被停止
            setRunning(oldA, true);
            setRunning(oldB, true);

            // 模拟类重定义后注解占位符解析到新参数
            properties.put("test.rmq.a.group", "group-a-new");
            properties.put("test.rmq.a.topic", "topic-a-new");
            properties.put("test.rmq.a.tag", "tag-a-new");
            SpringRocketMqRefresher.refreshForClasses(List.of(ListenerA.class));

            DefaultRocketMQListenerContainer newA = containerFor(registrar, beanA);
            assertNotNull(newA, "ListenerA should be re-registered");
            assertNotSame(oldA, newA, "old container must be replaced");
            assertEquals("group-a-new", newA.getConsumerGroup(), "new container must use the new consumerGroup");
            assertEquals("topic-a-new", newA.getTopic(), "new container must use the new topic");
            assertEquals("tag-a-new", newA.getSelectorExpression(), "new container must use the new selector");
            assertSame(beanA, readField(newA, "rocketMQListener"));

            // 旧容器被定向停止并从 registrar / 上下文移除
            assertFalse(oldA.isRunning(), "old container of refreshed bean must be stopped");
            List<Object> containers = containersOf(registrar);
            assertFalse(containsIdentity(containers, oldA), "old container must be removed from registrar");
            assertTrue(containsIdentity(containers, newA));
            assertFalse(context.containsBean(oldContainerBeanName),
                    "old container bean must be removed from context");
            String newContainerBeanName = containerBeanName(newA);
            assertNotNull(newContainerBeanName);
            assertFalse(oldContainerBeanName.equals(newContainerBeanName));
            assertTrue(context.containsBean(newContainerBeanName));

            // 另一 Bean 零误伤
            assertSame(oldB, containerFor(registrar, beanB),
                    "container of another bean must stay untouched");
            assertTrue(oldB.isRunning(), "container of another bean must not be stopped");
            assertEquals("group-b", oldB.getConsumerGroup());
            assertEquals("topic-b", oldB.getTopic());
            assertEquals("tag-b", oldB.getSelectorExpression());
            assertTrue(containsIdentity(containers, oldB));
            assertTrue(context.containsBean(otherContainerBeanName));
            assertEquals(2, containers.size());
        }
    }

    @Test
    void unannotatedOrUnrelatedClassIsNoOp() throws Exception {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("test.rmq.a.group", "group-a");
        properties.put("test.rmq.a.topic", "topic-a");
        properties.put("test.rmq.a.tag", "tag-a");
        Map<String, Class<?>> beans = new LinkedHashMap<>();
        beans.put("listenerA", ListenerA.class);
        beans.put("plainBean", PlainBean.class);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            RocketMQMessageListenerContainerRegistrar registrar = setup(context, properties, beans);
            Object beanA = context.getBean("listenerA");
            DefaultRocketMQListenerContainer oldA = containerFor(registrar, beanA);
            assertNotNull(oldA);
            setRunning(oldA, true);
            String oldName = containerBeanName(oldA);

            SpringRocketMqRefresher.refreshForClasses(List.of(PlainBean.class, String.class));

            assertSame(oldA, containerFor(registrar, beanA));
            assertTrue(oldA.isRunning());
            assertEquals("topic-a", oldA.getTopic());
            assertTrue(containsIdentity(containersOf(registrar), oldA));
            assertTrue(context.containsBean(oldName));
            assertEquals(1, containersOf(registrar).size());
        }
    }

    @Test
    void registrationFailureIsIsolatedToSingleBean() throws Exception {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("test.rmq.a.group", "group-a-old");
        properties.put("test.rmq.a.topic", "topic-a-old");
        properties.put("test.rmq.a.tag", "tag-a-old");
        Map<String, Class<?>> beans = new LinkedHashMap<>();
        beans.put("badListener", BadAnnotatedListener.class);
        beans.put("listenerA", ListenerA.class);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            RocketMQMessageListenerContainerRegistrar registrar = setup(context, properties, beans);
            Object beanA = context.getBean("listenerA");
            DefaultRocketMQListenerContainer oldA = containerFor(registrar, beanA);
            assertNotNull(oldA);

            properties.put("test.rmq.a.topic", "topic-a-new");
            // BadAnnotatedListener 重新注册会抛异常，不应阻断后续 ListenerA 的刷新
            SpringRocketMqRefresher.refreshForClasses(List.of(BadAnnotatedListener.class, ListenerA.class));

            DefaultRocketMQListenerContainer newA = containerFor(registrar, beanA);
            assertNotNull(newA);
            assertNotSame(oldA, newA, "healthy listener must still be re-registered");
            assertEquals("topic-a-new", newA.getTopic());
            assertFalse(containsIdentity(containersOf(registrar), oldA));
            // 失败 Bean 没有遗留容器
            assertEquals(1, containersOf(registrar).size());
            assertNotNull(context.getBean("badListener"));
        }
    }

    @Test
    void refreshIsSafeWithoutRegistrarOrRocketMqBeans() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("listenerA", ListenerA.class);
            context.registerBean("plainBean", PlainBean.class);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            SpringRocketMqRefresher.refreshForClasses(List.of(ListenerA.class, PlainBean.class, String.class));
            assertNotNull(context.getBean("listenerA"));
        }
    }

    @Test
    void refreshHandlesNullAndEmptyInputs() {
        SpringRocketMqRefresher.refreshForClasses(null);
        SpringRocketMqRefresher.refreshForClasses(Collections.emptyList());
        SpringRocketMqRefresher.refreshForClasses(Collections.singletonList(null));
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    /**
     * 组装真实 Spring 上下文 + 真实 registrar（不接 broker），并手工调用真实注册入口模拟启动期容器注册。
     */
    private static RocketMQMessageListenerContainerRegistrar setup(AnnotationConfigApplicationContext context,
                                                                   Map<String, Object> properties,
                                                                   Map<String, Class<?>> beans) {
        context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("rocketmq-test", properties));
        for (Map.Entry<String, Class<?>> entry : beans.entrySet()) {
            context.registerBean(entry.getKey(), entry.getValue());
        }
        RocketMQProperties rocketMQProperties = new RocketMQProperties();
        rocketMQProperties.setNameServer("127.0.0.1:9876");
        RocketMQMessageListenerContainerRegistrar registrar = new RocketMQMessageListenerContainerRegistrar(
                new RocketMQMessageConverter(), context.getEnvironment(), rocketMQProperties);
        registrar.setApplicationContext(context);
        context.registerBean("rocketMQMessageListenerContainerRegistrar",
                RocketMQMessageListenerContainerRegistrar.class, () -> registrar);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        for (String beanName : beans.keySet()) {
            Object bean = context.getBean(beanName);
            if (!(bean instanceof RocketMQListener)) {
                continue;
            }
            Class<?> targetClass = SpringFieldSupport.targetClass(bean);
            RocketMQMessageListener annotation = AnnotationUtils.findAnnotation(
                    targetClass == null ? bean.getClass() : targetClass, RocketMQMessageListener.class);
            if (annotation != null) {
                registrar.registerContainer(beanName, bean, annotation);
            }
        }
        return registrar;
    }

    private static List<Object> containersOf(RocketMQMessageListenerContainerRegistrar registrar) throws Exception {
        Field field = RocketMQMessageListenerContainerRegistrar.class.getDeclaredField("containers");
        field.setAccessible(true);
        Object value = field.get(registrar);
        assertTrue(value instanceof List<?>, "registrar.containers should be a List");
        List<Object> result = new ArrayList<>();
        for (Object item : (List<?>) value) {
            result.add(item);
        }
        return result;
    }

    private static DefaultRocketMQListenerContainer containerFor(RocketMQMessageListenerContainerRegistrar registrar,
                                                                 Object listenerBean) {
        try {
            for (Object container : containersOf(registrar)) {
                if (container instanceof DefaultRocketMQListenerContainer typed
                        && readField(typed, "rocketMQListener") == listenerBean) {
                    return typed;
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static String containerBeanName(DefaultRocketMQListenerContainer container) throws Exception {
        Object value = readField(container, "name");
        return value instanceof String name ? name : null;
    }

    private static Object readField(Object target, String fieldName) {
        try {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field field = c.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (NoSuchFieldException ignored) {
                    // continue up
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static void setRunning(DefaultRocketMQListenerContainer container, boolean running) throws Exception {
        Field field = DefaultRocketMQListenerContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(container, running);
    }

    private static boolean containsIdentity(List<Object> list, Object candidate) {
        for (Object item : list) {
            if (item == candidate) {
                return true;
            }
        }
        return false;
    }
}
