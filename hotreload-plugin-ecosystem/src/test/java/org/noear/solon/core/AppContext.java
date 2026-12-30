package org.noear.solon.core;

import java.util.HashMap;
import java.util.Map;

/**
 * 测试用 Solon AppContext stub：包含 methodCache / beanCache / beanContainer 等缓存结构。
 */
public class AppContext {

    private final Map<Class<?>, Object> methodCache = new HashMap<>();
    private final Map<String, Object> beanCache = new HashMap<>();
    private final BeanContainer beanContainer = new BeanContainer();

    public Map<Class<?>, Object> methodCache() {
        return methodCache;
    }

    public Map<String, Object> beanCache() {
        return beanCache;
    }

    public BeanContainer beanContainer() {
        return beanContainer;
    }

    public BeanContainer getBeanContainer() {
        return beanContainer;
    }
}
