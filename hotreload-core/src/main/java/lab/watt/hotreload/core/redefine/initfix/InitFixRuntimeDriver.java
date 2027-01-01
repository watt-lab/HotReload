package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.NativeHeapScanner;
import lab.watt.hotreload.core.redefine.TrackedInstances;
import lab.watt.hotreload.core.redefine.UnsafeAccess;
import org.objectweb.asm.tree.ClassNode;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行时驱动（FR-INIT-08/09）：重定义成功后枚举 tracked 实例（含子类），逐字段按拓扑序
 * 调用补丁，条件写（仅当当前值为类型默认零值/位模式 0 时写，浮点按位），单实例/单字段异常隔离，
 * 每字段每轮 8 次失败配额，LinkageError 熔断（BootstrapMethodError 非 LinkageError cause
 * 可隔离），失败不拖垮其他字段。
 *
 * <p>实例枚举走 {@link NativeHeapScanner#current()}：默认（无 {@code -Dhotreload.native.scan=true}）
 * 自动回退 {@link TrackedInstances#snapshotFor(Class)}；native 不可用时同样自动回退并记录一次日志，
 * 不会导致无 native 环境启动失败（WS-E / Phase 5）。</p>
 */
public final class InitFixRuntimeDriver {

    /** 单字段执行统计。 */
    public record FieldOutcome(String field, int written, int skipped, int failed, String reason) {
    }

    /** 应用摘要：per-field written/skipped/failed + 整体降级标记。 */
    public record ApplySummary(List<FieldOutcome> outcomes, boolean degradedUnsafe) {
    }

    /** 每字段每轮失败配额。 */
    static final int FAILURE_BUDGET = 8;

    private InitFixRuntimeDriver() {
    }

    /**
     * 对目标类的存量 tracked 实例逐字段条件写；成功/T0/字段消失出账，失败入台账。
     */
    static ApplySummary apply(InitFixPlan plan, Class<?> targetClass) {
        List<FieldOutcome> outcomes = new ArrayList<>();
        boolean degradedUnsafe = false;
        // WS-E / Phase 5：可选原生 JVMTI 全堆扫描；默认/不可用自动回退 TrackedInstances.snapshotFor
        List<Object> instances = new ArrayList<>(NativeHeapScanner.current().instancesOf(targetClass));
        for (String fieldName : plan.executionOrder()) {
            InitFixFieldResult result = plan.results().get(fieldName);
            if (result == null || result.slice() == null) {
                continue;
            }
            FieldOutcome outcome = applyField(plan, targetClass, result, instances);
            outcomes.add(outcome);
            if (outcome.failed() > 0) {
                InitFixLedgerHolder.ledger().recordFailure(targetClass, fieldName,
                        InitFixLedger.ReasonCode.RUNTIME_EXCEPTION, outcome.reason());
            } else {
                InitFixLedgerHolder.ledger().clear(targetClass, fieldName);
            }
        }
        logSummary(targetClass.getName(), outcomes);
        return new ApplySummary(List.copyOf(outcomes), degradedUnsafe);
    }

    private static FieldOutcome applyField(InitFixPlan plan, Class<?> targetClass,
                                            InitFixFieldResult result, List<Object> instances) {
        String fieldName = result.name();
        String descriptor = result.descriptor();
        InitFixPatchEmitter.EmitterResult emission =
                InitFixPatchEmitter.prepare(targetClass, result.slice(), fieldName, descriptor,
                        plan.hostNode());
        int written = 0;
        int skipped = 0;
        int failed = 0;
        String firstFailure = null;
        boolean circuitBroken = false;
        Object cachedValue = null;
        boolean valueCached = false;
        if (!emission.ok()) {
            // 隐藏类不可用时的降级：常量切片可直接用分析期求值出的常量值写回
            Object constant = result.slice().constantValue();
            if (constant == null) {
                return new FieldOutcome(fieldName, 0, 0, instances.size(),
                        "hidden class unavailable: " + emission.failure());
            }
            for (Object instance : instances) {
                if (instance == null || circuitBroken) {
                    continue;
                }
                try {
                    if (writeIfDefault(targetClass, instance, fieldName, descriptor, constant)) {
                        written++;
                    } else {
                        skipped++;
                    }
                } catch (Throwable t) {
                    failed++;
                    if (firstFailure == null) {
                        firstFailure = describe(t);
                    }
                }
            }
            return new FieldOutcome(fieldName, written, skipped, failed, firstFailure);
        }
        InitFixPatchEmitter.PatchHandle handle = emission.handle();
        for (Object instance : instances) {
            if (instance == null) {
                continue;
            }
            if (circuitBroken) {
                break;
            }
            try {
                Object value;
                if (result.perInstance()) {
                    value = handle.method().invoke(null, instance);
                } else {
                    if (!valueCached) {
                        cachedValue = handle.method().invoke(null, instances.get(0));
                        valueCached = true;
                    }
                    value = cachedValue;
                }
                if (writeIfDefault(targetClass, instance, fieldName, descriptor, value)) {
                    written++;
                } else {
                    skipped++;
                }
            } catch (Throwable t) {
                failed++;
                if (firstFailure == null) {
                    firstFailure = describe(t);
                }
                // 5d：Method.invoke 会把 LinkageError 包成 InvocationTargetException，需解包后再判定熔断
                Throwable cause = t;
                if (t instanceof InvocationTargetException ite && ite.getCause() != null) {
                    cause = ite.getCause();
                }
                if (cause instanceof LinkageError) {
                    // LinkageError 直接熔断该字段
                    circuitBroken = true;
                    InitFixLedgerHolder.ledger().recordFailure(targetClass, fieldName,
                            InitFixLedger.ReasonCode.RUNTIME_EXCEPTION,
                            "LinkageError circuit break: " + describe(cause));
                } else if (cause instanceof BootstrapMethodError bootstrap
                        && bootstrap.getCause() instanceof LinkageError) {
                    // BootstrapMethodError 的 cause 是 LinkageError：同样熔断
                    circuitBroken = true;
                    InitFixLedgerHolder.ledger().recordFailure(targetClass, fieldName,
                            InitFixLedger.ReasonCode.RUNTIME_EXCEPTION,
                            "LinkageError circuit break: " + describe(cause));
                } else if (failed >= FAILURE_BUDGET) {
                    // 达到配额停止该字段剩余实例
                    circuitBroken = true;
                }
            }
        }
        String reason = failed > 0 ? firstFailure : null;
        return new FieldOutcome(fieldName, written, skipped, failed, reason);
    }

    /**
     * 条件写：仅当当前值为类型默认零值/位模式 0 时写；浮点按位比较；引用 null。
     * 并发竞争读到的非零值视为 SKIPPED（不算失败）。
     *
     * <p>Unsafe 可用时走 CAS（expected=当前默认零值），CAS 失败视为并发竞争 SKIPPED；
     * Unsafe 不可用时回退反射写入。异常向上抛出由调用方计为 failed（不吞成 skipped）。</p>
     */
    private static boolean writeIfDefault(Class<?> targetClass, Object instance,
                                           String fieldName, String descriptor, Object value) {
        Field field = findField(targetClass, fieldName);
        if (field == null) {
            return false;
        }
        try {
            field.setAccessible(true);
            Object current = field.get(instance);
            if (!isDefaultValue(current, descriptor)) {
                return false; // 已有非零/运行期修改值：跳过，不算失败
            }
            if (UnsafeAccess.isAvailable()) {
                // 5a：CAS 写入（expected=当前默认零值），避免并发覆盖其他线程刚写入的值
                if (UnsafeAccess.compareAndSwapInstance(instance, field, current, value)) {
                    return true;
                }
                return false; // CAS 失败：并发竞争，视为 SKIPPED，不算失败
            }
            field.setAccessible(true);
            field.set(instance, value);
            return true;
        } catch (Throwable t) {
            // 5b：异常不吞成 skipped，抛出让调用方计为 failed 并入台账
            throw new RuntimeException("conditional write failed for " + targetClass.getName()
                    + "." + fieldName, t);
        }
    }

    private static Field findField(Class<?> targetClass, String fieldName) {
        for (Class<?> type = targetClass; type != null; type = type.getSuperclass()) {
            try {
                return type.getDeclaredField(fieldName);
            } catch (NoSuchFieldException ignored) {
                // 继续向祖先查找
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 按描述符判定当前值是否为类型默认零值（浮点按位，排除 -0.0/NaN）。 */
    public static boolean isDefaultValue(Object current, String descriptor) {
        if (current == null) {
            return true;
        }
        switch (descriptor) {
            case "I", "B", "S" -> {
                return ((Number) current).intValue() == 0;
            }
            case "C" -> {
                // 5c：反射读 char 字段返回 Character（非 Number），须单独判断，避免 ClassCastException 被吞成 skipped
                return current instanceof Character c && c.charValue() == '\0';
            }
            case "Z" -> {
                return Boolean.FALSE.equals(current);
            }
            case "J" -> {
                return ((Number) current).longValue() == 0L;
            }
            case "F" -> {
                float v = ((Number) current).floatValue();
                return Float.floatToRawIntBits(v) == 0;
            }
            case "D" -> {
                double v = ((Number) current).doubleValue();
                return Double.doubleToRawLongBits(v) == 0L;
            }
            default -> {
                return false;
            }
        }
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        String text = message == null ? t.getClass().getSimpleName() : message;
        text = text.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 160 ? text.substring(0, 160) + "..." : text;
    }

    private static void logSummary(String className, List<FieldOutcome> outcomes) {
        if (outcomes.isEmpty()) {
            return;
        }
        StringBuilder line = new StringBuilder("[INITFIX] ").append(className).append(": ");
        int totalWritten = 0;
        int totalSkipped = 0;
        int totalFailed = 0;
        for (FieldOutcome outcome : outcomes) {
            line.append(outcome.field()).append(" written=").append(outcome.written())
                    .append(" skipped=").append(outcome.skipped())
                    .append(" failed=").append(outcome.failed()).append("; ");
            totalWritten += outcome.written();
            totalSkipped += outcome.skipped();
            totalFailed += outcome.failed();
        }
        line.append("total written=").append(totalWritten)
                .append(" skipped=").append(totalSkipped)
                .append(" failed=").append(totalFailed);
        if (totalFailed > 0) {
            HotReloadLog.warn(line.toString());
        } else {
            HotReloadLog.info(line.toString());
        }
    }
}
