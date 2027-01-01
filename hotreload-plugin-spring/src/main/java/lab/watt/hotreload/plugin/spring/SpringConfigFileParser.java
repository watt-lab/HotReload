package lab.watt.hotreload.plugin.spring;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * 配置文件解析（properties / yml / yaml）：供配置热刷新与 Web 端口/压缩热应用共用。
 *
 * <p>YAML 使用 SnakeYAML 的 {@code loadAll(Reader)} 解析全部文档（支持 Spring Boot 的
 * {@code ---} 多文档与 {@code spring.config.activate.on-profile} 分档段），再按当前上下文
 * 激活的 profile 过滤合并；解析异常统一 unwrap {@link InvocationTargetException} 并输出根因与
 * 关键堆栈，避免只看到一行无信息量的 InvocationTargetException。</p>
 */
final class SpringConfigFileParser {

    private static final int MAX_STACK_FRAMES = 8;

    private SpringConfigFileParser() {
    }

    /**
     * 读取配置文件为按文档顺序排列的扁平键值 Map 列表。
     * 文件不存在/非普通文件返回 null；解析失败抛出原始业务异常（已 unwrap 反射包装）。
     */
    static List<Map<String, String>> loadDocuments(Path path, String lowerName) throws Exception {
        if (path == null || !Files.isRegularFile(path)) {
            return null;
        }
        if (lowerName.endsWith(".properties")) {
            return List.of(loadProperties(path));
        }
        try (InputStream in = Files.newInputStream(path);
             Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            return loadYamlDocuments(reader);
        }
    }

    private static Map<String, String> loadProperties(Path path) throws Exception {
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

    private static List<Map<String, String>> loadYamlDocuments(Reader reader) throws Exception {
        Class<?> yamlClass = Class.forName("org.yaml.snakeyaml.Yaml");
        Object yaml = yamlClass.getConstructor().newInstance();
        Method loadAll = findLoadMethod(yamlClass, "loadAll", reader);
        if (loadAll != null) {
            Object result = invokeUnwrapped(loadAll, yaml, reader);
            if (result instanceof Iterable<?> iterable) {
                List<Map<String, String>> documents = new ArrayList<>();
                for (Object document : iterable) {
                    Map<String, String> values = new LinkedHashMap<>();
                    flatten("", document, values);
                    if (!values.isEmpty()) {
                        documents.add(values);
                    }
                }
                return documents;
            }
        }
        Method load = findLoadMethod(yamlClass, "load", reader);
        if (load == null) {
            throw new IllegalStateException("snakeyaml Yaml.load(Reader)/loadAll(Reader) not found");
        }
        Object loaded = invokeUnwrapped(load, yaml, reader);
        Map<String, String> values = new LinkedHashMap<>();
        flatten("", loaded, values);
        return values.isEmpty() ? List.of() : List.of(values);
    }

    private static Method findLoadMethod(Class<?> yamlClass, String name, Reader reader) {
        for (Method method : yamlClass.getMethods()) {
            if (name.equals(method.getName())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isAssignableFrom(reader.getClass())) {
                return method;
            }
        }
        return null;
    }

    private static Object invokeUnwrapped(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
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

    /**
     * 按当前激活 profile 过滤多文档 YAML 并合并（后者覆盖前者）；无激活 profile 时使用默认 profile。
     * activeProfiles/defaultProfiles 为 null 时不做 profile 过滤（全部合并，用于解析 server.port 等）。
     */
    static Map<String, String> effectiveValues(List<Map<String, String>> documents,
                                               String[] activeProfiles, String[] defaultProfiles) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (documents == null || documents.isEmpty()) {
            return merged;
        }
        boolean filterProfiles = activeProfiles != null || defaultProfiles != null;
        Set<String> profiles = new LinkedHashSet<>();
        if (filterProfiles) {
            if (activeProfiles != null && activeProfiles.length > 0) {
                for (String profile : activeProfiles) {
                    if (profile != null && !profile.isBlank()) {
                        profiles.add(profile.trim());
                    }
                }
            } else if (defaultProfiles != null) {
                for (String profile : defaultProfiles) {
                    if (profile != null && !profile.isBlank()) {
                        profiles.add(profile.trim());
                    }
                }
            }
        }
        for (Map<String, String> document : documents) {
            if (document == null) {
                continue;
            }
            if (!filterProfiles || isDocumentActive(document, profiles)) {
                merged.putAll(document);
            }
        }
        return merged;
    }

    /** 判断单个文档的 {@code spring.config.activate.on-profile} / {@code spring.profiles} 条件是否命中。 */
    private static boolean isDocumentActive(Map<String, String> document, Set<String> activeProfiles) {
        String condition = document.get("spring.config.activate.on-profile");
        if (condition == null || condition.isBlank()) {
            condition = document.get("spring.profiles");
        }
        if (condition == null || condition.isBlank()) {
            return true;
        }
        for (String raw : condition.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            if (token.startsWith("!")) {
                if (!activeProfiles.contains(token.substring(1).trim())) {
                    return true;
                }
            } else if (activeProfiles.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /** 逐层展开 InvocationTargetException 等反射包装。 */
    static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * 生成带根因与关键堆栈的失败描述（含反射包装 unwrap），供 WARN 日志直接打印。
     */
    static String formatFailure(Throwable t) {
        Throwable root = unwrap(t);
        StringBuilder out = new StringBuilder(256);
        out.append(root.getClass().getName());
        if (root.getMessage() != null) {
            out.append(": ").append(root.getMessage());
        }
        StackTraceElement[] frames = root.getStackTrace();
        int limit = Math.min(MAX_STACK_FRAMES, frames.length);
        for (int i = 0; i < limit; i++) {
            out.append("\n    at ").append(frames[i]);
        }
        return out.toString();
    }

    /**
     * 解析 Spring Boot 数据大小（如 2KB、20MB、2048B、1024），返回字节数。
     */
    static long parseDataSizeBytes(String raw, long defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String text = raw.trim().toUpperCase(Locale.ROOT).replace("_", "");
        long multiplier = 1L;
        String number = text;
        if (text.endsWith("TB")) {
            multiplier = 1024L * 1024 * 1024 * 1024;
            number = text.substring(0, text.length() - 2);
        } else if (text.endsWith("GB")) {
            multiplier = 1024L * 1024 * 1024;
            number = text.substring(0, text.length() - 2);
        } else if (text.endsWith("MB")) {
            multiplier = 1024L * 1024;
            number = text.substring(0, text.length() - 2);
        } else if (text.endsWith("KB")) {
            multiplier = 1024L;
            number = text.substring(0, text.length() - 2);
        } else if (text.endsWith("B")) {
            number = text.substring(0, text.length() - 1);
        }
        try {
            return Math.round(Double.parseDouble(number.trim()) * multiplier);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
