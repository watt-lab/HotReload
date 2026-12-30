package org.springframework.cloud.context.environment;

import org.springframework.context.ApplicationEvent;

import java.util.Set;

/**
 * 测试桩：对应 spring-cloud-context 的
 * {@code org.springframework.cloud.context.environment.EnvironmentChangeEvent}
 * （构造函数与 {@code getKeys()} 签名与真实类一致）。
 */
public class EnvironmentChangeEvent extends ApplicationEvent {

    private final Set<String> keys;

    public EnvironmentChangeEvent(Set<String> keys) {
        super(keys);
        this.keys = keys;
    }

    public EnvironmentChangeEvent(Object context, Set<String> keys) {
        super(context);
        this.keys = keys;
    }

    public Set<String> getKeys() {
        return keys;
    }
}
