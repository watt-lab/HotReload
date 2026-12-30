package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 Instrumentation.redefineClasses 的类重定义引擎。
 *
 * <p>策略：先整批重定义，整批失败后降级为逐个重定义以隔离坏类；失败的类保留旧字节码并输出告警，
 * 不影响同一批里其它类的更新。</p>
 */
public final class ClassRedefinitionEngine {

    private static final String STANDARD_JDK_HINT =
            "hint: the standard JDK can only change method bodies; to add/remove methods or fields, "
                    + "run on JetBrains Runtime with -XX:+AllowEnhancedClassRedefinition";

    private final Instrumentation instrumentation;
    private final List<Path> watchRoots;
    private final Map<String, byte[]> lastLoadedBytes = new ConcurrentHashMap<>();

    public ClassRedefinitionEngine(Instrumentation instrumentation, List<Path> watchRoots) {
        this.instrumentation = instrumentation;
        this.watchRoots = List.copyOf(watchRoots);
    }

    public RedefinitionResult redefine(Collection<String> classNames) {
        List<Class<?>> redefined = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        if (classNames.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed);
        }

        Map<String, List<Class<?>>> loadedByName = new HashMap<>();
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            loadedByName.computeIfAbsent(loaded.getName(), k -> new ArrayList<>()).add(loaded);
        }

        Map<String, byte[]> pendingBytes = new LinkedHashMap<>();
        List<ClassDefinition> definitions = new ArrayList<>();
        List<Class<?>> pendingClasses = new ArrayList<>();
        Map<Class<?>, String> classToName = new HashMap<>();

        for (String className : classNames) {
            List<Class<?>> classes = loadedByName.get(className);
            if (classes == null || classes.isEmpty()) {
                skipped.add(className);
                HotReloadLog.debug("class not loaded, skipped: " + className);
                continue;
            }
            byte[] bytes = readClassBytes(className);
            if (bytes == null) {
                skipped.add(className);
                HotReloadLog.debug("class file not found under watch roots, skipped: " + className);
                continue;
            }
            byte[] previous = lastLoadedBytes.get(className);
            if (previous != null && Arrays.equals(previous, bytes)) {
                HotReloadLog.debug("class bytes unchanged, skipped: " + className);
                continue;
            }
            for (Class<?> cls : classes) {
                if (!instrumentation.isModifiableClass(cls)) {
                    failed.add(className + " (not modifiable)");
                    continue;
                }
                definitions.add(new ClassDefinition(cls, bytes));
                pendingClasses.add(cls);
                classToName.put(cls, className);
            }
            pendingBytes.put(className, bytes);
        }

        if (definitions.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed);
        }

        try {
            instrumentation.redefineClasses(definitions.toArray(new ClassDefinition[0]));
            redefined.addAll(pendingClasses);
            lastLoadedBytes.putAll(pendingBytes);
        } catch (Throwable batchError) {
            HotReloadLog.debug("batch redefinition failed, retrying class by class: " + batchError);
            for (int i = 0; i < definitions.size(); i++) {
                ClassDefinition definition = definitions.get(i);
                Class<?> cls = pendingClasses.get(i);
                String name = classToName.get(cls);
                try {
                    instrumentation.redefineClasses(definition);
                    redefined.add(cls);
                    lastLoadedBytes.put(name, pendingBytes.get(name));
                } catch (Throwable e) {
                    failed.add(name);
                    HotReloadLog.warn("redefinition rejected for " + name + " (old class kept): " + e
                            + " | " + STANDARD_JDK_HINT);
                }
            }
        }
        return new RedefinitionResult(redefined, skipped, failed);
    }

    private byte[] readClassBytes(String className) {
        String relative = className.replace('.', '/') + ".class";
        for (Path root : watchRoots) {
            Path candidate = root.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readAllBytes(candidate);
                } catch (IOException e) {
                    HotReloadLog.warn("cannot read class file " + candidate + ": " + e);
                }
            }
        }
        return null;
    }
}
