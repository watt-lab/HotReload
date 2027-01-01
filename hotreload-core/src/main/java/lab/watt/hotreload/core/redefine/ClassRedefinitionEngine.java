package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.ReloadTimingTracker;
import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixLedger;
import lab.watt.hotreload.core.redefine.initfix.InitFixPlan;
import lab.watt.hotreload.core.redefine.initfix.InitFixRuntimeDriver;
import lab.watt.hotreload.core.redefine.initfix.InitFixFieldResult;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import lab.watt.hotreload.core.redefine.safety.StructuralChangeDecision;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.util.HexFormat;
import java.util.stream.Stream;

/**
 * 基于 Instrumentation.redefineClasses 的类重定义引擎。
 *
 * <p>策略：先整批重定义，整批失败后降级为逐个重定义以隔离坏类；失败的类保留旧字节码并输出告警，
 * 不影响同一批里其它类的更新。失败原因会被归类，供 IDEA 插件与状态文件展示。</p>
 *
 * <p>增强：</p>
 * <ul>
 *   <li>匿名内部类序号漂移：按宿主类分组对比旧类结构快照与新字节结构，计算 new→old 迁移映射；
 *       重定义旧匿名类时提交改名后的新字节，重定义宿主类时改写其对匿名类的引用；映射不唯一或
 *       无法迁移时跳过并给出重启 hint（详见 {@link AnonymousClassDriftResolver}）。</li>
 *   <li>JDK 动态代理重生成：接口成功重定义后，尝试重新生成受影响的代理类并原地替换，
 *       失败只告警不影响主流程（详见 {@link JdkProxyRegenerator}）。</li>
 *   <li>两阶段 Schema-First（WS-C）：当本批存在需要补丁的新增实例字段（且存在存量 tracked 实例）时，
 *       先提交 Phase A 骨架（新结构 + 旧非构造器方法体）消除读穿窗口，再 Phase B 条件写存量实例，
 *       最后 Phase C 提交完整新字节（详见 {@link SchemaPhaseSkeleton}）。</li>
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
    private final List<Path> overrideRoots;
    private final ClassDigestRegistry digests;

    public ClassRedefinitionEngine(Instrumentation instrumentation, List<Path> watchRoots) {
        this(instrumentation, watchRoots, List.of());
    }

    /**
     * 完整构造器：{@code overrideRoots} 为类路径覆盖目录——已加载类来自 jar/fat-jar
     * BOOT-INF/lib/原始 classpath 时，覆盖目录存在同名 .class 则优先使用覆盖目录字节进行
     * 重定义、安全门与未变摘要判断；覆盖目录同时纳入监听并触发重载。
     */
    public ClassRedefinitionEngine(Instrumentation instrumentation, List<Path> watchRoots,
                                   List<Path> overrideRoots) {
        this.instrumentation = instrumentation;
        this.watchRoots = List.copyOf(watchRoots);
        this.overrideRoots = List.copyOf(overrideRoots);
        this.digests = new ClassDigestRegistry(this.watchRoots, this.overrideRoots);
        try {
            instrumentation.addTransformer(digests, false);
        } catch (Throwable t) {
            HotReloadLog.debug("cannot register class digest transformer: " + t);
        }
        try {
            instrumentation.addTransformer(
                    InstanceFieldInitSupport.constructorHookTransformer(this.watchRoots), false);
        } catch (Throwable t) {
            HotReloadLog.debug("cannot register instance tracking transformer: " + t);
        }
    }

    public List<Path> watchRoots() {
        return watchRoots;
    }

    /**
     * 类路径覆盖目录（读类字节时优先于 watchRoots）。
     */
    public List<Path> overrideRoots() {
        return overrideRoots;
    }

    /**
     * 读取类字节的所有候选根（override 优先，watch 兜底），供静态字段/枚举刷新器读取覆盖字节。
     */
    public List<Path> classRoots() {
        if (overrideRoots.isEmpty()) {
            return watchRoots;
        }
        List<Path> combined = new ArrayList<>(overrideRoots);
        combined.addAll(watchRoots);
        return List.copyOf(combined);
    }

    public RedefinitionResult redefine(Collection<String> classNames) {
        return redefine(classNames, null);
    }

    /**
     * 带耗时采集的重定义：{@code tracker} 非空时记录安全门批量分析与两阶段 Phase A/B/C 耗时。
     */
    public RedefinitionResult redefine(Collection<String> classNames, ReloadTimingTracker tracker) {
        List<Class<?>> redefined = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> hints = new ArrayList<>();
        List<RedefinitionResult.Outcome> outcomes = new ArrayList<>();
        if (classNames.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed, hints, outcomes);
        }

        Class<?>[] allLoaded = instrumentation.getAllLoadedClasses();
        Map<String, List<Class<?>>> loadedByName = new HashMap<>();
        for (Class<?> loaded : allLoaded) {
            loadedByName.computeIfAbsent(loaded.getName(), k -> new ArrayList<>()).add(loaded);
        }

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
        // 原子组致命丢弃名（3a）：在 pending 之前被安全门拒绝/匿名引用改写失败/InitFix 拒绝的类名。
        // 它们与某个 pending target 同原子组（宿主+匿名漂移成员）时，整组不得进入 Phase B/Phase C。
        Set<String> groupFatalDrops = new HashSet<>();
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

        LinkedHashSet<String> targets = new LinkedHashSet<>(classNames);
        for (String host : driftedHosts) {
            AnonymousClassDriftResolver.DriftPlan plan = plansByHost.get(host);
            targets.add(host);
            targets.addAll(plan.driftedOldNames());
        }

        StructuralChangeSafetyGate safetyGate = new StructuralChangeSafetyGate(targets, allLoaded, digests);

        // 第一阶段：收集所有到达安全门的候选类（className -> finalBytes），避免逐类重复构建 pre/post 世界
        Map<String, byte[]> gateCandidates = new LinkedHashMap<>();
        Map<String, List<Class<?>>> gateClasses = new HashMap<>();
        for (String className : targets) {
            AnonymousClassDriftResolver.DriftPlan anonPlan =
                    anonPlanFor(className, anonymousHostByName, plansByHost);
            AnonymousClassDriftResolver.DriftPlan hostPlan = plansByHost.get(className);
            if ((anonPlan != null && anonPlan.groupSkipped()) || (hostPlan != null && hostPlan.groupSkipped())) {
                AnonymousClassDriftResolver.DriftPlan skippedPlan = anonPlan != null ? anonPlan : hostPlan;
                // schema 漂移（同名新匿名类结构不一致且无迁移目标）：宿主同原子组必须中止（fail-closed），
                // 宿主标记失败并提示重启；匿名类仅跳过。纯歧义序号漂移（无 schema 漂移）仍整组跳过。
                boolean isHostOfSchemaDrift = skippedPlan != null && skippedPlan.hasSchemaDrift()
                        && AnonymousClassDriftResolver.hostNameOf(className) == null;
                if (isHostOfSchemaDrift) {
                    String reason = className + ": 匿名类 schema 漂移（同名新匿名类结构不一致且无迁移目标），"
                            + "同原子组中止重定义，需重启应用";
                    failed.add(reason);
                    outcomes.add(new RedefinitionResult.Outcome(className,
                            RedefinitionResult.OUTCOME_REJECTED, "anonymous schema drift aborts host group"));
                    if (hintKeys.add(reason)) {
                        hints.add(reason);
                    }
                    // 同组其它成员（若已进入 pending）不得提交 Phase B/C
                    groupFatalDrops.add(className);
                    HotReloadLog.warn(reason);
                } else {
                    skipped.add(className);
                    outcomes.add(new RedefinitionResult.Outcome(className,
                            RedefinitionResult.OUTCOME_SKIPPED, "anonymous drift unresolved"));
                    HotReloadLog.warn("anonymous class drift unresolved for " + className
                            + ", skipped redefinition (restart required)");
                }
                continue;
            }
            List<Class<?>> classes = loadedByName.get(className);
            if (classes == null || classes.isEmpty()) {
                skipped.add(className);
                outcomes.add(new RedefinitionResult.Outcome(className,
                        RedefinitionResult.OUTCOME_SKIPPED, "not loaded"));
                HotReloadLog.debug("class not loaded, skipped: " + className);
                continue;
            }
            if (anonPlan != null && anonPlan.isUnresolvedOld(className)) {
                // schema 漂移（同名新匿名类结构不一致）：宿主新字节码仍引用该名字但构造器/字段表不兼容，
                // 必须连同宿主同原子组一起中止（fail-closed），不能只跳过该匿名类而放行宿主。
                if (anonPlan.isSchemaDriftOld(className)) {
                    String host = anonymousHostByName.get(className);
                    if (host != null) {
                        groupFatalDrops.add(host);
                    }
                }
                skipped.add(className);
                outcomes.add(new RedefinitionResult.Outcome(className,
                        RedefinitionResult.OUTCOME_SKIPPED, "anonymous class no migratable new class"));
                HotReloadLog.warn("old anonymous class " + className
                        + " has no migratable new class, skipped redefinition");
                continue;
            }
            byte[] bytes;
            if (anonPlan != null && anonPlan.isDriftedOld(className)) {
                bytes = anonPlan.rewrittenBytesFor(className);
                if (bytes == null) {
                    skipped.add(className);
                    outcomes.add(new RedefinitionResult.Outcome(className,
                            RedefinitionResult.OUTCOME_SKIPPED, "anonymous drift bytes unavailable"));
                    continue;
                }
            } else {
                bytes = readClassBytes(className);
            }
            if (bytes == null) {
                skipped.add(className);
                outcomes.add(new RedefinitionResult.Outcome(className,
                        RedefinitionResult.OUTCOME_SKIPPED, "class file not found"));
                HotReloadLog.debug("class file not found under watch roots, skipped: " + className);
                continue;
            }
            if (hostPlan != null && !hostPlan.hostReferenceRemap().isEmpty()) {
                try {
                    bytes = BytecodeNameRemapper.remap(bytes, hostPlan.hostReferenceRemap());
                } catch (Throwable t) {
                    failed.add(className + ": 匿名内部类引用改写失败");
                    outcomes.add(new RedefinitionResult.Outcome(className,
                            RedefinitionResult.OUTCOME_REJECTED, "anonymous reference remap failed"));
                    String hint = className + ": 匿名内部类序号漂移引用改写失败（" + shortMessage(t) + "），请重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    groupFatalDrops.add(className);
                    HotReloadLog.warn("cannot rewrite anonymous class references for " + className + ": " + t, t);
                    continue;
                }
            }
            if (isUnchanged(classes, bytes)) {
                HotReloadLog.debug("class bytes unchanged, skipped: " + className);
                continue;
            }
            if (shouldAlignLambda(className, classes)) {
                try {
                    AnonymousClassDriftResolver.ClassStructure oldSnapshot = snapshotConsistent(classes);
                    byte[] oldBytes = readOldClassBytes(className, classes, oldSnapshot);
                    LambdaSlotAligner.Outcome outcome =
                            LambdaSlotAligner.align(className, oldBytes, oldSnapshot, bytes);
                    if (outcome.skipped()) {
                        skipped.add(className);
                        outcomes.add(new RedefinitionResult.Outcome(className,
                                RedefinitionResult.OUTCOME_SKIPPED, "lambda alignment skipped"));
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
                    outcomes.add(new RedefinitionResult.Outcome(className,
                            RedefinitionResult.OUTCOME_SKIPPED, "lambda alignment failed"));
                    String hint = className + ": Lambda 槽位对齐失败（" + shortMessage(t) + "），已跳过重定义，请重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    HotReloadLog.warn("lambda slot alignment failed for " + className + ": " + t, t);
                    continue;
                }
            }
            // 到达安全门：收集候选类
            gateCandidates.put(className, bytes);
            gateClasses.put(className, classes);
        }

        // 批量分析：一次构建 pre/post 世界，避免逐类重复构建
        Map<String, StructuralChangeDecision> gateResults = new LinkedHashMap<>();
        if (!gateCandidates.isEmpty()) {
            long gateStartNanos = System.nanoTime();
            try {
                gateResults = safetyGate.analyzeBatch(gateCandidates.keySet(), gateCandidates, allLoaded);
            } catch (Throwable t) {
                HotReloadLog.warn("safety gate batch analysis failed: " + t, t);
                // fail-closed：所有候选类保守跳过
                for (String className : gateCandidates.keySet()) {
                    gateResults.put(className, StructuralChangeDecision.reject(
                            SafetyCode.REDEFINE_BYTES_INVALID,
                            className + ": 结构变更安全门批量分析失败（" + shortMessage(t) + "），保守跳过重定义，请重启应用"));
                }
            } finally {
                if (tracker != null) {
                    tracker.recordSafetyGate(System.nanoTime() - gateStartNanos);
                }
            }
        }

        // 第二阶段：应用安全门决策，继续后续流程
        List<PendingTarget> pending = new ArrayList<>();
        for (String className : gateCandidates.keySet()) {
            List<Class<?>> classes = gateClasses.get(className);
            byte[] bytes = gateCandidates.get(className);
            StructuralChangeDecision gateDecision = gateResults.get(className);
            SafetyCode gateCode = null;
            String gateReason = null;
            if (gateDecision != null && !gateDecision.allowed()) {
                gateCode = gateDecision.code();
                gateReason = gateDecision.hint() != null ? gateDecision.hint() : gateDecision.reason();
            }
            if (gateCode != null) {
                skipped.add(className);
                outcomes.add(new RedefinitionResult.Outcome(className,
                        RedefinitionResult.OUTCOME_SKIPPED, gateCode + ": " + shortReason(gateReason)));
                String hint = gateReason;
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                // 安全门拒绝：同原子组（宿主+匿名漂移成员）的其它成员不得进入 Phase B/C
                groupFatalDrops.add(className);
                HotReloadLog.warn(hint);
                continue;
            }

            // 有存量实例（自身或已跟踪子类）即分析 InitFix：父类新增字段时只有子类实例被跟踪，
            // 仍应分析并两阶段补字段（不能仅看 hasTracked(自身)）
            boolean tracked = !TrackedInstances.snapshotFor(classes.get(0)).isEmpty();
            Set<String> oldFieldKeys = tracked
                    ? InstanceFieldInitSupport.instanceFieldKeys(classes.get(0))
                    : Set.of();
            PendingTarget target = new PendingTarget(className, classes, bytes, tracked, oldFieldKeys);
            if (tracked) {
                try {
                    target.plan = InitFixEngine.analyze(className, classes.get(0), oldFieldKeys,
                            bytes, classes.get(0).getClassLoader());
                } catch (Throwable t) {
                    HotReloadLog.warn("[initfix] analysis failed for " + className + ": " + t);
                }
            }
            if (target.plan != null && hasRejectedNonZeroField(target.plan)) {
                skipped.add(className);
                outcomes.add(new RedefinitionResult.Outcome(className,
                        RedefinitionResult.OUTCOME_SKIPPED, "initfix rejected non-zero field (fail-closed)"));
                String hint = className + ": 新增实例字段存在非零初值但切片提取失败，为避免静默零值已跳过重定义，请重启应用";
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                // InitFix 分析 fail-closed 拒绝：同原子组的其它成员不得进入 Phase B/C
                groupFatalDrops.add(className);
                HotReloadLog.warn(hint);
                continue;
            }
            if (target.plan != null && InitFixEngine.hasInstanceFieldWork(target.plan)
                    && tracked) {
                target.needsTwoPhase = true;
            }
            pending.add(target);
        }

        if (pending.isEmpty()) {
            return new RedefinitionResult(redefined, skipped, failed, hints, outcomes);
        }

        boolean twoPhase = pending.stream().anyMatch(t -> t.needsTwoPhase);
        if (twoPhase) {
            twoPhaseCommit(pending, redefined, skipped, failed, hints, hintKeys, allLoaded, groupFatalDrops, tracker);
        } else {
            singlePhaseCommit(pending, redefined, failed, hints, hintKeys, allLoaded, groupFatalDrops, tracker);
        }

        if (!redefined.isEmpty()) {
            try {
                ProxySnapshot proxySnapshot = captureProxySnapshot(allLoaded, redefined);
                if (proxySnapshot != null) {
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
                }
            } catch (Throwable t) {
                HotReloadLog.warn("JDK proxy regeneration failed: " + t, t);
            }
            try {
                StaleReflectionRefresher.refresh(instrumentation, redefined);
            } catch (Throwable t) {
                HotReloadLog.warn("stale reflection refresh failed: " + t, t);
            }
        }

        buildOutcomes(pending, redefined, skipped, failed, outcomes);
        return new RedefinitionResult(redefined, skipped, failed, hints, outcomes);
    }
    private static final class PendingTarget {
        final String className;
        final List<Class<?>> classes;
        final byte[] finalBytes;
        final boolean tracked;
        final Set<String> oldFieldKeys;
        InitFixPlan plan;
        boolean needsTwoPhase;
        byte[] skeletonBytes;
        boolean skippedForSkeleton;

        PendingTarget(String className, List<Class<?>> classes, byte[] finalBytes,
                      boolean tracked, Set<String> oldFieldKeys) {
            this.className = className;
            this.classes = classes;
            this.finalBytes = finalBytes;
            this.tracked = tracked;
            this.oldFieldKeys = oldFieldKeys;
        }
    }

    private static boolean hasRejectedNonZeroField(InitFixPlan plan) {
        if (plan == null || plan.results() == null) {
            return false;
        }
        for (Map.Entry<String, InitFixFieldResult> entry : plan.results().entrySet()) {
            String status = entry.getValue().status().name();
            if (!"NOTHING_TO_PATCH".equals(status) && !"PATCHED".equals(status)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 单阶段提交（兼容旧行为）
    // ------------------------------------------------------------------

    private void singlePhaseCommit(List<PendingTarget> pending, List<Class<?>> redefined,
                                   List<String> failed, List<String> hints, Set<String> hintKeys,
                                   Class<?>[] allLoaded, Set<String> groupFatalDrops,
                                   ReloadTimingTracker tracker) {
        List<ClassDefinition> definitions = new ArrayList<>();
        List<Class<?>> pendingClasses = new ArrayList<>();
        Map<Class<?>, String> classToName = new HashMap<>();
        Map<String, byte[]> pendingBytes = new LinkedHashMap<>();
        Map<Class<?>, Set<String>> oldInstanceFieldsByTrackedClass = new HashMap<>();
        Map<String, PendingTarget> targetByName = new HashMap<>();
        Map<PendingTarget, Set<Class<?>>> succeededClasses = new HashMap<>();
        Set<PendingTarget> nonModifiableTargets = new HashSet<>();
        Set<PendingTarget> groupFatalDropped = new HashSet<>();
        // 预扫描：同组任一目标含不可重定义 Class → 整组预中止（避免宿主/匿名不一致提交）
        Set<String> nonModifiableGroupKeys = new HashSet<>();
        for (PendingTarget target : pending) {
            for (Class<?> cls : target.classes) {
                if (!instrumentation.isModifiableClass(cls)) {
                    nonModifiableGroupKeys.add(atomicGroupKey(target.className));
                    break;
                }
            }
        }

        for (PendingTarget target : pending) {
            // 原子组（3a）：同组（宿主+匿名漂移成员）已有成员被安全门/InitFix 拒绝、
            // 或含不可重定义 Class，整组保守失败，不提交
            boolean groupFatal = groupFatalDrops.stream()
                    .anyMatch(name -> atomicGroupKey(name).equals(atomicGroupKey(target.className)))
                    || nonModifiableGroupKeys.contains(atomicGroupKey(target.className));
            if (groupFatal) {
                String reason = "同组其他成员被安全门/InitFix 拒绝或失败，整组中止重定义";
                failed.add(target.className + ": " + reason);
                String hint = target.className + ": " + reason + "，需重启应用";
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                recordLedgerRedefineFailed(target);
                HotReloadLog.warn(hint);
                groupFatalDropped.add(target); // 标记，避免汇总循环重复记账
                continue;
            }
            boolean modifiable = true;
            byte[] instrumentedBytes = null;
            boolean instrumentedComputed = false;
            for (Class<?> cls : target.classes) {
                if (!instrumentation.isModifiableClass(cls)) {
                    failed.add(target.className + " (不可重定义)");
                    hints.add(target.className + ": " + NOT_MODIFIABLE_HINT);
                    modifiable = false;
                    continue;
                }
                if (target.tracked) {
                    oldInstanceFieldsByTrackedClass.put(cls, target.oldFieldKeys);
                    if (!instrumentedComputed) {
                        instrumentedBytes = InstanceFieldInitSupport.instrumentConstructors(target.finalBytes);
                        instrumentedComputed = true;
                    }
                }
                byte[] submitted = target.tracked && instrumentedBytes != null ? instrumentedBytes : target.finalBytes;
                definitions.add(new ClassDefinition(cls, submitted));
                pendingClasses.add(cls);
                classToName.put(cls, target.className);
            }
            targetByName.put(target.className, target);
            if (modifiable) {
                pendingBytes.put(target.className, target.finalBytes);
            } else {
                // 含不可重定义类：整体不得记为成功（保守失败）
                nonModifiableTargets.add(target);
            }
        }

        if (definitions.isEmpty()) {
            return;
        }

        for (Class<?> cls : pendingClasses) {
            digests.forget(cls);
        }
        try {
            instrumentation.redefineClasses(definitions.toArray(new ClassDefinition[0]));
            for (PendingTarget target : pending) {
                if (!nonModifiableTargets.contains(target)) {
                    succeededClasses.put(target, new HashSet<>(target.classes));
                }
            }
        } catch (Throwable batchError) {
            HotReloadLog.debug("batch redefinition failed, retrying class by class: " + batchError);
            for (int i = 0; i < definitions.size(); i++) {
                ClassDefinition definition = definitions.get(i);
                Class<?> cls = pendingClasses.get(i);
                PendingTarget target = targetByName.get(classToName.get(cls));
                try {
                    instrumentation.redefineClasses(definition);
                    succeededClasses.computeIfAbsent(target, k -> new HashSet<>()).add(cls);
                } catch (Throwable e) {
                    HotReloadLog.warn("redefinition rejected for " + target.className
                            + " (old class kept): " + e);
                }
            }
        }

        // 多 ClassLoader 同名类（3b）：target 的所有 Class 定义都成功才记摘要/记 redefined；
        // 部分失败保守标记失败/重启并写台账 REDEFINE_FAILED，不把整体标成功、不写摘要
        for (PendingTarget target : pending) {
            if (groupFatalDropped.contains(target)) {
                continue; // 组级预中止已在收集阶段记账，避免汇总循环重复
            }
            if (nonModifiableTargets.contains(target)) {
                continue; // 不可重定义：已在收集阶段记录失败
            }
            Set<Class<?>> succeeded = succeededClasses.get(target);
            if (succeeded != null && target.classes.stream().allMatch(succeeded::contains)) {
                redefined.addAll(target.classes);
                recordRedefined(target.classes, classToName, pendingBytes);
                applyInstanceFieldInitializers(target.classes, classToName, pendingBytes,
                        oldInstanceFieldsByTrackedClass);
            } else {
                String reason = (succeeded == null || succeeded.isEmpty())
                        ? "重定义失败" : "部分 ClassLoader 重定义失败";
                String hint = target.className + ": " + reason + "（多 ClassLoader 需全部成功），需重启应用";
                failed.add(target.className + ": " + reason);
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                recordLedgerRedefineFailed(target);
                HotReloadLog.warn(hint);
            }
        }
    }

    // ------------------------------------------------------------------
    // 两阶段提交（Phase A -> B -> C）
    // ------------------------------------------------------------------

    private void twoPhaseCommit(List<PendingTarget> pending, List<Class<?>> redefined,
                                List<String> skipped, List<String> failed, List<String> hints,
                                Set<String> hintKeys, Class<?>[] allLoaded, Set<String> groupFatalDrops,
                                ReloadTimingTracker tracker) {
        // 原子组（3a）：宿主类与其匿名漂移成员归入同一组（匿名类按 hostNameOf 推导宿主）；
        // 非匿名类按自身类名成组。同组中任一成员被安全门跳过、Phase A 失败、skippedForSkeleton
        // 或未成功时，整组不得进入 Phase B/Phase C，也不得记摘要/记入 redefined。
        Map<String, List<PendingTarget>> groups = new LinkedHashMap<>();
        for (PendingTarget target : pending) {
            groups.computeIfAbsent(atomicGroupKey(target.className), k -> new ArrayList<>()).add(target);
        }

        for (PendingTarget target : pending) {
            if (target.needsTwoPhase) {
                byte[] oldBytes = readOldClassBytesForSkeleton(target);
                byte[] skeleton = SchemaPhaseSkeleton.compute(oldBytes, target.finalBytes);
                if (skeleton == null) {
                    // 骨架无法合成（删除成员或旧字节缺失）：该类有 InitFix 计划时回退单阶段会
                    // 静默不补字段（零值），必须跳过并提示重启；无 InitFix 工作的纯结构变更可单阶段
                    if (target.plan != null && InitFixEngine.hasInstanceFieldWork(target.plan)) {
                        target.skippedForSkeleton = true;
                        HotReloadLog.warn("[schema-phase] " + target.className
                                + " cannot build skeleton but has InitFix plan, skipping (restart required)");
                    } else {
                        target.needsTwoPhase = false;
                        HotReloadLog.warn("[schema-phase] " + target.className
                                + " cannot build skeleton, fallback to single-phase");
                    }
                } else {
                    target.skeletonBytes = skeleton;
                }
            }
        }

        if (pending.stream().noneMatch(t -> t.needsTwoPhase)) {
            singlePhaseCommit(pending, redefined, failed, hints, hintKeys, allLoaded, groupFatalDrops, tracker);
            return;
        }

        // 组级预中止：同组已有成员被安全门拒绝（groupFatalDrops）、骨架无法合成（skippedForSkeleton）、
        // 或含不可重定义 Class，整组不再提交 Phase A，避免组内部分类被单独更新造成宿主/匿名不一致
        Set<String> nonModifiableGroupKeys = new HashSet<>();
        for (PendingTarget target : pending) {
            for (Class<?> cls : target.classes) {
                if (!instrumentation.isModifiableClass(cls)) {
                    nonModifiableGroupKeys.add(atomicGroupKey(target.className));
                    break;
                }
            }
        }
        Set<PendingTarget> preAborted = new HashSet<>();
        Map<String, String> preAbortReason = new HashMap<>();
        for (Map.Entry<String, List<PendingTarget>> entry : groups.entrySet()) {
            String key = entry.getKey();
            boolean gateFatal = groupFatalDrops.stream()
                    .anyMatch(name -> atomicGroupKey(name).equals(key));
            boolean skeletonFatal = entry.getValue().stream().anyMatch(t -> t.skippedForSkeleton);
            boolean nonModifiableFatal = nonModifiableGroupKeys.contains(key);
            if (gateFatal || skeletonFatal || nonModifiableFatal) {
                preAborted.addAll(entry.getValue());
                preAbortReason.put(key, nonModifiableFatal
                        ? "同组含不可重定义的 Class，整组中止重定义"
                        : skeletonFatal
                                ? "同组骨架无法合成，整组中止重定义"
                                : "同组其他成员被安全门/InitFix 拒绝，整组中止重定义");
            }
        }

        List<ClassDefinition> phaseADefinitions = new ArrayList<>();
        Map<ClassDefinition, PendingTarget> defToTarget = new LinkedHashMap<>();
        Set<PendingTarget> submittedTargets = new LinkedHashSet<>();
        for (PendingTarget target : pending) {
            if (target.skippedForSkeleton || preAborted.contains(target)) {
                continue; // 骨架无法合成 / 同组已有成员失败：跳过，不提交 Phase A
            }
            byte[] phaseABytes = target.needsTwoPhase ? target.skeletonBytes : target.finalBytes;
            if (target.tracked) {
                phaseABytes = InstanceFieldInitSupport.instrumentConstructors(phaseABytes);
            }
            for (Class<?> cls : target.classes) {
                ClassDefinition def = new ClassDefinition(cls, phaseABytes);
                phaseADefinitions.add(def);
                defToTarget.put(def, target);
            }
            submittedTargets.add(target);
        }
        for (PendingTarget target : pending) {
            for (Class<?> cls : target.classes) {
                digests.forget(cls);
            }
        }

        // Phase A：同一 target 的所有 Class 定义（多 ClassLoader 同名类）都成功才算 Phase A 成功（3b）
        long phaseAStartNanos = System.nanoTime();
        Set<PendingTarget> phaseASucceeded = new HashSet<>();
        Set<PendingTarget> phaseAFailed = new HashSet<>();
        Map<PendingTarget, Set<Class<?>>> phaseASucceededClasses = new HashMap<>();
        if (!phaseADefinitions.isEmpty()) {
            try {
                instrumentation.redefineClasses(phaseADefinitions.toArray(new ClassDefinition[0]));
                for (PendingTarget target : submittedTargets) {
                    phaseASucceededClasses.put(target, new HashSet<>(target.classes));
                }
            } catch (Throwable batchError) {
                HotReloadLog.debug("[schema-phase] batch Phase A failed, retrying per class: " + batchError);
                for (ClassDefinition def : phaseADefinitions) {
                    PendingTarget target = defToTarget.get(def);
                    Class<?> cls = def.getDefinitionClass();
                    try {
                        instrumentation.redefineClasses(def);
                        phaseASucceededClasses.computeIfAbsent(target, k -> new HashSet<>()).add(cls);
                    } catch (Throwable e) {
                        HotReloadLog.warn("[schema-phase] Phase A rejected for " + target.className
                                + " (old class kept): " + e);
                    }
                }
            }
        }
        for (PendingTarget target : submittedTargets) {
            Set<Class<?>> succeeded = phaseASucceededClasses.get(target);
            if (succeeded != null && target.classes.stream().allMatch(succeeded::contains)) {
                phaseASucceeded.add(target);
            } else {
                // 部分成功不得把整体标成功：保守标记失败/重启并写台账
                phaseAFailed.add(target);
                String reason = (succeeded == null || succeeded.isEmpty())
                        ? "Phase A 失败" : "Phase A 部分 ClassLoader 失败";
                String hint = target.className + ": " + reason + "（多 ClassLoader 需全部成功），需重启应用";
                failed.add(target.className + ": " + reason);
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                recordLedgerRedefineFailed(target);
                HotReloadLog.warn(hint);
            }
        }
        if (tracker != null) {
            tracker.recordPhaseA(System.nanoTime() - phaseAStartNanos);
        }

        for (Map.Entry<String, List<PendingTarget>> entry : groups.entrySet()) {
            List<PendingTarget> group = entry.getValue();
            boolean preFatal = preAborted.stream().anyMatch(group::contains);
            boolean postFatal = group.stream().anyMatch(t -> !phaseASucceeded.contains(t));
            if (preFatal || postFatal) {
                // 组原子性：任一成员未成功 → 整组不进 Phase B/C，不记摘要、不进 redefined
                for (PendingTarget target : group) {
                    if (target.skippedForSkeleton || phaseAFailed.contains(target)) {
                        continue; // skippedForSkeleton 收尾循环统一标记；Phase A 失败已单独记录
                    }
                    String reason = preFatal
                            ? preAbortReason.getOrDefault(entry.getKey(),
                                    "同组其他成员被安全门/InitFix 拒绝，整组中止重定义")
                            : "Phase A 成功但同组其他成员失败，Phase B/C 中止";
                    failed.add(target.className + ": " + reason);
                    String hint = target.className + ": " + reason + "，需重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    recordLedgerRedefineFailed(target);
                    HotReloadLog.warn(hint);
                }
                continue;
            }
            // 组完整：Phase B（存量实例字段补齐）
            long phaseBStartNanos = System.nanoTime();
            for (PendingTarget target : group) {
                if (target.needsTwoPhase && target.plan != null) {
                    try {
                        InitFixRuntimeDriver.ApplySummary summary =
                                InitFixEngine.apply(target.plan, target.classes.get(0));
                        logInitFixSummary(target.className, summary);
                    } catch (Throwable t) {
                        HotReloadLog.warn("[initfix] Phase B apply failed for " + target.className + ": " + t, t);
                    }
                }
            }
            if (tracker != null) {
                tracker.recordPhaseB(System.nanoTime() - phaseBStartNanos);
            }
            // Phase C（3b：全部 Class 都成功才记摘要）+ 单阶段成员记录
            // 组级回滚：同组任一成员 Phase C 失败 → 整组不记 redefined/摘要（避免"一个新字节+一个骨架"半状态）
            long phaseCStartNanos = System.nanoTime();
            Map<PendingTarget, String> cFailedReason = new LinkedHashMap<>();
            for (PendingTarget target : group) {
                if (!target.needsTwoPhase) {
                    continue; // 纯方法体成员：Phase A 已提交最终字节，组完整后统一记录
                }
                byte[] finalBytes = target.finalBytes;
                if (target.tracked) {
                    finalBytes = InstanceFieldInitSupport.instrumentConstructors(finalBytes);
                }
                Set<Class<?>> cSucceeded = new HashSet<>();
                for (Class<?> cls : target.classes) {
                    try {
                        instrumentation.redefineClasses(new ClassDefinition(cls, finalBytes));
                        cSucceeded.add(cls);
                    } catch (Throwable e) {
                        String hint = diagnose(target.className, e);
                        failed.add(target.className + ": Phase C " + shortMessage(e));
                        hints.add(hint);
                        HotReloadLog.warn("[schema-phase] Phase C rejected for " + target.className
                                + " (skeleton kept): " + e + " | " + hint);
                    }
                }
                if (!target.classes.stream().allMatch(cSucceeded::contains)) {
                    cFailedReason.put(target, "Phase C 部分 ClassLoader 失败");
                }
            }
            if (tracker != null) {
                tracker.recordPhaseC(System.nanoTime() - phaseCStartNanos);
            }
            // 组级判定：同组任一成员 Phase C 失败 → 整组回滚，不记任何 redefined/摘要
            boolean groupCFailed = !cFailedReason.isEmpty();
            if (groupCFailed) {
                for (PendingTarget target : group) {
                    if (!target.needsTwoPhase) {
                        // 纯方法体成员：Phase A 已提交最终字节（无法回滚），标记失败提示重启
                        failed.add(target.className + ": 同组其他成员 Phase C 失败，整组不一致");
                        String hint = target.className
                                + ": 同组其他成员 Phase C 失败，纯方法体成员已提交新字节，整组不一致，需重启应用";
                        if (hintKeys.add(hint)) {
                            hints.add(hint);
                        }
                        HotReloadLog.warn(hint);
                        continue;
                    }
                    recordLedgerRedefineFailed(target);
                    String hint = target.className + ": 同组其他成员 Phase C 失败，整组回滚，需重启应用";
                    if (hintKeys.add(hint)) {
                        hints.add(hint);
                    }
                    HotReloadLog.warn(hint);
                }
            } else {
                // 组 Phase C 全部成功：记录 redefined + 摘要
                for (PendingTarget target : group) {
                    if (!target.needsTwoPhase) {
                        recordRedefined(target.classes, target.className, target.finalBytes);
                        redefined.addAll(target.classes);
                        continue;
                    }
                    recordRedefined(target.classes, target.className, target.finalBytes);
                    redefined.addAll(target.classes);
                }
            }
        }

        // 骨架无法合成且有 InitFix 计划的类：跳过并提示重启（避免静默零值）
        for (PendingTarget target : pending) {
            if (target.skippedForSkeleton) {
                skipped.add(target.className);
                String hint = target.className + ": 新增实例字段需两阶段但骨架无法合成（旧字节缺失或含删除成员），需重启应用";
                if (hintKeys.add(hint)) {
                    hints.add(hint);
                }
                HotReloadLog.warn(hint);
            }
        }
    }

    /**
     * 原子组键（3a）：匿名漂移类归到其宿主类（hostNameOf 推导），宿主与非匿名类按自身类名成组。
     */
    private static String atomicGroupKey(String className) {
        if (AnonymousClassDriftResolver.isAnonymousLike(className)) {
            String host = AnonymousClassDriftResolver.hostNameOf(className);
            return host != null ? host : className;
        }
        return className;
    }

    private byte[] readOldClassBytesForSkeleton(PendingTarget target) {
        Class<?> cls = target.classes.get(0);
        // 优先从缓存读取类加载时记录的原始字节（真实旧字节）
        byte[] cached = digests.oldBytesOf(cls);
        if (cached != null) {
            return cached;
        }
        // 缓存未命中：回退读 resource，但排除与新字节相同的（重编译后 resource 是新字节）
        ClassLoader loader = cls.getClassLoader();
        if (loader != null) {
            String resource = target.className.replace('.', '/') + ".class";
            try (InputStream in = loader.getResourceAsStream(resource)) {
                if (in != null) {
                    byte[] resourceBytes = in.readAllBytes();
                    if (!java.util.Arrays.equals(resourceBytes, target.finalBytes)) {
                        return resourceBytes;
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("cannot read old class bytes for skeleton " + target.className + ": " + t);
            }
        }
        return null;
    }

    private static void recordLedgerRedefineFailed(PendingTarget target) {
        try {
            InitFixLedger ledger = InitFixEngine.ledger();
            if (target.plan != null && target.plan.results() != null) {
                for (Map.Entry<String, InitFixFieldResult> entry : target.plan.results().entrySet()) {
                    if (entry.getValue().isPatched()) {
                        ledger.recordFailure(target.classes.get(0), entry.getKey(),
                                InitFixLedger.ReasonCode.REDEFINE_FAILED, "Phase A/C redefine failed");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void logInitFixSummary(String className, InitFixRuntimeDriver.ApplySummary summary) {
        if (summary == null || summary.outcomes() == null || summary.outcomes().isEmpty()) {
            return;
        }
        int written = 0;
        int skipped = 0;
        int failed = 0;
        for (InitFixRuntimeDriver.FieldOutcome outcome : summary.outcomes()) {
            written += outcome.written();
            skipped += outcome.skipped();
            failed += outcome.failed();
        }
        HotReloadLog.info("[INITFIX] " + className + " applied: written=" + written
                + " skipped=" + skipped + " failed=" + failed);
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

    private void recordRedefined(List<Class<?>> classes, String className, byte[] bytes) {
        for (Class<?> cls : classes) {
            digests.record(cls, bytes);
        }
    }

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

    private void buildOutcomes(List<PendingTarget> pending, List<Class<?>> redefined,
                               List<String> skipped, List<String> failed,
                               List<RedefinitionResult.Outcome> outcomes) {
        Set<String> appliedNames = new HashSet<>();
        for (Class<?> cls : redefined) {
            if (cls != null) {
                appliedNames.add(cls.getName());
            }
        }
        for (PendingTarget target : pending) {
            if (appliedNames.contains(target.className)) {
                outcomes.add(new RedefinitionResult.Outcome(target.className,
                        RedefinitionResult.OUTCOME_APPLIED, "redefined (two-phase or single-phase)"));
            } else if (failed.stream().anyMatch(f -> f.startsWith(target.className + ":"))) {
                outcomes.add(new RedefinitionResult.Outcome(target.className,
                        RedefinitionResult.OUTCOME_REJECTED, "redefinition failed"));
            } else {
                outcomes.add(new RedefinitionResult.Outcome(target.className,
                        RedefinitionResult.OUTCOME_SKIPPED, "skipped"));
            }
        }
    }

    private static String shortReason(String reason) {
        if (reason == null) {
            return "";
        }
        String text = reason.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }

    // ------------------------------------------------------------------
    // 匿名内部类漂移分析
    // ------------------------------------------------------------------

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
        }
        return true;
    }

    private byte[] readOldClassBytes(String className, List<Class<?>> classes,
                                     AnonymousClassDriftResolver.ClassStructure oldSnapshot) {
        if (oldSnapshot == null || classes == null || classes.isEmpty()) {
            return null;
        }
        Class<?> cls = classes.get(0);
        // 优先用类加载时/上次重定义成功时缓存的真实旧字节：dev 快照目录会被原地覆盖成新字节，
        // 只读 resource 拿不到旧字节会导致 LambdaSlotAligner 无法做指纹匹配而跳过重定义。
        byte[] cached = digests.oldBytesOf(cls);
        if (cached != null) {
            AnonymousClassDriftResolver.ClassStructure parsedCached = AnonymousClassDriftResolver.parse(cached);
            if (parsedCached != null && parsedCached.equals(oldSnapshot)) {
                return cached;
            }
        }
        ClassLoader loader = cls.getClassLoader();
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

    private static ProxySnapshot captureProxySnapshot(Class<?>[] allLoaded, List<Class<?>> redefinedClasses) {
        Set<String> pendingInterfaceNames = new HashSet<>();
        for (Class<?> cls : redefinedClasses) {
            if (cls != null && cls.isInterface()) {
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
        for (Class<?> cls : redefinedClasses) {
            if (cls != null && cls.isInterface()) {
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

    private boolean isUnchanged(List<Class<?>> classes, byte[] bytes) {
        for (Class<?> cls : classes) {
            if (!digests.isCurrent(cls, bytes)) {
                return false;
            }
        }
        return true;
    }

    private byte[] readClassBytes(String className) {
        String relative = className.replace('.', '/') + ".class";
        // 优先读类路径覆盖目录（委托摘要缓存统一读取 override 字节）：已加载类来自 jar/fat-jar/
        // 原始 classpath 时，覆盖目录同名 .class 优先，避免被原 classpath 旧字节或 resource 读取误判为未变
        byte[] override = digests.overrideBytesOf(className);
        if (override != null) {
            return override;
        }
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

    // ------------------------------------------------------------------
    // 运行期证据工具（/stale、/inspect）：只读 introspection，不触发重定义
    // ------------------------------------------------------------------

    /** 一个 stale 类条目：已加载字节与磁盘/override 字节不一致。 */
    public record StaleEntry(String className, String classLoader, String reason, String digest) {
    }

    /**
     * 检查已加载类与磁盘/override 字节是否一致：遍历 watch 根下已加载的应用类，
     * 读磁盘字节与 {@link ClassDigestRegistry#isCurrent(Class, byte[])} 比对；不一致即 stale。
     * 生成的代理/CGLIB 类（不在 watch 根）跳过。仅诊断，不修改任何状态。
     */
    public List<StaleEntry> staleClasses() {
        List<StaleEntry> result = new ArrayList<>();
        Class<?>[] loaded = instrumentation.getAllLoadedClasses();
        for (Class<?> cls : loaded) {
            if (cls == null || cls.getName() == null || cls.isSynthetic()) {
                continue;
            }
            String name = cls.getName();
            if (isPlatformClassName(name) || cls.getClassLoader() == null) {
                continue;
            }
            byte[] diskBytes = readClassBytes(name);
            if (diskBytes == null) {
                // 不在 watch 根（生成类/外部 jar）：不判定 stale
                continue;
            }
            if (digests.isCurrent(cls, diskBytes)) {
                continue;
            }
            result.add(new StaleEntry(name, loaderName(cls.getClassLoader()),
                    "loaded bytes differ from disk/override", sha256Short(diskBytes)));
        }
        return result;
    }

    /**
     * 只读检视：类加载信息、tracked 实例数量、InitFix ledger，可选读取指定实例字段值。
     * 任何异常被隔离为结构化错误字段，不抛出。
     *
     * @param className     目标类全名
     * @param instanceIndex 可选：tracked 实例序号（从 0 起）
     * @param fieldName     可选：实例字段名（与 instanceIndex 同时指定时读取该字段值）
     */
    public Map<String, Object> inspect(String className, Integer instanceIndex, String fieldName) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (className == null || className.isBlank()) {
            result.put("error", "className is required");
            return result;
        }
        try {
            Class<?> cls = findLoadedClass(className);
            if (cls == null) {
                result.put("error", "class not loaded: " + className);
                return result;
            }
            result.put("className", cls.getName());
            result.put("simpleName", cls.getSimpleName());
            result.put("classLoader", loaderName(cls.getClassLoader()));
            result.put("modifiers", Modifier.toString(cls.getModifiers()));
            result.put("interfaces", interfaceNames(cls));
            result.put("isInterface", cls.isInterface());
            result.put("isModifiable", instrumentation.isModifiableClass(cls));
            List<Object> instances = TrackedInstances.snapshotFor(cls);
            result.put("trackedInstanceCount", instances.size());
            result.put("trackedInstances", instances.size());
            List<InitFixLedger.LedgerEntry> ledger = InitFixEngine.ledger().allEntries().stream()
                    .filter(e -> className.equals(e.owner()))
                    .toList();
            result.put("initfixLedger", ledger);
            if (instanceIndex != null && fieldName != null && !fieldName.isBlank()) {
                if (instanceIndex < 0 || instanceIndex >= instances.size()) {
                    result.put("fieldValueError", "instanceIndex out of range [0," + instances.size() + ")");
                } else {
                    Object instance = instances.get(instanceIndex);
                    Field field = findField(cls, fieldName);
                    if (field == null) {
                        result.put("fieldValueError", "field not found: " + fieldName);
                    } else {
                        try {
                            field.setAccessible(true);
                            Object value = field.get(instance);
                            result.put("fieldName", fieldName);
                            result.put("fieldType", field.getType().getName());
                            result.put("fieldValue", String.valueOf(value));
                        } catch (Throwable t) {
                            result.put("fieldValueError", "cannot read field: " + t);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            result.put("error", "inspect failed: " + t);
        }
        return result;
    }

    private Class<?> findLoadedClass(String className) {
        for (Class<?> cls : instrumentation.getAllLoadedClasses()) {
            if (cls != null && className.equals(cls.getName())) {
                return cls;
            }
        }
        return null;
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                if (field != null) {
                    return field;
                }
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            }
        }
        return null;
    }

    private static List<String> interfaceNames(Class<?> type) {
        List<String> names = new ArrayList<>();
        for (Class<?> iface : type.getInterfaces()) {
            names.add(iface.getName());
        }
        return names;
    }

    private static String loaderName(ClassLoader loader) {
        if (loader == null) {
            return "bootstrap";
        }
        String name = loader.getClass().getName();
        return name.isEmpty() ? "app" : name;
    }

    private static boolean isPlatformClassName(String name) {
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }

    private static String sha256Short(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }
}