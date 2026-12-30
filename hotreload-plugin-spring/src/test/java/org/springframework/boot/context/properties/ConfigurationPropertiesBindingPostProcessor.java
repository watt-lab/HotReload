package org.springframework.boot.context.properties;

/**
 * 测试桩：对应 Spring Boot 的配置属性绑定后处理器。测试中可继承并覆写
 * {@link #postProcessBeforeInitialization(Object, String)} 模拟真实绑定行为。
 */
public class ConfigurationPropertiesBindingPostProcessor {

    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        return bean;
    }
}
