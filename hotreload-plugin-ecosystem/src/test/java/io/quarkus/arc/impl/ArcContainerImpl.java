package io.quarkus.arc.impl;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 测试用 Quarkus ArcContainerImpl stub：包含 cache / resolverCache 缓存与核心 beanInstances 表。
 */
public class ArcContainerImpl {

    private final Map<Class<?>, Object> cache = new HashMap<>();
    private final Set<String> resolverCache = new HashSet<>();
    private final Map<String, Object> beanInstances = new HashMap<>();

    public Map<Class<?>, Object> cache() {
        return cache;
    }

    public Set<String> resolverCache() {
        return resolverCache;
    }

    public Map<String, Object> beanInstances() {
        return beanInstances;
    }
}
