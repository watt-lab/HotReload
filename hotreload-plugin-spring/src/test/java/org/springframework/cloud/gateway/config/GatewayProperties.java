package org.springframework.cloud.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 测试桩：对应 Spring Cloud Gateway 4.x 的 {@code GatewayProperties}（类名与
 * {@code @ConfigurationProperties} 前缀与真实库一致）。
 */
@ConfigurationProperties("spring.cloud.gateway")
public class GatewayProperties {

    private String uri;

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }
}
