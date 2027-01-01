package lab.watt.hotreload.core.redefine.safety;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.Opcodes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 删除成员读者分析（FR-SAFE-02/03）。
 *
 * <p>基于 pre/post 两世界对删除/签名变化成员做批次外读者扫描，输出 hits / abstractMissing /
 * dispatchShifted / retargeted / incompatibleAccess / inconclusive 分类。读取不到字节归入
 * inconclusive（按 owner 归属到受影响目标）；读者字节码解析失败则全局 fail-closed。
 * 纯新增字段/纯方法体变更不进入该分析。</p>
 *
 * <p><b>已知限制（不可读读者归属）：</b>不可读读者按其反射签名（字段/方法描述符中的类引用、父类、接口）
 * 归属到受影响目标；签名只引用 A、方法体实际引用 B 时仍只污染 A，可能漏标 B（无法读取方法体做指令级扫描）。
 * 这是为避免无差别否决无关目标而做的折中：related 为空（签名不引用任何目标）时改为全局 fail-closed，
 * 保证不静默放行；related 非空时按归属只污染实际相关目标。</p>
 */
public final class RemovedMemberReaders {

    private RemovedMemberReaders() {
    }

    /** 读者证据：readerClass + refKind + oldTarget + newTarget。 */
    public record ReaderRef(String readerClass, String refKind, String oldTarget, String newTarget) {
        @Override
        public String toString() {
            return readerClass + " [" + refKind + "] " + oldTarget + " -> " + newTarget;
        }
    }

    /** 分析结果：按目标内部名分类的读者证据。 */
    public static final class Analysis {
        private final Map<String, List<ReaderRef>> hits = new LinkedHashMap<>();
        private final Map<String, List<ReaderRef>> abstractMissing = new LinkedHashMap<>();
        private final Map<String, List<ReaderRef>> dispatchShifted = new LinkedHashMap<>();
        private final Map<String, List<ReaderRef>> retargeted = new LinkedHashMap<>();
        private final Map<String, List<ReaderRef>> incompatibleAccess = new LinkedHashMap<>();
        private final Map<String, List<ReaderRef>> inconclusive = new LinkedHashMap<>();
        private boolean globalInconclusive;
        private final Set<String> analyzedTargets;

        public Analysis(boolean globalInconclusive, Collection<String> analyzedTargets) {
            this.globalInconclusive = globalInconclusive;
            this.analyzedTargets = analyzedTargets == null ? Set.of() : Set.copyOf(analyzedTargets);
        }
        public Map<String, List<ReaderRef>> hits() {
            return hits;
        }

        public Map<String, List<ReaderRef>> abstractMissing() {
            return abstractMissing;
        }

        public Map<String, List<ReaderRef>> dispatchShifted() {
            return dispatchShifted;
        }

        public Map<String, List<ReaderRef>> retargeted() {
            return retargeted;
        }

        public Map<String, List<ReaderRef>> incompatibleAccess() {
            return incompatibleAccess;
        }

        public Map<String, List<ReaderRef>> inconclusive() {
            return inconclusive;
        }

        public boolean globalInconclusive() {
            return globalInconclusive;
        }

        public Set<String> analyzedTargets() {
            return analyzedTargets;
        }

        /** 该目标是否存在必须拒绝的危险读者（hits/abstractMissing/dispatchShifted/incompatibleAccess/inconclusive）。 */
        public boolean dangerous(String targetInternal) {
            return !hits.getOrDefault(targetInternal, List.of()).isEmpty()
                    || !abstractMissing.getOrDefault(targetInternal, List.of()).isEmpty()
                    || !dispatchShifted.getOrDefault(targetInternal, List.of()).isEmpty()
                    || !incompatibleAccess.getOrDefault(targetInternal, List.of()).isEmpty()
                    || !inconclusive.getOrDefault(targetInternal, List.of()).isEmpty()
                    || (globalInconclusive && analyzedTargets.contains(targetInternal));
        }

        /** 该目标是否被记录为 retargeted（仅记录，不拒绝）。 */
        public boolean hasRetargeted(String targetInternal) {
            return !retargeted.getOrDefault(targetInternal, List.of()).isEmpty();
        }

        /** 汇总某目标全部读者证据（用于日志/hint）。 */
        public List<ReaderRef> evidence(String targetInternal) {
            List<ReaderRef> all = new ArrayList<>();
            addAll(all, hits.get(targetInternal));
            addAll(all, abstractMissing.get(targetInternal));
            addAll(all, dispatchShifted.get(targetInternal));
            addAll(all, incompatibleAccess.get(targetInternal));
            addAll(all, inconclusive.get(targetInternal));
            return all;
        }

        private static void addAll(List<ReaderRef> sink, List<ReaderRef> src) {
            if (src != null) {
                sink.addAll(src);
            }
        }
    }

    /**
     * 执行删除成员读者分析。
     *
     * @param preWorld                    pre 类型世界（内部名 → ClassInfo）
     * @param postWorld                   post 类型世界（内部名 → ClassInfo）
     * @param targetInternalNames         待重定义目标内部名
     * @param changedMembersByTarget      目标内部名 → 删除/签名变化成员集合
     * @param batchRelatedInternalNames   本批相关（目标 + 宿主）内部名集合，扫描时排除
     * @param readBytesFn                 读取已加载类字节的回调（内部名 → 字节或 null）；可为 null
     */
    public static Analysis analyze(Map<String, ClassStructureDiff.ClassInfo> preWorld,
                                   Map<String, ClassStructureDiff.ClassInfo> postWorld,
                                   Collection<String> targetInternalNames,
                                   Map<String, Set<ClassStructureDiff.MemberRef>> changedMembersByTarget,
                                   Set<String> batchRelatedInternalNames,
                                   Function<String, byte[]> readBytesFn) {
        Analysis analysis = new Analysis(false, targetInternalNames);
        if (preWorld == null || postWorld == null || targetInternalNames == null || targetInternalNames.isEmpty()) {
            return analysis;
        }
        Set<String> batchRelated = batchRelatedInternalNames == null ? Set.of() : batchRelatedInternalNames;

        // 读取不到字节 / 解析失败的读者 → inconclusive（按 owner 归属到受影响目标）
        for (String readerInternal : preWorld.keySet()) {
            if (batchRelated.contains(readerInternal)) {
                continue;
            }
            if (isIgnorableReader(readerInternal, changedMembersByTarget.keySet())) {
                // 数组类、lambda 隐藏类、JDK/框架代理类等运行时生成物，没有可重编译源码/字节，
                // 不能作为阻止删除的应用程序读者（普通应用类仍按原逻辑 fail-closed 拦截）。
                continue;
            }
            ClassStructureDiff.ClassInfo readerInfo = preWorld.get(readerInternal);
            byte[] bytes = readerInfo == null ? null : readerInfo.bytes();
            if (bytes == null && readBytesFn != null) {
                bytes = readBytesFn.apply(readerInternal);
            }
            if (bytes == null) {
                // 读不到字节：保守 fail-closed。readerInfo 缺失或 related 为空（签名不引用目标
                // 但方法体可能引用）时，无法证明 reader 与删除成员无关，全局标记 inconclusive。
                // 仅 related 非空时按归属只污染实际相关目标。
                Set<String> related = relatedTargets(readerInfo, changedMembersByTarget.keySet());
                ReaderRef evidence = new ReaderRef(readerInternal, "UNREADABLE_BYTES", "unknown", "unknown");
                if (related.isEmpty()) {
                    // 无法证明无关 → 全局 fail-closed（所有目标标记 inconclusive）
                    for (String target : changedMembersByTarget.keySet()) {
                        analysis.inconclusive.computeIfAbsent(target, k -> new ArrayList<>()).add(evidence);
                    }
                } else {
                    // 按归属只污染实际相关目标
                    for (String target : related) {
                        analysis.inconclusive.computeIfAbsent(target, k -> new ArrayList<>()).add(evidence);
                    }
                }
                continue;
            }
            List<RemovedMemberScanner.Reference> refs = RemovedMemberScanner.scanReferences(bytes, readerInternal);
            if (refs == null) {
                // 读者字节码解析失败：全局 fail-closed
                analysis.globalInconclusive = true;
                ReaderRef evidence = new ReaderRef(readerInternal, "UNPARSEABLE_BYTES", "unknown", "unknown");
                for (String target : changedMembersByTarget.keySet()) {
                    analysis.inconclusive.computeIfAbsent(target, k -> new ArrayList<>()).add(evidence);
                }
                continue;
            }
            for (RemovedMemberScanner.Reference ref : refs) {
                classify(ref, preWorld, postWorld, changedMembersByTarget, batchRelated, readerInternal, analysis);
            }
        }

        // 接口新增抽象方法且现有实现未覆盖 → abstractMissing
        detectAbstractMissingImplementors(preWorld, postWorld, targetInternalNames, batchRelated, analysis);

        HotReloadLog.debug("[safety] removed member analysis: targets=" + targetInternalNames
                + " inconclusive=" + analysis.inconclusive().size()
                + " rejected=" + analysis.analyzedTargets().size());
        return analysis;
    }

    /** 运行时生成代理/FastClass 类名标记（只在类名以某个目标类为前缀时才视为该目标的派生物）。 */
    private static final String[] GENERATED_PROXY_MARKERS = {
            "$$SpringCGLIB$$", "$$EnhancerByCGLIB$$", "$$FastClassBySpringCGLIB$$",
            "$$FastClassByCGLIB$$", "$ByteBuddy$", "$HibernateProxy$", "$MockitoMock$"
    };

    /**
     * 是否可忽略的读者：数组类、运行时生成/隐藏类（lambda 隐藏类 {@code ...$$Lambda$N/0x...}、
     * JDK/CGLIB/ByteBuddy/Hibernate 代理与 FastClass 等，无类文件 resource 可读），
     * 以及目标类自身派生的生成子类。
     *
     * <p>这类类没有可重编译的源码/字节（或由框架在运行期生成），缺失成员只会体现在
     * 其未被调用的分支里；普通应用程序类读者仍按原逻辑 fail-closed 拦截。</p>
     */
    static boolean isIgnorableReader(String readerInternal, Collection<String> targets) {
        if (readerInternal == null || readerInternal.isEmpty() || readerInternal.charAt(0) == '[') {
            return true;
        }
        if (readerInternal.contains("/0x") || readerInternal.contains("$$Lambda")
                || readerInternal.contains("$$") || readerInternal.contains("$Proxy")
                || readerInternal.startsWith("jdk/proxy") || readerInternal.startsWith("com/sun/proxy")) {
            return true;
        }
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        for (String target : targets) {
            if (target == null || target.isEmpty()) {
                continue;
            }
            if (readerInternal.startsWith(target + "$")) {
                for (String marker : GENERATED_PROXY_MARKERS) {
                    if (readerInternal.contains(marker)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void classify(RemovedMemberScanner.Reference ref,
                                 Map<String, ClassStructureDiff.ClassInfo> preWorld,
                                 Map<String, ClassStructureDiff.ClassInfo> postWorld,
                                 Map<String, Set<ClassStructureDiff.MemberRef>> changedMembersByTarget,
                                  Set<String> batchRelated, String readerInternal, Analysis analysis) {
        if (ref.field) {
            RemovedMemberScanner.Resolution pre = RemovedMemberScanner.resolveField(preWorld, ref.owner, ref.name, ref.desc);
            RemovedMemberScanner.Resolution post = RemovedMemberScanner.resolveField(postWorld, ref.owner, ref.name, ref.desc);
            if (!pre.present()) {
                return;
            }
            String target = pre.declaring.name();
            Set<ClassStructureDiff.MemberRef> changed = changedMembersByTarget.get(target);
            ClassStructureDiff.MemberRef member = new ClassStructureDiff.MemberRef(ref.name, ref.desc, true);
            boolean memberChanged = changed != null && changed.contains(member);
            String oldTarget = target + "." + ref.name + ref.desc;
            if (!post.present()) {
                if (memberChanged) {
                    analysis.hits.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, "<deleted>"));
                }
            } else if (!post.declaring.name().equals(target)) {
                String newTarget = post.declaring.name() + "." + ref.name + ref.desc;
                if (fieldAccessIncompatible(pre.declaring, post.declaring, ref.name, ref.desc)) {
                    analysis.incompatibleAccess.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, newTarget));
                } else {
                    analysis.retargeted.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, newTarget));
                }
            } else if (memberChanged && fieldAccessIncompatible(pre.declaring, post.declaring,
                    ref.name, ref.desc)) {
                // 声明类相同但字段描述符/static 翻转 → 访问不兼容
                analysis.incompatibleAccess.computeIfAbsent(target, k -> new ArrayList<>())
                        .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, target + "." + ref.name + ref.desc));
            }
        } else {
            RemovedMemberScanner.Resolution pre = RemovedMemberScanner.resolveMethod(preWorld, ref.owner, ref.name,
                    ref.desc, ref.virtual, ref.interfaceCall);
            RemovedMemberScanner.Resolution post = RemovedMemberScanner.resolveMethod(postWorld, ref.owner,
                    ref.name, ref.desc, ref.virtual, ref.interfaceCall);
            if (!pre.present()) {
                return;
            }
            String target = pre.declaring.name();
            if (!changedMembersByTarget.containsKey(target) ) {
                return;
            }
            Set<ClassStructureDiff.MemberRef> changed = changedMembersByTarget.get(target);
            ClassStructureDiff.MemberRef member = new ClassStructureDiff.MemberRef(ref.name, ref.desc, false);
            if (!changed.contains(member)) {
                return;
            }
            String oldTarget = target + "." + ref.name + ref.desc;
            if (!post.present()) {
                boolean abstractMissing = isAbstractMethod(pre.declaring, ref.name, ref.desc)
                        || pre.declaring.isInterface();
                if (abstractMissing) {
                    analysis.abstractMissing.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, "<missing>"));
                } else {
                    analysis.hits.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, "<deleted>"));
                }
            } else if (!post.declaring.name().equals(target)) {
                String newTarget = post.declaring.name() + "." + ref.name + ref.desc;
                if (ref.virtual) {
                    analysis.dispatchShifted.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, newTarget));
                } else {
                    analysis.hits.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, newTarget));
                }
            } else {
                // 声明类相同但签名/static 翻转 → 访问不兼容
                analysis.incompatibleAccess.computeIfAbsent(target, k -> new ArrayList<>())
                        .add(new ReaderRef(readerInternal, ref.refKind, oldTarget, target + "." + ref.name + ref.desc));
            }
        }
    }

    private static boolean fieldAccessIncompatible(ClassStructureDiff.ClassInfo preDeclaring,
                                                   ClassStructureDiff.ClassInfo postDeclaring,
                                                   String name, String desc) {
        ClassStructureDiff.FieldInfo preField = findField(preDeclaring, name, desc);
        ClassStructureDiff.FieldInfo postField = findField(postDeclaring, name, desc);
        if (preField == null || postField == null) {
            return false;
        }
        return preField.isStatic() != postField.isStatic();
    }

    private static ClassStructureDiff.FieldInfo findField(ClassStructureDiff.ClassInfo info, String name, String desc) {
        if (info == null) {
            return null;
        }
        for (ClassStructureDiff.FieldInfo field : info.fields()) {
            if (field.name().equals(name) && field.descriptor().equals(desc)) {
                return field;
            }
        }
        return null;
    }

    private static boolean isAbstractMethod(ClassStructureDiff.ClassInfo declaring, String name, String desc) {
        if (declaring == null) {
            return false;
        }
        for (ClassStructureDiff.MethodInfo method : declaring.methods()) {
            if (method.name().equals(name) && method.descriptor().equals(desc)) {
                return (method.access() & Opcodes.ACC_ABSTRACT) != 0;
            }
        }
        return false;
    }

    /**
     * 接口新增抽象方法且现有实现未覆盖 → abstractMissing。
     */
    private static void detectAbstractMissingImplementors(Map<String, ClassStructureDiff.ClassInfo> preWorld,
                                                         Map<String, ClassStructureDiff.ClassInfo> postWorld,
                                                         Collection<String> targetInternalNames,
                                                         Set<String> batchRelated, Analysis analysis) {
        for (String target : targetInternalNames) {
            ClassStructureDiff.ClassInfo postInfo = postWorld.get(target);
            ClassStructureDiff.ClassInfo preInfo = preWorld.get(target);
            if (postInfo == null || !postInfo.isInterface() || preInfo == null) {
                continue;
            }
            // 接口新增抽象方法（post 有、pre 无）：现有实现类未覆盖 → abstractMissing
            for (ClassStructureDiff.MethodInfo method : postInfo.methods()) {
                if ((method.access() & Opcodes.ACC_ABSTRACT) == 0 || method.name().equals("<init>")
                        || method.name().equals("<clinit>")) {
                    continue;
                }
                if (declaresMethod(preWorld, target, method.name(), method.descriptor())) {
                    continue;
                }
                for (Map.Entry<String, ClassStructureDiff.ClassInfo> readerEntry : preWorld.entrySet()) {
                    String readerInternal = readerEntry.getKey();
                    if (batchRelated.contains(readerInternal) || readerInternal.equals(target)) {
                        continue;
                    }
                    ClassStructureDiff.ClassInfo reader = readerEntry.getValue();
                    if (reader == null || !implementsInterface(preWorld, readerInternal, target)) {
                        continue;
                    }
                    if (!declaresMethod(preWorld, readerInternal, method.name(), method.descriptor())) {
                        analysis.abstractMissing.computeIfAbsent(target, k -> new ArrayList<>())
                                .add(new ReaderRef(readerInternal, "IMPLEMENTS_MISSING",
                                        target + "." + method.name() + method.descriptor(), "<not-implemented>"));
                    }
                }
            }
        }
    }

    /** 字段解析（JVMS 5.4.3.2）辅助：判断 cls 是否实现 interfaceInternal。 */
    private static boolean implementsInterface(Map<String, ClassStructureDiff.ClassInfo> world,
                                              String clsInternal, String interfaceInternal) {
        Set<String> visited = new HashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(clsInternal);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (current == null || !visited.add(current)) {
                continue;
            }
            if (current.equals(interfaceInternal)) {
                return true;
            }
            ClassStructureDiff.ClassInfo info = world.get(current);
            if (info == null) {
                continue;
            }
            queue.addAll(info.interfaces());
            if (info.superName() != null) {
                queue.add(0, info.superName());
            }
        }
        return false;
    }

    private static boolean declaresMethod(Map<String, ClassStructureDiff.ClassInfo> world,
                                          String clsInternal, String name, String desc) {
        Set<String> visited = new HashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(clsInternal);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (current == null || !visited.add(current)) {
                continue;
            }
            ClassStructureDiff.ClassInfo info = world.get(current);
            if (info == null) {
                continue;
            }
            for (ClassStructureDiff.MethodInfo method : info.methods()) {
                if (method.name().equals(name) && method.descriptor().equals(desc)) {
                    return true;
                }
            }
            if (info.superName() != null) {
                queue.add(0, info.superName());
            }
            for (String itf : info.interfaces()) {
                if (visited.add(itf)) {
                    queue.add(0, itf);
                }
            }
        }
        return false;
    }

    /**
     * 按 reader 的反射结构（字段/方法描述符中的类引用、父类、接口）归属到实际引用的受影响目标。
     *
     * <p>读者字节不可读时无法做指令级扫描，但 reader 的方法/字段签名仍可能引用目标类型。
     * 仅把 inconclusive 归属到被引用的目标，避免无差别否决明显无关的目标。
     * readerInfo 为 null（无法归属）时返回空集，由调用方走全局 fail-closed。</p>
     */
    private static Set<String> relatedTargets(ClassStructureDiff.ClassInfo readerInfo, Set<String> targetInternals) {
        if (readerInfo == null || targetInternals == null || targetInternals.isEmpty()) {
            return Set.of();
        }
        Set<String> related = new LinkedHashSet<>();
        String superName = readerInfo.superName();
        if (superName != null && targetInternals.contains(superName)) {
            related.add(superName);
        }
        for (String itf : readerInfo.interfaces()) {
            if (targetInternals.contains(itf)) {
                related.add(itf);
            }
        }
        for (ClassStructureDiff.FieldInfo field : readerInfo.fields()) {
            collectClassRefs(field.descriptor(), targetInternals, related);
        }
        for (ClassStructureDiff.MethodInfo method : readerInfo.methods()) {
            collectClassRefs(method.descriptor(), targetInternals, related);
        }
        return related;
    }

    /** 从描述符中检测对目标内部名的类引用（形如 {@code Lcom/example/Target;}）。 */
    private static void collectClassRefs(String descriptor, Set<String> targetInternals, Set<String> sink) {
        if (descriptor == null) {
            return;
        }
        for (String target : targetInternals) {
            if (descriptor.contains("L" + target + ";")) {
                sink.add(target);
            }
        }
    }

    /** 把内部名转成点分名（日志友好）。 */
    static String dotted(String internalName) {
        return internalName == null ? null : internalName.replace('/', '.');
    }
}



