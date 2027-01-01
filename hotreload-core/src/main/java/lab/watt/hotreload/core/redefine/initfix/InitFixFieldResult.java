package lab.watt.hotreload.core.redefine.initfix;

import java.util.Set;

/**
 * 单个候选字段的分析结果（InitFix v2）。
 *
 * @param name       字段名
 * @param descriptor 字段描述符
 * @param status     判决状态
 * @param reason     人类可读原因（拒绝/跳过原因；放行可为 null）
 * @param slice      提取成功的切片（{@link Status#PATCHED} 时非空）
 * @param dependencies 运行时实例字段依赖（{@link Status#PATCHED} 时非空）
 * @param perInstance 是否逐实例求值
 */
public record InitFixFieldResult(String name, String descriptor, Status status, String reason,
                          InitFixSlice slice, Set<String> dependencies, boolean perInstance) {

    public enum Status {
        /** T0 零值等价：无需补丁，零开销放行。 */
        NOTHING_TO_PATCH,
        /** 分析通过，生成补丁并按拓扑序条件写。 */
        PATCHED,
        /** 切片/效应/共识/遮蔽等静态分析拒绝。 */
        ANALYSIS_REJECTED,
        /** 依赖被拒/成环而连带跳过。 */
        DEPENDENCY_SKIPPED,
        /** 遮蔽祖先同名字段（第一阶段默认拒绝）。 */
        SHADOWED_FIELD
    }

    public boolean isPatched() {
        return status == Status.PATCHED;
    }
}
