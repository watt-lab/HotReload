package lab.watt.hotreload.core.redefine.initfix;

import org.objectweb.asm.tree.ClassNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次重定义的 InitFix 分析计划：per-field 判决 + 拓扑执行序。
 *
 * @param className 目标类名（反射名）
 * @param hostNode  新字节 ClassNode（补丁发射用，运行时对象）
 * @param results   字段名 → 分析结果（保持声明顺序）
 * @param executionOrder {@link InitFixFieldResult.Status#PATCHED} 字段的拓扑执行序（依赖先执行）
 */
public record InitFixPlan(String className, ClassNode hostNode, Map<String, InitFixFieldResult> results,
                  List<String> executionOrder) {

    public InitFixPlan {
        results = Collections.unmodifiableMap(new LinkedHashMap<>(results));
        executionOrder = List.copyOf(executionOrder);
    }
    /** 是否存在需要补丁的新增实例字段（触发两阶段 Schema-First 的条件）。 */
    boolean hasInstanceFieldWork() {
        return !executionOrder.isEmpty();
    }

    List<InitFixFieldResult> patchedFields() {
        List<InitFixFieldResult> patched = new ArrayList<>();
        for (String name : executionOrder) {
            InitFixFieldResult result = results.get(name);
            if (result != null) {
                patched.add(result);
            }
        }
        return List.copyOf(patched);
    }
}
