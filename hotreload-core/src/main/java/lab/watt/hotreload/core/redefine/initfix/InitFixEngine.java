package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * InitFix v2 引擎门面（FR-INIT-01~12 纯 Java 第一阶段）。
 *
 * <p>分析全部为纯字节码/ASM + 已加载类反射元数据，<b>禁止在分析阶段 Class.forName 任意类</b>
 * （避免类加载副作用）；运行时才反射目标类（它已加载）。</p>
 */
public final class InitFixEngine {

    private InitFixEngine() {
    }

    /**
     * 分析：候选集（新增非静态非合成实例字段 ∪ 台账未决）→ T0 → 切片/效应/共识 → 依赖闭包
     * → 拓扑序，产出 per-field 计划。
     *
     * @param className     目标类反射名
     * @param oldClass      已加载旧类（祖先字段/不可变证明用）
     * @param oldFieldKeys  旧实例字段 key 集合（{@code name:descriptor}）
     * @param finalNewBytes 最终新字节（未插桩原始字节）
     * @param loader        类加载器（Nest 成员字节读取）
     */
    public static InitFixPlan analyze(String className, Class<?> oldClass, Set<String> oldFieldKeys,
                                       byte[] finalNewBytes, ClassLoader loader) {
        Map<String, InitFixFieldResult> results = new LinkedHashMap<>();
        if (finalNewBytes == null || oldClass == null) {
            return new InitFixPlan(className, null, results, List.of());
        }
        ClassNode hostNode = parseClassNode(finalNewBytes);
        if (hostNode == null) {
            return new InitFixPlan(className, null, results, List.of());
        }
        loader = loader != null ? loader : oldClass.getClassLoader();

        // 1) 候选集：新增非静态非合成实例字段 + 台账未决
        Set<String> newFieldNames = new LinkedHashSet<>();
        Set<String> currentFieldNames = new LinkedHashSet<>();
        Set<String> currentFieldKeys = new LinkedHashSet<>();
        if (hostNode.fields != null) {
            for (org.objectweb.asm.tree.FieldNode field : hostNode.fields) {
                if ((field.access & Opcodes.ACC_STATIC) != 0
                        || (field.access & Opcodes.ACC_SYNTHETIC) != 0) {
                    continue;
                }
                currentFieldKeys.add(fieldKey(field.name, field.desc));
                currentFieldNames.add(field.name);
                if (oldFieldKeys == null || !oldFieldKeys.contains(fieldKey(field.name, field.desc))) {
                    newFieldNames.add(field.name);
                }
            }
        }
        // 问题4：传当前类全部实例字段名（含旧字段），否则上次失败字段因已非新增被过滤掉、永不重试
        Set<String> pending = InitFixLedgerHolder.ledger().pendingFor(oldClass, currentFieldNames);
        newFieldNames.addAll(pending);

        // 2) per-field 判决
        Map<String, InitFixSlice> slices = new LinkedHashMap<>();
        for (String fieldName : newFieldNames) {
            org.objectweb.asm.tree.FieldNode fieldNode = findField(hostNode, fieldName);
            if (fieldNode == null) {
                continue;
            }
            String descriptor = fieldNode.desc;
            if (InitFixZeroFilter.shadowsAncestorField(oldClass, fieldName)) {
                results.put(fieldName, new InitFixFieldResult(fieldName, descriptor,
                        InitFixFieldResult.Status.SHADOWED_FIELD,
                        "shadows ancestor field", null, Set.of(), false));
                InitFixLedgerHolder.ledger().recordFailure(oldClass, fieldName,
                        InitFixLedger.ReasonCode.ANALYSIS_REJECTED, "shadows ancestor field");
                continue;
            }
            Object constantValue = InitFixZeroFilter.constantValueOf(finalNewBytes,
                    fieldName, descriptor);
            boolean hasWrite = InitFixZeroFilter.hasRootConstructorWrite(finalNewBytes,
                    fieldName, descriptor);
            boolean t0;
            if (constantValue != null) {
                // ConstantValue 属性：按位零值判定（排除 -0.0/NaN）
                t0 = isBitZeroConstant(constantValue, descriptor);
            } else {
                // 无 ConstantValue：未在根构造器写入 → 默认零值
                t0 = !hasWrite;
            }
            if (t0) {
                results.put(fieldName, new InitFixFieldResult(fieldName, descriptor,
                        InitFixFieldResult.Status.NOTHING_TO_PATCH, null, null, Set.of(), false));
                continue;
            }
            InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                    hostNode, fieldName, descriptor, oldClass, loader);
            if (!analysis.ok()) {
                String reason = analysis.reason();
                results.put(fieldName, new InitFixFieldResult(fieldName, descriptor,
                        InitFixFieldResult.Status.ANALYSIS_REJECTED, reason, null, Set.of(), false));
                InitFixLedgerHolder.ledger().recordFailure(oldClass, fieldName,
                        InitFixLedger.ReasonCode.ANALYSIS_REJECTED, reason);
                continue;
            }
            if (analysis.slice() == null) {
                // 从未写入 → 默认零值，T0
                results.put(fieldName, new InitFixFieldResult(fieldName, descriptor,
                        InitFixFieldResult.Status.NOTHING_TO_PATCH, null, null, Set.of(), false));
                continue;
            }
            if (analysis.slice().constantValue() != null
                    && isBitZeroConstant(analysis.slice().constantValue(), descriptor)) {
                // 切片可静态求值且按位零值 → T0
                results.put(fieldName, new InitFixFieldResult(fieldName, descriptor,
                        InitFixFieldResult.Status.NOTHING_TO_PATCH, null, null, Set.of(), false));
                continue;
            }
            slices.put(fieldName, analysis.slice());
        }

        // 3) 依赖闭包与成环
        InitFixDependencyGraph.Input input = new InitFixDependencyGraph.Input(slices, Set.of());
        InitFixDependencyGraph.Output output = InitFixDependencyGraph.resolve(input, results);
        for (Map.Entry<String, InitFixFieldResult.Status> entry : output.status().entrySet()) {
            String fieldName = entry.getKey();
            InitFixFieldResult.Status status = entry.getValue();
            if (status == InitFixFieldResult.Status.DEPENDENCY_SKIPPED
                    && results.get(fieldName) == null) {
                results.put(fieldName, new InitFixFieldResult(fieldName,
                        fieldNodeOf(hostNode, fieldName).desc,
                        InitFixFieldResult.Status.DEPENDENCY_SKIPPED,
                        output.reason().get(fieldName), null, Set.of(), false));
                InitFixLedgerHolder.ledger().recordFailure(oldClass, fieldName,
                        InitFixLedger.ReasonCode.DEPENDENCY_SKIPPED,
                        output.reason().get(fieldName));
            } else if (status == InitFixFieldResult.Status.PATCHED
                    && results.get(fieldName) == null) {
                InitFixSlice slice = slices.get(fieldName);
                results.put(fieldName, new InitFixFieldResult(fieldName,
                        fieldNodeOf(hostNode, fieldName).desc,
                        InitFixFieldResult.Status.PATCHED, null, slice, slice.dependencies(),
                        slice.perInstance()));
            }
        }

        return new InitFixPlan(className, hostNode, results, output.executionOrder());
    }

    /**
     * 应用：对目标类存量 tracked 实例（含子类）逐字段条件写。
     */
    public static InitFixRuntimeDriver.ApplySummary apply(InitFixPlan plan, Class<?> targetClass) {
        return InitFixRuntimeDriver.apply(plan, targetClass);
    }

    /** 是否触发两阶段（存在有效新增实例字段补丁）。 */
    public static boolean hasInstanceFieldWork(InitFixPlan plan) {
        return plan != null && plan.hasInstanceFieldWork();
    }

    /** 台账（测试注入/观测）。 */
    public static InitFixLedger ledger() {
        return InitFixLedgerHolder.ledger();
    }

    private static boolean isBitZeroConstant(Object value, String descriptor) {
        return InitFixZeroFilter.isBitZero(value, descriptor);
    }

    private static String fieldKey(String name, String descriptor) {
        return name + ":" + descriptor;
    }

    private static org.objectweb.asm.tree.FieldNode findField(ClassNode hostNode, String name) {
        if (hostNode.fields == null) {
            return null;
        }
        for (org.objectweb.asm.tree.FieldNode field : hostNode.fields) {
            if (field.name.equals(name)) {
                return field;
            }
        }
        return null;
    }

    private static org.objectweb.asm.tree.FieldNode fieldNodeOf(ClassNode hostNode, String name) {
        org.objectweb.asm.tree.FieldNode field = findField(hostNode, name);
        return field != null ? field : new org.objectweb.asm.tree.FieldNode(0, name, "I", null, null);
    }

    private static ClassNode parseClassNode(byte[] bytes) {
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode node = new ClassNode();
            reader.accept(node, ClassReader.SKIP_DEBUG);
            return node;
        } catch (Throwable t) {
            HotReloadLog.debug("[initfix] cannot parse new bytes: " + t);
            return null;
        }
    }
}
