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

/**
 * 配置热刷新：把变更的 properties / yml / yaml 解析成最高优先级属性源，再重建用到这些配置键的 Bean。
 */
final class SpringConfigRefresher {

    private static final String VALUE_ANNOTATION = "org.springframework.beans.factory.annotation.Value";
    private static final String CONFIG_PROPERTIES_ANNOTATION =
            "org.springframework.boot.context.properties.ConfigurationProperties";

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
            Map<String, String> values = loadValues(path, lowerName);
            if (values == null) {
                continue;
            }
            applyToContexts(fileName, values);
        }
    }

    private static void applyToContexts(String fileName, Map<String, String> values) {
        String sourceName = "hotreload:" + fileName;
        Set<String> changedKeys = new LinkedHashSet<>(values.keySet());
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                MutablePropertySources sources = context.getEnvironment().getPropertySources();
                if (sources.contains(sourceName)) {
                    sources.remove(sourceName);
                }
                sources.addFirst(new MapPropertySource(sourceName, new LinkedHashMap<>(values)));

                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                Set<String> affected = new LinkedHashSet<>();
                for (String beanName : factory.getBeanDefinitionNames()) {
                    Class<?> type = resolveBeanType(factory, beanName);
                    if (bindsChangedKeys(type, changedKeys)) {
                        affected.add(beanName);
                    }
                }
                SpringBeanRefresher.refreshBeans(context, affected);
                HotReloadLog.info("[spring] config refreshed from " + fileName
                        + " (" + values.size() + " key(s), " + affected.size() + " bean(s) bound)");
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] config refresh failed for " + fileName + ": " + t, t);
            }
        }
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
     * 判断这个 Bean 的配置绑定是否引用了本次变更的键。
     */
    private static boolean bindsChangedKeys(Class<?> type, Set<String> changedKeys) {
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
                    for (String key : changedKeys) {
                        if (key.equals(prefix) || key.startsWith(prefix + ".")) {
                            return true;
                        }
                    }
                }
            }
            for (Field field : type.getDeclaredFields()) {
                if (valueKeysMatch(field.getAnnotations(), changedKeys)) {
                    return true;
                }
            }
            for (Method method : type.getDeclaredMethods()) {
                if (valueKeysMatch(method.getAnnotations(), changedKeys)) {
                    return true;
                }
            }
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                for (Annotation[] parameterAnnotations : constructor.getParameterAnnotations()) {
                    if (valueKeysMatch(parameterAnnotations, changedKeys)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    private static boolean valueKeysMatch(Annotation[] annotations, Set<String> changedKeys) {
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
                if (changedKeys.contains(key)) {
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