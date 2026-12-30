package lab.watt.hotreload.core.redefine;

import java.util.List;

/**
 * 一轮重定义的结果。
 *
 * <p>{@code outcomes} 为可选的逐类结果条目（applied / skipped / rejected + 原因/重启提示），
 * 旧调用方的 4 参构造仍可用，此时 {@code outcomes} 为空，由上层（如 ReloadCoordinator）从其它列表派生。</p>
 */
public record RedefinitionResult(List<Class<?>> redefined, List<String> skipped, List<String> failed,
                                 List<String> failureHints, List<Outcome> outcomes) {

    /** 重定义成功。 */
    public static final String OUTCOME_APPLIED = "applied";
    /** 未应用（字节码未变、未加载、无法迁移等）。 */
    public static final String OUTCOME_SKIPPED = "skipped";
    /** 重定义被拒绝/失败。 */
    public static final String OUTCOME_REJECTED = "rejected";

    public RedefinitionResult {
        outcomes = outcomes == null ? List.of() : outcomes;
    }

    /**
     * 兼容现有调用方的 4 参构造：outcomes 默认空。
     */
    public RedefinitionResult(List<Class<?>> redefined, List<String> skipped, List<String> failed,
                              List<String> failureHints) {
        this(redefined, skipped, failed, failureHints, List.of());
    }

    /**
     * 单个类的重载结果条目；{@link #toString()} 输出 {@code className|status|reason} 形式。
     */
    public record Outcome(String className, String status, String reason) {
        @Override
        public String toString() {
            return className + "|" + status + "|" + (reason == null ? "" : reason);
        }
    }
}
