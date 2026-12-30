package io.quarkus.runtime.configuration;

import java.util.HashMap;
import java.util.Map;

/**
 * 测试用 Quarkus ConfigUtils stub：包含静态 configCache 与非缓存 Map。
 */
public final class ConfigUtils {

    public static final Map<String, Object> configCache = new HashMap<>();
    public static final Map<String, Object> configValues = new HashMap<>();

    private ConfigUtils() {
    }
}
