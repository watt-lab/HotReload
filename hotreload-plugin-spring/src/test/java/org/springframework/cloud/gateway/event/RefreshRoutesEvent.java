package org.springframework.cloud.gateway.event;

import org.springframework.context.ApplicationEvent;

/**
 * 测试桩：对应 Spring Cloud Gateway 的 {@code RefreshRoutesEvent}（构造函数签名与真实库一致）。
 */
public class RefreshRoutesEvent extends ApplicationEvent {

    public RefreshRoutesEvent(Object source) {
        super(source);
    }
}
