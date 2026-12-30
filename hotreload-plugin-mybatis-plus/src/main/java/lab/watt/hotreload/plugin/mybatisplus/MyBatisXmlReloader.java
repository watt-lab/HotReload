package lab.watt.hotreload.plugin.mybatisplus;

import lab.watt.hotreload.core.HotReloadLog;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mapper XML 热重载：在原 Configuration 上移除旧映射后重解析新 XML，解析失败则恢复旧映射。
 *
 * <p>只移除归属于该 XML 文件的语句（按 MappedStatement.resource 匹配），
 * MyBatis-Plus 注入的 BaseMapper CRUD 语句（resource 为 Mapper 接口名）不受影响。</p>
 */
final class MyBatisXmlReloader {

    private static final Pattern NAMESPACE_DOUBLE = Pattern.compile("namespace\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern NAMESPACE_SINGLE = Pattern.compile("namespace\\s*=\\s*'([^']+)'");
    private static final Pattern XML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);

    private static final Map<String, String> FILE_NAMESPACES = new ConcurrentHashMap<>();
    private static volatile List<Path> watchRoots = List.of();

    private MyBatisXmlReloader() {
    }

    static void setWatchRoots(List<Path> roots) {
        watchRoots = List.copyOf(roots);
    }

    static void handle(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (Path path : paths) {
            Path fileNamePath = path.getFileName();
            String fileName = fileNamePath == null ? "" : fileNamePath.toString();
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(".xml")) {
                continue;
            }
            String relativePath = relativePath(path);
            if (!Files.isRegularFile(path)) {
                handleDeleted(relativePath);
                continue;
            }
            String xml;
            try {
                xml = Files.readString(path, StandardCharsets.UTF_8);
            } catch (Throwable t) {
                HotReloadLog.warn("[mybatis] cannot read " + path + ": " + t);
                continue;
            }
            String namespace = extractNamespace(xml);
            if (namespace == null) {
                // 不是 mapper XML（例如 Spring bean XML / logback.xml），交给其它插件
                continue;
            }
            FILE_NAMESPACES.put(relativePath, namespace);
            boolean applied = false;
            for (Configuration configuration : MyBatisConfigurations.all()) {
                if (applyReload(configuration, path, relativePath, namespace)) {
                    applied = true;
                }
            }
            if (!applied) {
                HotReloadLog.debug("[mybatis] no configuration matched mapper xml " + relativePath
                        + " (namespace " + namespace + ")");
            }
        }
    }

    private static boolean applyReload(Configuration configuration, Path path, String relativePath, String namespace) {
        try {
            String oldResource = findLoadedResource(configuration, relativePath);
            if (oldResource == null && !hasStatementsForNamespace(configuration, namespace)) {
                // 全新 XML：仅一个 Configuration 时直接归属；多数据源时交给命名空间路由，避免误挂
                if (MyBatisConfigurations.all().size() != 1) {
                    return false;
                }
            }
            String resource = oldResource != null ? oldResource : "file [" + path.toAbsolutePath() + "]";
            RemovedEntries removed = removeOldEntries(configuration, namespace, relativePath);
            try (InputStream in = Files.newInputStream(path)) {
                new XMLMapperBuilder(in, configuration, resource, configuration.getSqlFragments()).parse();
            } catch (Throwable parseError) {
                removed.restore();
                HotReloadLog.warn("[mybatis] reload failed for " + relativePath
                        + ", old mappings restored: " + parseError, parseError);
                return false;
            }
            HotReloadLog.info("[mybatis] mapper xml reloaded: " + relativePath + " (namespace " + namespace
                    + ", " + countStatements(configuration, namespace) + " statement(s))");
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[mybatis] reload error for " + relativePath + ": " + t, t);
            return false;
        }
    }

    private static void handleDeleted(String relativePath) {
        String storedNamespace = FILE_NAMESPACES.remove(relativePath);
        boolean handled = false;
        for (Configuration configuration : MyBatisConfigurations.all()) {
            try {
                String namespace = storedNamespace != null
                        ? storedNamespace : namespaceFromResource(configuration, relativePath);
                if (namespace == null) {
                    continue;
                }
                removeOldEntries(configuration, namespace, relativePath);
                handled = true;
                HotReloadLog.info("[mybatis] mapper xml removed: " + relativePath + " (namespace " + namespace + ")");
            } catch (Throwable t) {
                HotReloadLog.warn("[mybatis] delete handling error for " + relativePath + ": " + t, t);
            }
        }
        if (!handled) {
            HotReloadLog.debug("[mybatis] no mapping found to remove for deleted " + relativePath);
        }
    }

    private static String namespaceFromResource(Configuration configuration, String relativePath) throws Exception {
        Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
        if (mappedStatements == null) {
            return null;
        }
        for (Object value : mappedStatements.values()) {
            if (value instanceof MappedStatement statement && resourceMatches(statement.getResource(), relativePath)) {
                String id = statement.getId();
                int index = id.lastIndexOf('.');
                return index > 0 ? id.substring(0, index) : null;
            }
        }
        return null;
    }

    private static boolean hasStatementsForNamespace(Configuration configuration, String namespace) throws Exception {
        Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
        if (mappedStatements == null) {
            return false;
        }
        String prefix = namespace + ".";
        for (String key : mappedStatements.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static int countStatements(Configuration configuration, String namespace) {
        try {
            Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
            if (mappedStatements == null) {
                return 0;
            }
            String prefix = namespace + ".";
            int count = 0;
            for (String key : mappedStatements.keySet()) {
                if (key.startsWith(prefix)) {
                    count++;
                }
            }
            return count;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String findLoadedResource(Configuration configuration, String relativePath) throws Exception {
        Set<String> loadedResources = setField(configuration, "loadedResources");
        if (loadedResources == null) {
            return null;
        }
        for (String resource : loadedResources) {
            if (resourceMatches(resource, relativePath)) {
                return resource;
            }
        }
        return null;
    }

    /**
     * 移除该 XML 对应的旧映射及 namespace 级别缓存，并返回可回滚的备份。
     */
    private static RemovedEntries removeOldEntries(Configuration configuration, String namespace,
                                                   String relativePath) throws Exception {
        RemovedEntries record = new RemovedEntries();

        Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
        if (mappedStatements != null) {
            Set<Object> removedValues = Collections.newSetFromMap(new IdentityHashMap<>());
            for (String key : new ArrayList<>(mappedStatements.keySet())) {
                Object value = mappedStatements.get(key);
                if (!(value instanceof MappedStatement statement)) {
                    continue;
                }
                if (resourceMatches(statement.getResource(), relativePath)) {
                    if (mappedStatements.remove(key) != null) {
                        record.record(mappedStatements, key, value);
                        removedValues.add(value);
                    }
                }
            }
            for (String key : new ArrayList<>(mappedStatements.keySet())) {
                if (!key.contains(".")) {
                    Object value = mappedStatements.get(key);
                    if (value != null && removedValues.contains(value) && mappedStatements.remove(key) != null) {
                        record.record(mappedStatements, key, value);
                    }
                }
            }
        }
        for (String fieldName : new String[]{"resultMaps", "parameterMaps", "keyGenerators", "sqlFragments"}) {
            removeByNamespacePrefix(configuration, fieldName, namespace, record);
        }
        for (String fieldName : new String[]{"caches", "cacheRefMap"}) {
            Map<String, Object> map = mapField(configuration, fieldName);
            if (map != null && map.containsKey(namespace)) {
                Object value = map.remove(namespace);
                if (value != null) {
                    record.record(map, namespace, value);
                }
            }
        }
        Set<String> loadedResources = setField(configuration, "loadedResources");
        if (loadedResources != null) {
            for (String resource : new ArrayList<>(loadedResources)) {
                if (resourceMatches(resource, relativePath)) {
                    loadedResources.remove(resource);
                }
            }
        }
        return record;
    }

    private static void removeByNamespacePrefix(Configuration configuration, String fieldName, String namespace,
                                               RemovedEntries record) throws Exception {
        Map<String, Object> map = mapField(configuration, fieldName);
        if (map == null) {
            return;
        }
        Set<Object> removedValues = Collections.newSetFromMap(new IdentityHashMap<>());
        String prefix = namespace + ".";
        for (String key : new ArrayList<>(map.keySet())) {
            if (key.startsWith(prefix)) {
                Object value = map.remove(key);
                if (value != null) {
                    record.record(map, key, value);
                    removedValues.add(value);
                }
            }
        }
        for (String key : new ArrayList<>(map.keySet())) {
            if (!key.contains(".")) {
                Object value = map.get(key);
                if (value != null && removedValues.contains(value) && map.remove(key) != null) {
                    record.record(map, key, value);
                }
            }
        }
    }

    private static boolean resourceMatches(String resource, String relativePath) {
        if (resource == null || relativePath == null || relativePath.isEmpty()) {
            return false;
        }
        return resource.replace('\\', '/').contains(relativePath);
    }

    static String extractNamespace(String xml) {
        String cleaned = XML_COMMENT.matcher(xml).replaceAll("");
        int start = cleaned.indexOf("<mapper");
        if (start < 0) {
            return null;
        }
        int end = cleaned.indexOf('>', start);
        if (end < 0) {
            return null;
        }
        String header = cleaned.substring(start, end);
        Matcher doubleQuote = NAMESPACE_DOUBLE.matcher(header);
        if (doubleQuote.find()) {
            return doubleQuote.group(1).trim();
        }
        Matcher singleQuote = NAMESPACE_SINGLE.matcher(header);
        return singleQuote.find() ? singleQuote.group(1).trim() : null;
    }

    private static String relativePath(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        for (Path root : watchRoots) {
            try {
                Path normalizedRoot = root.toAbsolutePath().normalize();
                if (absolute.startsWith(normalizedRoot)) {
                    return normalizedRoot.relativize(absolute).toString().replace('\\', '/');
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        Path fileName = absolute.getFileName();
        return fileName == null ? absolute.toString().replace('\\', '/') : fileName.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapField(Object target, String fieldName) throws Exception {
        Object value = field(target, fieldName);
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> setField(Object target, String fieldName) throws Exception {
        Object value = field(target, fieldName);
        return value instanceof Set<?> set ? (Set<String>) set : null;
    }

    private static Object field(Object target, String fieldName) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        return null;
    }

    /**
     * 被移除映射的备份，解析失败时用于恢复。
     */
    private static final class RemovedEntries {

        private final Map<Map<String, Object>, List<Map.Entry<String, Object>>> entries = new LinkedHashMap<>();

        void record(Map<String, Object> map, String key, Object value) {
            entries.computeIfAbsent(map, k -> new ArrayList<>())
                    .add(new AbstractMap.SimpleImmutableEntry<>(key, value));
        }

        void restore() {
            entries.forEach((map, list) -> {
                for (Map.Entry<String, Object> entry : list) {
                    try {
                        map.putIfAbsent(entry.getKey(), entry.getValue());
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            });
        }
    }
}