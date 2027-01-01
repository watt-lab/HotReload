package lab.watt.hotreload.core.redefine.safety;

/**
 * 安全门 v2 的稳定判决码（FR-SAFE-07）。
 *
 * <p>枚举名即稳定字符串码，写入日志 / outcomes / hint；新增码只能追加，不得改名或复用旧码。</p>
 */
public enum SafetyCode {
    /** 新增实例字段：放行给 InitFix。 */
    ADDED_INSTANCE_FIELDS_ALLOWED,
    /** 新增静态字段：放行给 StaticFieldRefresher。 */
    ADDED_STATIC_FIELDS_ALLOWED,
    /** 新增方法：放行。 */
    ADDED_METHODS_ALLOWED,
    /** 字段描述符（类型）变化：拒绝。 */
    FIELD_TYPE_CHANGED,
    /** static/instance 翻转：拒绝。 */
    FIELD_STATIC_FLIP,
    /** 删除/签名变化成员存在批次外读者：拒绝（hits）。 */
    DELETED_MEMBER_READERS,
    /** 抽象方法缺失/实现类受影响：拒绝。 */
    DELETED_MEMBER_ABSTRACT_MISSING,
    /** 虚分派改变：拒绝。 */
    DELETED_MEMBER_DISPATCH_SHIFTED,
    /** static/private/访问控制翻转等不兼容：拒绝。 */
    DELETED_MEMBER_INCOMPATIBLE_ACCESS,
    /** 无法判定（字节缺失/解析失败）：fail-closed 拒绝。 */
    DELETED_MEMBER_INCONCLUSIVE,
    /** 枚举常量重排/前插/删除已有常量：拒绝。 */
    ENUM_ORDER_CHANGED,
    /** 枚举尾部追加常量：放行给 EnumConstantRefresher。 */
    ENUM_TAIL_APPEND_ALLOWED,
    /** Record 组件变化：拒绝。 */
    RECORD_COMPONENT_CHANGED,
    /** 局部类编号漂移风险：拒绝（宿主族）。 */
    LOCAL_CLASS_DRIFT,
    /** 匿名/合成类 schema 变化：拒绝。 */
    ANONYMOUS_SYNTHETIC_SCHEMA_CHANGED,
    /** Phase 1：父类实例字段变化且存在已加载子类：拒绝。 */
    SUPERCLASS_FIELD_DRIFT,
    /** Phase 2：VarHandle/FieldUpdater/Unsafe 偏移持有者命中漂移：拒绝。 */
    OFFSET_BINDING_DRIFT,
    /** Phase 2：删除字段旧偏移被缓存：拒绝。 */
    DELETED_FIELD_OFFSET_CONFLICT,
    /** 入口字节合法性校验失败：拒绝。 */
    REDEFINE_BYTES_INVALID,
}
