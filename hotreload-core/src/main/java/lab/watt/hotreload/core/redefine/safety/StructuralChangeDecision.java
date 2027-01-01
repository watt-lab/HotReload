package lab.watt.hotreload.core.redefine.safety;

import java.util.List;

/**
 * 安全门对单个类的判定结果（FR-SAFE-07）。
 *
 * <p>{@link #allowed()} 为最终结论；{@link #code()} 为稳定判决码；{@link #reason()} 为可读原因；
 * {@link #readerEvidence()} 为删除成员分析中发现的读者证据；{@link #restartHint()} 含“重启”可操作建议。</p>
 */
public final class StructuralChangeDecision {

    private final boolean allowed;
    private final SafetyCode code;
    private final String reason;
    private final List<RemovedMemberReaders.ReaderRef> readerEvidence;
    private final String restartHint;

    private StructuralChangeDecision(boolean allowed, SafetyCode code, String reason,
                                    List<RemovedMemberReaders.ReaderRef> readerEvidence, String restartHint) {
        this.allowed = allowed;
        this.code = code;
        this.reason = reason;
        this.readerEvidence = readerEvidence == null ? List.of() : List.copyOf(readerEvidence);
        this.restartHint = restartHint;
    }

    public static StructuralChangeDecision allow(SafetyCode code, String reason) {
        return new StructuralChangeDecision(true, code, reason, List.of(), null);
    }

    public static StructuralChangeDecision reject(SafetyCode code, String reason,
                                          List<RemovedMemberReaders.ReaderRef> readerEvidence) {
        return new StructuralChangeDecision(false, code, reason, readerEvidence,
                reason + "，已跳过该类的重定义，请重启应用");
    }

    public static StructuralChangeDecision reject(SafetyCode code, String reason) {
        return reject(code, reason, List.of());
    }

    public boolean allowed() {
        return allowed;
    }

    public SafetyCode code() {
        return code;
    }

    public String reason() {
        return reason;
    }

    public List<RemovedMemberReaders.ReaderRef> readerEvidence() {
        return readerEvidence;
    }

    public String restartHint() {
        return restartHint;
    }

    /**
     * 兼容旧 {@code Decision.hint()}：拒绝时返回带“重启”的完整提示，放行时为 null。
     */
    public String hint() {
        return restartHint;
    }

    @Override
    public String toString() {
        return "StructuralChangeDecision{allowed=" + allowed + ", code=" + code
                + ", reason=" + reason + ", readerEvidence=" + readerEvidence.size() + "}";
    }
}
