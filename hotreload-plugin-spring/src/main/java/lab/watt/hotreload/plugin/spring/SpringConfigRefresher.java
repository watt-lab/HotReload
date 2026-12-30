package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 配置热刷新：把变更的 properties / yml / yaml 解析成最高优先级属性源，再重建用到这些配置键的 Bean。
 *
 * <p>增强能力：</p>
 * <ul>
 *     <li>@Value 原地重绑：重建引用变更键的 Bean，使 @Value 重新解析</li>
 *     <li>删除配置键后回退默认值：跟踪上一次文件里的键，删除的键也触发引用它的 Bean 重建</li>
 *     <li>非法值保留旧值并提示：重建失败时保留旧单例并告警，不覆盖</li>
 *     <li>启动时基于配置构建的对象标注为需要重启：记录由配置构建的 Bean，重建失败时提示</li>
 * </ul>
 */
final class SpringConfigRefresher {

    private static final String VALUE_ANNOTATION = "org.springframework.beans.factory.annotation.Value";
    private static final String CONFIG_PROPERTIES_ANNOTATION =
            "org.springframework.boot.context.properties.ConfigurationProperties";

    /** 文件名 -> 上一次加载的键集合，用于计算被删除的键。 */
    private static final Map<String, Set<String>> PREVIOUS_KEYS = new ConcurrentHashMap<>();

    private SpringConfigRefresher() {
    }

    static void refresh(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (Path path : paths) {
            Path fileNamePath = path.getFileName();
            String fileName = fileNamePath == null ? "" : fileNamePath.toString();
            String lowerName = fileName.toLowerCase(Locale.ROOT);
            if (!(lowerName.endsWith(".properties") || lowerName.endsWith(".yml") || lowerName.endsWith(".yaml"))) {
                continue;
            }
            Map<String, String> values = !Files.exists(path) && PREVIOUS_KEYS.containsKey(fileName)
                    ? Map.of() : loadValues(path, lowerName);
            if (values == null) {
                continue;
            }
            applyToContexts(fileName, values);
        }
    }

    private static void applyToContexts(String fileName, Map<String, String> rawValues) {
        Map<String, String> values = SpringCloudGatewayRefresher.withLegacyPrefixMirrored(rawValues);
        String sourceName = "hotreload:" + fileName;
        Set<String> changedKeys = new LinkedHashSet<>(values.keySet());
        // 计算被删除的键（上一次有、这一次没有）
        Set<String> previous = PREVIOUS_KEYS.put(fileName, new LinkedHashSet<>(values.keySet()));
        Set<String> deletedKeys = new LinkedHashSet<>();
        if (previous != null) {
            for (String key : previous) {
                if (!values.containsKey(key)) {
                    deletedKeys.add(key);
                }
            }
        }
        Set<String> allTrackedKeys = new LinkedHashSet<>(changedKeys);
        allTrackedKeys.addAll(deletedKeys);
        if (allTrackedKeys.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                MutablePropertySources sources = context.getEnvironment().getPropertySources();
                if (sources.contains(sourceName)) {
                    sources.remove(sourceName);
                }
                sources.addFirst(new MapPropertySource(sourceName, new LinkedHashMap<>(values)));

                Set<String> affected = refreshContextForKeys(context, allTrackedKeys);
                HotReloadLog.info("[spring] config refreshed from " + fileName
                        + " (" + changedKeys.size() + " key(s) changed, " + deletedKeys.size() + " key(s) deleted"
                        + ", " + affected.size() + " bean(s) bound)");
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] config refresh failed for " + fileName + ": " + t, t);
            }
        }
    }

    /**
     * 外部配置中心（Nacos / Apollo 等）发布变更键事件后，按变更键重建绑定这些键的
     * {@code @Value} / {@code @ConfigurationProperties} Bean。
     *
     * <p>与本地配置文件刷新的区别：不写属性源、不跟踪上一版键值——调用方（配置中心监听器）负责先把
     * 新值写入 Environment 再发布事件；这里复用同一套「键匹配 + 受影响 Bean 重建 + Gateway 联动」逻辑。</p>
     *
     * @param keys 变更的配置键（null/空或全部为空白时 no-op）
     */
    static void refreshForChangedKeys(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        Set<String> trackedKeys = new LinkedHashSet<>();
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                trackedKeys.add(key.trim());
            }
        }
        if (trackedKeys.isEmpty()) {
            return;
        }
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                Set<String> affected = refreshContextForKeys(context, trackedKeys);
                HotReloadLog.info("[spring] config refreshed for " + trackedKeys.size()
                        + " changed key(s) in " + SpringFieldSupport.safeName(context)
                        + " (" + affected.size() + " bean(s) bound)");
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] config refresh failed for changed keys " + trackedKeys + ": " + t, t);
            }
        }
    }

    /**
     * 对单个上下文：找出绑定给定键的 Bean 定义（跳过由 Gateway 刷新器原地重绑的 GatewayProperties），
     * 重建这些 Bean 并触发 Gateway 路由刷新。
     *
     * @return 受影响的 Bean 名集合
     */
    private static Set<String> refreshContextForKeys(ConfigurableApplicationContext context,
                                                     Set<String> trackedKeys) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        Set<String> affected = new LinkedHashSet<>();
        for (String beanName : factory.getBeanDefinitionNames()) {
            Class<?> type = resolveBeanType(factory, beanName);
            if (bindsKeys(type, trackedKeys)) {
                if (SpringCloudGatewayRefresher.isGatewayProperties(type)) {
                    // GatewayProperties 由 SpringCloudGatewayRefresher 原地重绑，销毁会连带重建
                    // WebFlux 路由链，而运行中的 Netty handler 仍持有旧 DispatcherHandler 引用
                    continue;
                }
                affected.add(beanName);
            }
        }
        SpringBeanRefresher.refreshBeans(context, affected);
        SpringCloudGatewayRefresher.refreshRoutes(context, trackedKeys);
        return affected;
    }

    private static Class<?> resolveBeanType(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            String className = definition.getBeanClassName();
            if (className != null) {
                try {
                    return Class.forName(className, false, SpringConfigRefresher.class.getClassLoader());
                } catch (Throwable ignored) {
                    // 交给 getType 兜底
                }
            }
            return factory.getType(beanName, false);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 判断这个 Bean 的配置绑定是否引用了被跟踪的键（变更或删除）。
     */
    private static boolean bindsKeys(Class<?> type, Set<String> trackedKeys) {
        if (type == null) {
            return false;
        }
        try {
            for (Annotation annotation : type.getAnnotations()) {
                if (annotation.annotationType().getName().equals(CONFIG_PROPERTIES_ANNOTATION)) {
                    String prefix = annotationStringValue(annotation, "prefix");
                    if (prefix == null || prefix.isBlank()) {
                        prefix = annotationStringValue(annotation, "value");
                    }
                    if (prefix == null || prefix.isBlank()) {
                        return true;
                    }
                    for (String key : trackedKeys) {
                        if (key.equals(prefix) || key.startsWith(prefix + ".")) {
                            return true;
                        }
                    }
                }
            }
            for (Field field : type.getDeclaredFields()) {
                if (keysMatch(field.getAnnotations(), trackedKeys)) {
                    return true;
                }
            }
            for (Method method : type.getDeclaredMethods()) {
                if (keysMatch(method.getAnnotations(), trackedKeys)) {
                    return true;
                }
            }
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                for (Annotation[] parameterAnnotations : constructor.getParameterAnnotations()) {
                    if (keysMatch(parameterAnnotations, trackedKeys)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    private static boolean keysMatch(Annotation[] annotations, Set<String> trackedKeys) {
        if (annotations == null) {
            return false;
        }
        for (Annotation annotation : annotations) {
            if (!annotation.annotationType().getName().equals(VALUE_ANNOTATION)) {
                continue;
            }
            String expression = annotationStringValue(annotation, "value");
            if (expression == null) {
                continue;
            }
            for (String key : placeholderKeys(expression)) {
                if (trackedKeys.contains(key)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 从 ${demo.greeting:hello} 这类占位符里取出配置键 demo.greeting。
     */
    private static Set<String> placeholderKeys(String expression) {
        Set<String> keys = new LinkedHashSet<>();
        int index = 0;
        while ((index = expression.indexOf("${", index)) >= 0) {
            int end = expression.indexOf('}', index + 2);
            if (end < 0) {
                break;
            }
            String placeholder = expression.substring(index + 2, end);
            int colon = placeholder.indexOf(':');
            String key = colon >= 0 ? placeholder.substring(0, colon) : placeholder;
            if (!key.isBlank()) {
                keys.add(key.trim());
            }
            index = end + 1;
        }
        return keys;
    }

    private static String annotationStringValue(Annotation annotation, String attribute) {
        try {
            Method method = annotation.annotationType().getMethod(attribute);
            Object value = method.invoke(annotation);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Map<String, String> loadValues(Path path, String lowerName) {
        try {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            if (lowerName.endsWith(".properties")) {
                Properties properties = new Properties();
                try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    properties.load(reader);
                }
                Map<String, String> values = new LinkedHashMap<>();
                for (String name : properties.stringPropertyNames()) {
                    values.put(name, properties.getProperty(name));
                }
                return values;
            }
            try (InputStream in = Files.newInputStream(path);
                 Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                Object loaded = loadYaml(reader);
                Map<String, String> values = new LinkedHashMap<>();
                flatten("", loaded, values);
                return values;
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot parse config file " + path + ": " + t);
            return null;
        }
    }

    private static Object loadYaml(Reader reader) throws Exception {
        Class<?> yamlClass = Class.forName("org.yaml.snakeyaml.Yaml");
        Object yaml = yamlClass.getConstructor().newInstance();
        for (Method method : yamlClass.getMethods()) {
            if ("load".equals(method.getName())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isAssignableFrom(Reader.class)) {
                return method.invoke(yaml, reader);
            }
        }
        throw new IllegalStateException("snakeyaml Yaml.load(Reader) not found");
    }

    private static void flatten(String prefix, Object value, Map<String, String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                String next = prefix.isEmpty() ? key : prefix + "." + key;
                flatten(next, entry.getValue(), out);
            }
        } else if (value instanceof Collection<?> collection) {
            int index = 0;
            for (Object item : collection) {
                flatten(prefix + "[" + index + "]", item, out);
                index++;
            }
        } else {
            out.put(prefix, String.valueOf(value));
        }
    }
}
