package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 基于 Instrumentation.redefineClasses 的类重定义引擎。
 *
 * <p>策略：先整批重定义，整批失败后降级为逐个重定义以隔离坏类；失败的类保留旧字节码并输出告警，
 * 不影响同一批里其它类的更新。失败原因会被归类，供 IDEA 插件与状态文件展示。</p>
 *
 * <p>两项增强：</p>
 * <ul>
 *   <li>匿名内部类序号漂移：按宿主类分组对比旧类结构快照与新字节结构，计算 new→old 迁移映射；
 *       重定义旧匿名类时提交改名后的新字节，重定义宿主类时改写其对匿名类的引用；映射不唯一或
 *       无法迁移时跳过并给出重启 hint（详见 {@link AnonymousClassDriftResolver}）。</li>
 *   <li>JDK 动态代理重生成：接口成功重定义后，尝试重新生成受影响的代理类并原地替换，
 *       失败只告警不影响主流程（详见 {@link JdkProxyRegenerator}）。</li>
 * </ul>
 */
public final class ClassRedefinitionEngine {

    private static final String JBR_HINT =
            "增删方法/字段等结构改动需要 JetBrains Runtime 并开启 -XX:+AllowEnhancedClassRedefinition"
                    + "（IDEA 插件检测到 JBR 会自动加上）";
    private static final String RESTART_HINT =
            "修改父类/接口被 JVM 拒绝：JBR 增强模式支持接口增删与首次修改父类，再次修改父类或标准 JDK 下需要重启应用";
    private static final String NOT_MODIFIABLE_HINT = "该类不可重定义（可能是 JDK 内部类或已固定），无法热替换";

    private final Instrumentation instrumentation;
    private final List<Path> watchRoots;
    private final ClassDigestRegistry digests;

    public ClassRedefinitionEngine(Instrumentation instrumentation, List<Path> watchRoots) {
        this.instrumentation = instrumentation;
        this.watchRoots = List.copyOf(watchRoots);
        this.digests = new ClassDigestRegistry(this.watchRoots);
        try {
            // 记录类加载时 watch 根目录出处的字节码摘要，作为跳过未变类的基线
            instrumentation.addTransformer(digests, false);
        } catch (Throwable t) {
            HotReloadLog.debug("cannot register class digest transformer: " + t);
        }
        try {
            // 构造器跟踪插桩：必须注册在摘要 transformer 之后，保证摘要基线记录的是原始字节
            instrumentation.addTransformer(
                    InstanceFieldInitSupport.constructorHookTransformer(this.watchRoots), false);
        } catch (Throwable t) {
            HotReloadLog.debug("cannot register instance tracking transformer: " + t);
        }
    }

    public List<Path> watchRoots() {
        return watchRoots;
    }

    public RedefinitionResult redefine(Collection<String> classNames) {
        List<Class<?>> redefined = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> hints = new ArrayList<>();
        if (classNames.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed, hints);
        }

        Class<?>[] allLoaded = instrumentation.getAllLoadedClasses();
        Map<String, List<Class<?>>> loadedByName = new HashMap<>();
        for (Class<?> loaded : allLoaded) {
            loadedByName.computeIfAbsent(loaded.getName(), k -> new ArrayList<>()).add(loaded);
        }

        // 1) 匿名内部类序号漂移分析（按宿主类分组）
        Map<String, Set<String>> loadedAnonByHost = new HashMap<>();
        for (String name : loadedByName.keySet()) {
            if (!AnonymousClassDriftResolver.isAnonymousLike(name)) {
                continue;
            }
            String host = AnonymousClassDriftResolver.hostNameOf(name);
            if (host != null) {
                loadedAnonByHost.computeIfAbsent(host, k -> new LinkedHashSet<>()).add(name);
            }
        }
        Map<String, AnonymousClassDriftResolver.DriftPlan> plansByHost =
                computeDriftPlans(classNames, loadedByName, loadedAnonByHost);
        Map<String, String> anonymousHostByName = new HashMap<>();
        Set<String> hintKeys = new HashSet<>();
        Set<String> driftedHosts = new LinkedHashSet<>();
        for (Map.Entry<String, AnonymousClassDriftResolver.DriftPlan> entry : plansByHost.entrySet()) {
            String host = entry.getKey();
            AnonymousClassDriftResolver.DriftPlan plan = entry.getValue();
            for (String oldName : plan.oldToNew().keySet()) {
                anonymousHostByName.putIfAbsent(oldName, host);
            }
            for (String oldName : plan.unresolvedOldNames()) {
                anonymousHostByName.putIfAbsent(oldName, host);
            }
            if (plan.groupSkipped()) {
                for (String oldName : loadedAnonByHost.getOrDefault(host, Set.of())) {
                    anonymousHostByName.putIfAbsent(oldName, host);
                }
            }
            for (String hint : plan.hints()) {
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                    HotReloadLog.warn(hint);
                }
            }
            if (plan.hasDrift()) {
                driftedHosts.add(host);
                HotReloadLog.info("anonymous class drift detected for " + host + ": " + plan.oldToNew());
            }
        }

        // 2) 实际目标类 = 输入类 + 漂移时需一并重定义的旧匿名类与宿主类
        LinkedHashSet<String> targets = new LinkedHashSet<>(classNames);
        for (String host : driftedHosts) {
            AnonymousClassDriftResolver.DriftPlan plan = plansByHost.get(host);
            targets.add(host);
            targets.addAll(plan.driftedOldNames());
        }

        Map<String, byte[]> pendingBytes = new LinkedHashMap<>();
        Map<Class<?>, Set<String>> oldInstanceFieldsByTrackedClass = new HashMap<>();
        List<ClassDefinition> definitions = new ArrayList<>();
        List<Class<?>> pendingClasses = new ArrayList<>();
        Map<Class<?>, String> classToName = new HashMap<>();
        StructuralChangeSafetyGate safetyGate = new StructuralChangeSafetyGate(targets, allLoaded);

        for (String className : targets) {
            AnonymousClassDriftResolver.DriftPlan anonPlan =
                    anonPlanFor(className, anonymousHostByName, plansByHost);
            AnonymousClassDriftResolver.DriftPlan hostPlan = plansByHost.get(className);
            if ((anonPlan != null && anonPlan.groupSkipped()) || (hostPlan != null && hostPlan.groupSkipped())) {
                skipped.add(className);
                HotReloadLog.warn("anonymous class drift unresolved for " + className
                        + ", skipped redefinition (restart required)");
                continue;
            }
            List<Class<?>> classes = loadedByName.get(className);
            if (classes == null || classes.isEmpty()) {
                skipped.add(className);
                HotReloadLog.debug("class not loaded, skipped: " + className);
                continue;
            }
            if (anonPlan != null && anonPlan.isUnresolvedOld(className)) {
                skipped.add(className);
                HotReloadLog.warn("old anonymous class " + className
                        + " has no migratable new class, skipped redefinition");
                continue;
            }
            byte[] bytes;
            if (anonPlan != null && anonPlan.isDriftedOld(className)) {
                bytes = anonPlan.rewrittenBytesFor(className);
                if (bytes == null) {
                    skipped.add(className);
                    continue;
                }
            } else {
                bytes = readClassBytes(className);
            }
            if (bytes == null) {
                skipped.add(className);
                HotReloadLog.debug("class file not found under watch roots, skipped: " + className);
                continue;
            }
            if (hostPlan != null && !hostPlan.hostReferenceRemap().isEmpty()) {
                try {
                    bytes = BytecodeNameRemapper.remap(bytes, hostPlan.hostReferenceRemap());
                } catch (Throwable t) {
                    failed.add(className + ": 匿名内部类引用改写失败");
                    String hint = className + ": 匿名内部类序号漂移引用改写失败（" + shortMessage(t) + "），请重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    HotReloadLog.warn("cannot rewrite anonymous class references for " + className + ": " + t, t);
                    continue;
                }
            }
            if (isUnchanged(classes, bytes)) {
                HotReloadLog.debug("class bytes unchanged, skipped: " + className);
                continue;
            }
            // Lambda 槽位对齐：只处理普通/宿主类，匿名漂移类已由漂移流程处理
            if (shouldAlignLambda(className, classes)) {
                try {
                    AnonymousClassDriftResolver.ClassStructure oldSnapshot = snapshotConsistent(classes);
                    byte[] oldBytes = readOldClassBytes(className, classes, oldSnapshot);
                    LambdaSlotAligner.Outcome outcome =
                            LambdaSlotAligner.align(className, oldBytes, oldSnapshot, bytes);
                    if (outcome.skipped()) {
                        skipped.add(className);
                        String hint = outcome.hint();
                        if (hintKeys.add(hint)) {
                            hints.add(hint);
                        }
                        HotReloadLog.warn(hint);
                        continue;
                    }
                    byte[] aligned = outcome.bytes();
                    if (aligned != null && aligned != bytes) {
                        bytes = aligned;
                        if (isUnchanged(classes, bytes)) {
                            HotReloadLog.debug("aligned class bytes unchanged, skipped: " + className);
                            continue;
                        }
                    }
                } catch (Throwable t) {
                    skipped.add(className);
                    String hint = className + ": Lambda 槽位对齐失败（" + shortMessage(t) + "），已跳过重定义，请重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    HotReloadLog.warn("lambda slot alignment failed for " + className + ": " + t, t);
                    continue;
                }
            }
            // 危险结构变更安全门（保守 fail-closed）
            try {
                StructuralChangeSafetyGate.Decision decision = safetyGate.check(className, classes, bytes);
                if (!decision.allowed()) {
                    skipped.add(className);
                    String hint = decision.hint();
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    HotReloadLog.warn(hint);
                    continue;
                }
            } catch (Throwable t) {
                skipped.add(className);
                String hint = className + ": 结构变更安全门分析失败（" + shortMessage(t) + "），保守跳过重定义，请重启应用";
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                HotReloadLog.warn("structural safety gate failed for " + className + ": " + t, t);
                continue;
            }
            boolean modifiable = true;
            byte[] instrumentedBytes = null;
            boolean instrumentedComputed = false;
            for (Class<?> cls : classes) {
                if (!instrumentation.isModifiableClass(cls)) {
                    failed.add(className + " (不可重定义)");
                    hints.add(className + ": " + NOT_MODIFIABLE_HINT);
                    modifiable = false;
                    continue;
                }
                boolean tracked = TrackedInstances.hasTracked(cls);
                if (tracked) {
                    // 重定义前采集旧实例字段快照（反射 Field 在 redefine 之后可能已变化）
                    oldInstanceFieldsByTrackedClass.put(cls, InstanceFieldInitSupport.instanceFieldKeys(cls));
                    if (!instrumentedComputed) {
                        // 存在 tracked 实例时给提交字节补构造器钩子，重定义后新建实例仍可被跟踪
                        instrumentedBytes = InstanceFieldInitSupport.instrumentConstructors(bytes);
                        instrumentedComputed = true;
                    }
                }
                byte[] submitted = tracked && instrumentedBytes != null ? instrumentedBytes : bytes;
                definitions.add(new ClassDefinition(cls, submitted));
                pendingClasses.add(cls);
                classToName.put(cls, className);
            }
            if (modifiable) {
                // 摘要必须始终基于未插桩的原始字节记录与比较
                pendingBytes.put(className, bytes);
            }
        }

        if (definitions.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed, hints);
        }

        // 3) 重定义前采集 JDK 代理重生成所需快照（仅在有待重定义接口时采集）
        ProxySnapshot proxySnapshot = captureProxySnapshot(allLoaded, pendingClasses);

        // 重定义前先忘记摘要：失败后下次变更必须重新提交，成功后再记录新摘要
        for (Class<?> cls : pendingClasses) {
            digests.forget(cls);
        }
        boolean batchSucceeded = false;
        try {
            instrumentation.redefineClasses(definitions.toArray(new ClassDefinition[0]));
            redefined.addAll(pendingClasses);
            recordRedefined(pendingClasses, classToName, pendingBytes);
            batchSucceeded = true;
        } catch (Throwable batchError) {
            HotReloadLog.debug("batch redefinition failed, retrying class by class: " + batchError);
            for (int i = 0; i < definitions.size(); i++) {
                ClassDefinition definition = definitions.get(i);
                Class<?> cls = pendingClasses.get(i);
                String name = classToName.get(cls);
                try {
                    instrumentation.redefineClasses(definition);
                    redefined.add(cls);
                    digests.record(cls, pendingBytes.get(name));
                    applyInstanceFieldInitializers(List.of(cls), classToName, pendingBytes,
                            oldInstanceFieldsByTrackedClass);
                } catch (Throwable e) {
                    String hint = diagnose(name, e);
                    failed.add(name + ": " + shortMessage(e));
                    hints.add(hint);
                    HotReloadLog.warn("redefinition rejected for " + name + " (old class kept): " + e + " | " + hint);
                }
            }
        }
        if (batchSucceeded) {
            applyInstanceFieldInitializers(pendingClasses, classToName, pendingBytes,
                    oldInstanceFieldsByTrackedClass);
        }

        // 4) JDK 动态代理重生成（失败隔离，不影响主重定义结果）
        if (proxySnapshot != null && !redefined.isEmpty()) {
            try {
                JdkProxyRegenerator.Outcome outcome = new JdkProxyRegenerator(instrumentation)
                        .regenerate(allLoaded, redefined, proxySnapshot.proxyInterfacesBefore(),
                                proxySnapshot.interfaceHierarchyBefore());
                for (String hint : outcome.hints()) {
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                }
                if (!outcome.regenerated().isEmpty()) {
                    HotReloadLog.info("regenerated " + outcome.regenerated().size()
                            + " JDK proxy class(es): " + outcome.regenerated());
                }
            } catch (Throwable t) {
                HotReloadLog.warn("JDK proxy regeneration failed: " + t, t);
            }
        }
        return new RedefinitionResult(redefined, skipped, failed, hints);
    }

    /**
     * 所有已加载的同类定义都与当前字节码一致时跳过重定义。
     */
    private boolean isUnchanged(List<Class<?>> classes, byte[] bytes) {
        for (Class<?> cls : classes) {
            if (!digests.isCurrent(cls, bytes)) {
                return false;
            }
        }
        return true;
    }

    private void recordRedefined(List<Class<?>> classes, Map<Class<?>, String> classToName,
                                 Map<String, byte[]> bytesByName) {
        for (Class<?> cls : classes) {
            String name = classToName.get(cls);
            if (name != null) {
                digests.record(cls, bytesByName.get(name));
            }
        }
    }

    /**
     * 重定义成功后将新增实例字段的常量初值写回已跟踪的存量实例。
     * 异常隔离：失败只告警，不影响本次重定义结果。
     */
    private void applyInstanceFieldInitializers(List<Class<?>> classes, Map<Class<?>, String> classToName,
                                                Map<String, byte[]> bytesByName,
                                                Map<Class<?>, Set<String>> oldFieldsByTrackedClass) {
        if (classes == null || oldFieldsByTrackedClass.isEmpty()) {
            return;
        }
        for (Class<?> cls : classes) {
            try {
                Set<String> oldFields = oldFieldsByTrackedClass.get(cls);
                if (oldFields == null) {
                    continue;
                }
                String name = classToName.get(cls);
                byte[] newBytes = name == null ? null : bytesByName.get(name);
                if (newBytes == null) {
                    continue;
                }
                InstanceFieldInitSupport.applyNewFieldInitializers(cls, newBytes, oldFields);
            } catch (Throwable t) {
                HotReloadLog.warn("[instance-init] applying initial values failed for " + cls.getName() + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 匿名内部类漂移分析
    // ------------------------------------------------------------------

    /**
     * 对本批涉及的宿主类（请求的匿名类宿主、请求的类本身）计算漂移迁移计划。
     * 分析失败只告警并退回原有路径，不影响其它类。
     */
    private Map<String, AnonymousClassDriftResolver.DriftPlan> computeDriftPlans(
            Collection<String> classNames, Map<String, List<Class<?>>> loadedByName,
            Map<String, Set<String>> loadedAnonByHost) {
        Map<String, AnonymousClassDriftResolver.DriftPlan> plans = new LinkedHashMap<>();

        Set<String> candidateHosts = new LinkedHashSet<>();
        for (String name : classNames) {
            if (name == null || name.isEmpty()) {
                continue;
            }
            candidateHosts.add(name);
            String host = AnonymousClassDriftResolver.hostNameOf(name);
            if (host != null) {
                candidateHosts.add(host);
            }
        }

        Map<Path, List<String>> dirCache = new HashMap<>();
        for (String host : candidateHosts) {
            try {
                Set<String> oldNames = loadedAnonByHost.getOrDefault(host, Set.of());
                Map<String, AnonymousClassDriftResolver.ClassStructure> oldStructures = new TreeMap<>();
                for (String oldName : oldNames) {
                    oldStructures.put(oldName, snapshotConsistent(loadedByName.get(oldName)));
                }
                Map<String, byte[]> newBytes = readDiskAnonymousClassBytes(host, dirCache);
                if (oldStructures.isEmpty() && newBytes.isEmpty()) {
                    continue;
                }
                AnonymousClassDriftResolver.DriftPlan plan =
                        AnonymousClassDriftResolver.plan(host, oldStructures, newBytes);
                if (plan.groupSkipped() || plan.hasDrift()
                        || !plan.unresolvedOldNames().isEmpty() || !plan.addedNewNames().isEmpty()) {
                    plans.put(host, plan);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("anonymous class drift analysis failed for " + host + ": " + t, t);
            }
        }
        return plans;
    }

    private static AnonymousClassDriftResolver.DriftPlan anonPlanFor(
            String className, Map<String, String> anonymousHostByName,
            Map<String, AnonymousClassDriftResolver.DriftPlan> plansByHost) {
        String host = anonymousHostByName.get(className);
        return host == null ? null : plansByHost.get(host);
    }

    /**
     * 同名类若被多个 ClassLoader 加载且结构不一致，视为无法判定（返回 null，由计划保守处理）。
     */
    private static AnonymousClassDriftResolver.ClassStructure snapshotConsistent(List<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return null;
        }
        AnonymousClassDriftResolver.ClassStructure structure = AnonymousClassDriftResolver.snapshot(classes.get(0));
        for (int i = 1; i < classes.size(); i++) {
            AnonymousClassDriftResolver.ClassStructure other = AnonymousClassDriftResolver.snapshot(classes.get(i));
            if (structure == null ? other != null : !structure.equals(other)) {
                return null;
            }
        }
        return structure;
    }

    /**
     * 是否对该类执行 Lambda 槽位对齐：匿名/合成类与 JDK 代理不走该流程。
     */
    private static boolean shouldAlignLambda(String className, List<Class<?>> classes) {
        if (className == null || classes == null || classes.isEmpty()
                || AnonymousClassDriftResolver.isAnonymousLike(className)) {
            return false;
        }
        Class<?> cls = classes.get(0);
        try {
            if (cls.isSynthetic() || cls.isAnonymousClass()) {
                return false;
            }
            if (JdkProxyRegenerator.isJdkProxyClass(cls)) {
                return false;
            }
        } catch (Throwable ignored) {
            // 个别类反射异常时仍按普通类处理
        }
        return true;
    }

    /**
     * 尝试从类加载器资源读取旧类字节用于 Lambda 槽位指纹；仅当解析出的结构与旧类反射快照一致时采信。
     */
    private static byte[] readOldClassBytes(String className, List<Class<?>> classes,
                                            AnonymousClassDriftResolver.ClassStructure oldSnapshot) {
        if (oldSnapshot == null || classes == null || classes.isEmpty()) {
            return null;
        }
        ClassLoader loader = classes.get(0).getClassLoader();
        if (loader == null) {
            return null;
        }
        String resource = className.replace('.', '/') + ".class";
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            byte[] oldBytes = in.readAllBytes();
            AnonymousClassDriftResolver.ClassStructure parsed = AnonymousClassDriftResolver.parse(oldBytes);
            if (parsed == null || !parsed.equals(oldSnapshot)) {
                return null;
            }
            return oldBytes;
        } catch (Throwable t) {
            HotReloadLog.debug("cannot read old class bytes for " + className + ": " + t);
            return null;
        }
    }

    /**
     * 扫描 watch 根目录下该宿主类的磁盘匿名类文件（{@code Outer$<数字>.class}）。
     */
    private Map<String, byte[]> readDiskAnonymousClassBytes(String hostName, Map<Path, List<String>> dirCache) {
        int dot = hostName.lastIndexOf('.');
        String packageName = dot < 0 ? "" : hostName.substring(0, dot);
        String simpleHost = dot < 0 ? hostName : hostName.substring(dot + 1);
        String prefix = simpleHost + "$";
        Map<String, byte[]> result = new LinkedHashMap<>();
        for (Path root : watchRoots) {
            Path dir = packageName.isEmpty() ? root : root.resolve(packageName.replace('.', '/'));
            for (String fileName : listClassFiles(dir, dirCache)) {
                if (!fileName.endsWith(".class")) {
                    continue;
                }
                String base = fileName.substring(0, fileName.length() - ".class".length());
                if (!base.startsWith(prefix)) {
                    continue;
                }
                String suffix = base.substring(prefix.length());
                if (!isAllDigits(suffix)) {
                    continue;
                }
                String className = packageName.isEmpty() ? base : packageName + "." + base;
                if (result.containsKey(className)) {
                    continue;
                }
                try {
                    result.put(className, Files.readAllBytes(dir.resolve(fileName)));
                } catch (IOException e) {
                    HotReloadLog.warn("cannot read anonymous class file " + dir.resolve(fileName) + ": " + e);
                }
            }
        }
        return result;
    }

    private static boolean isAllDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> listClassFiles(Path dir, Map<Path, List<String>> dirCache) {
        Path key = dir.toAbsolutePath().normalize();
        List<String> cached = dirCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<String> names = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> stream = Files.list(dir)) {
                stream.forEach(path -> {
                    Path fileName = path.getFileName();
                    if (fileName != null && Files.isRegularFile(path)) {
                        names.add(fileName.toString());
                    }
                });
            } catch (IOException e) {
                HotReloadLog.debug("cannot list class directory " + dir + ": " + e);
            }
        }
        dirCache.put(key, names);
        return names;
    }

    // ------------------------------------------------------------------
    // JDK 动态代理重生成快照
    // ------------------------------------------------------------------

    private static ProxySnapshot captureProxySnapshot(Class<?>[] allLoaded, List<Class<?>> pendingClasses) {
        Set<String> pendingInterfaceNames = new HashSet<>();
        for (Class<?> cls : pendingClasses) {
            if (cls.isInterface()) {
                pendingInterfaceNames.add(cls.getName());
            }
        }
        if (pendingInterfaceNames.isEmpty()) {
            return null;
        }
        Map<String, List<String>> proxyInterfacesBefore = new HashMap<>();
        for (Class<?> loaded : allLoaded) {
            if (loaded != null && JdkProxyRegenerator.isJdkProxyClass(loaded)) {
                proxyInterfacesBefore.putIfAbsent(loaded.getName(),
                        JdkProxyRegenerator.interfaceNames(loaded.getInterfaces()));
            }
        }
        Map<String, List<String>> interfaceHierarchyBefore = new HashMap<>();
        for (Class<?> cls : pendingClasses) {
            if (cls.isInterface()) {
                interfaceHierarchyBefore.putIfAbsent(cls.getName(),
                        JdkProxyRegenerator.interfaceNames(cls.getInterfaces()));
            }
        }
        return new ProxySnapshot(proxyInterfacesBefore, interfaceHierarchyBefore);
    }

    private record ProxySnapshot(Map<String, List<String>> proxyInterfacesBefore,
                                 Map<String, List<String>> interfaceHierarchyBefore) {
    }

    // ------------------------------------------------------------------
    // 诊断与类文件读取
    // ------------------------------------------------------------------

    /**
     * 把 JVM 拒绝重定义的原因归类成可读的修复建议。
     */
    private static String diagnose(String className, Throwable error) {
        String message = error == null ? "" : String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
        if (message.contains("superclass") || message.contains("interface") || message.contains("hierarchy")) {
            return className + ": " + RESTART_HINT;
        }
        if (error instanceof UnsupportedOperationException
                || message.contains("redefine failed")
                || message.contains("schema")
                || message.contains("attempted to change")
                || message.contains("class redefinition")
                || message.contains("unsupported")) {
            return className + ": " + JBR_HINT;
        }
        if (message.contains("wrong class") || message.contains("no such")) {
            return className + ": 类定义不匹配或类被重新加载，请重试或重启";
        }
        if (message.contains("cannot be modified") || message.contains("not modifiable")) {
            return className + ": " + NOT_MODIFIABLE_HINT;
        }
        return className + ": JVM 拒绝重定义，已保留旧类；详见控制台 [HotReload] 日志";
    }

    private static String shortMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null) {
            return t.getClass().getSimpleName();
        }
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return message.length() > 180 ? message.substring(0, 180) + "..." : message;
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
