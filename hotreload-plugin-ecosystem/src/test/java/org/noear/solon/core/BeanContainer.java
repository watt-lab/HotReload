package org.noear.solon.core;

import java.util.HashMap;
import java.util.Map;

/**
 * 测试用 Solon BeanContainer stub：包含 beanMap / typeCache 缓存。
 */
public class BeanContainer {

    private final Map<String, Object> beanMap = new HashMap<>();
    private final Map<Class<?>, Object> typeCache = new HashMap<>();

    public Map<String, Object> beanMap() {
        return beanMap;
    }

    public Map<Class<?>, Object> typeCache() {
        return typeCache;
    }
}
