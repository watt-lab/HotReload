package de.hybris.platform.core;

import java.util.HashMap;
import java.util.Map;

/**
 * 测试用 SAP Commerce Registry stub：模拟静态缓存字段与
 * {@code getApplicationContext()}/{@code getCurrentTenant()} 入口。
 */
public final class Registry {

    public static final Map<String, Object> registryCache = new HashMap<>();

    private static Object applicationContext;
    private static Object currentTenant;
    private static boolean failOnApplicationContext;

    private Registry() {
    }

    public static Object getApplicationContext() {
        if (failOnApplicationContext) {
            throw new IllegalStateException("simulated Registry.getApplicationContext() failure");
        }
        return applicationContext;
    }

    public static Object getCurrentTenant() {
        return currentTenant;
    }

    public static void setApplicationContext(Object value) {
        applicationContext = value;
    }

    public static void setCurrentTenant(Object value) {
        currentTenant = value;
    }

    public static void setFailOnApplicationContext(boolean value) {
        failOnApplicationContext = value;
    }

    public static void reset() {
        registryCache.clear();
        applicationContext = null;
        currentTenant = null;
        failOnApplicationContext = false;
    }
}
