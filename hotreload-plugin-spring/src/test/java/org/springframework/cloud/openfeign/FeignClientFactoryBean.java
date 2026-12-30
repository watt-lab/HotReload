package org.springframework.cloud.openfeign;

import org.springframework.beans.factory.FactoryBean;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试桩：对应 Spring Cloud OpenFeign 的 {@code FeignClientFactoryBean}。
 *
 * <p>保留真实类的关键字段名（{@code type} / {@code name} / {@code contextId} / {@code url} / {@code path}）
 * 与 {@link FactoryBean} 语义：{@code getObject()} 每次生成新的接口代理，代理返回值带全局递增序号便于断言
 * 「代理已重建」。额外提供测试钩子模拟单个客户端重建失败。</p>
 */
public class FeignClientFactoryBean implements FactoryBean<Object> {

    private static final AtomicInteger GLOBAL_SEQUENCE = new AtomicInteger();
    private static final ConcurrentMap<String, AtomicInteger> CREATE_COUNTS = new ConcurrentHashMap<>();
    private static final Set<String> FAIL_ON_REBUILD = ConcurrentHashMap.newKeySet();

    private Class<?> type;
    private String name;
    private String contextId;
    private String url;
    private String path;
    private volatile int generation;

    public FeignClientFactoryBean() {
    }

    public void setType(Class<?> type) {
        this.type = type;
    }

    public Class<?> getType() {
        return type;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getName() {
        return name;
    }

    public void setContextId(String contextId) {
        this.contextId = contextId;
    }

    public String getContextId() {
        return contextId;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUrl() {
        return url;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getPath() {
        return path;
    }

    public int getGeneration() {
        return generation;
    }

    @Override
    public Object getObject() throws Exception {
        if (type == null) {
            throw new IllegalStateException("FeignClientFactoryBean type is not set");
        }
        String key = cacheKey();
        int currentGeneration = CREATE_COUNTS
                .computeIfAbsent(key, ignored -> new AtomicInteger())
                .incrementAndGet();
        if (currentGeneration > 1 && FAIL_ON_REBUILD.contains(key)) {
            throw new IllegalStateException("simulated feign client rebuild failure for '" + key + "'");
        }
        this.generation = currentGeneration;
        final String content = "proxy@" + GLOBAL_SEQUENCE.incrementAndGet()
                + "#gen" + currentGeneration + ":" + key;
        final Class<?> clientType = type;
        return Proxy.newProxyInstance(clientType.getClassLoader(), new Class<?>[]{clientType},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        switch (method.getName()) {
                            case "toString":
                                return content;
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return method.invoke(this, args);
                        }
                    }
                    return content + ":" + method.getName();
                });
    }

    @Override
    public Class<?> getObjectType() {
        return type;
    }

    @Override
    public boolean isSingleton() {
        return true;
    }

    private String cacheKey() {
        if (name != null && !name.isBlank()) {
            return name;
        }
        if (type != null) {
            return type.getName();
        }
        return "?";
    }

    // ---- 测试辅助（真实库无此方法） ----

    public static void failOnRebuild(String key) {
        FAIL_ON_REBUILD.add(key);
    }

    public static void resetTestHooks() {
        CREATE_COUNTS.clear();
        FAIL_ON_REBUILD.clear();
    }

    public static Map<String, AtomicInteger> createCountsForTest() {
        return new ConcurrentHashMap<>(CREATE_COUNTS);
    }
}
