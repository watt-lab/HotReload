package lab.watt.hotreload.core.redefine.offset;

/**
 * 偏移/布局安全门开关（WS-D / Phase 2，T303/T304）。
 *
 * <p>默认关闭（{@code false}）：父类实例字段变化仍走安全门 Phase 1 保守拒绝
 * （{@code SUPERCLASS_FIELD_DRIFT}），保证既有行为/测试不破坏。</p>
 *
 * <p>开启后：父类实例字段变化改由 {@link SuperclassDriftGate} 做基于偏移绑定索引与布局预测的
 * 精确判决（无持有者放行 / 命中拒绝 / 预测失败 fail-closed）。</p>
 *
 * <p>可由系统属性 {@code hotreload.offsetgate.enabled=true} 启用，或由测试通过
 * {@link #setEnabled(boolean)} 临时启用。</p>
 */
public final class OffsetGateConfig {

    private static volatile boolean enabled =
            Boolean.parseBoolean(System.getProperty("hotreload.offsetgate.enabled", "false"));

    private OffsetGateConfig() {
    }

    /** 是否启用偏移/布局安全门（Phase 2）。 */
    public static boolean isEnabled() {
        return enabled;
    }

    /** 启用/禁用偏移/布局安全门（主要供测试使用）。 */
    public static void setEnabled(boolean value) {
        enabled = value;
    }
}
