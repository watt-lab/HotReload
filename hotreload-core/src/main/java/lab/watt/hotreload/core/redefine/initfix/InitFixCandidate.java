package lab.watt.hotreload.core.redefine.initfix;

/**
 * InitFix 候选字段（本轮新增实例字段 ∪ 台账未决字段）。
 *
 * @param name       字段名
 * @param descriptor 字段描述符
 * @param access     字段访问标志（ASM）
 * @param fromLedger 是否来自台账未决（重试）字段
 * @param shadowedAncestor 是否遮蔽祖先同名字段（不适用 T0，第一阶段直接拒绝）
 */
record InitFixCandidate(String name, String descriptor, int access, boolean fromLedger,
                        boolean shadowedAncestor) {
}
