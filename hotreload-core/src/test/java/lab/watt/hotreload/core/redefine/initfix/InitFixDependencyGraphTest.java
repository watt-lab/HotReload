package lab.watt.hotreload.core.redefine.initfix;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@link InitFixDependencyGraph} 测试：依赖传播、Tarjan 仅环成员拒绝、拓扑序、出口闭合。
 */
class InitFixDependencyGraphTest {

    private static InitFixSlice sliceWithDeps(String field, Set<String> deps) {
        return new InitFixSlice(List.of(), true, true, field, deps, Map.of(), null);
    }

    @Test
    void propagatesRejectionToDependents() {
        // a 被拒 → 依赖 a 的 b 连带 DEPENDENCY_SKIPPED
        InitFixSlice a = sliceWithDeps("a", Set.of());
        InitFixSlice b = sliceWithDeps("b", Set.of("a"));
        InitFixDependencyGraph.Input input = new InitFixDependencyGraph.Input(
                Map.of("a", a, "b", b), Set.of());
        Map<String, InitFixFieldResult> existing = Map.of("a",
                new InitFixFieldResult("a", "I", InitFixFieldResult.Status.ANALYSIS_REJECTED,
                        "reason", null, Set.of(), false));
        InitFixDependencyGraph.Output output = InitFixDependencyGraph.resolve(input, existing);
        assertEquals(InitFixFieldResult.Status.DEPENDENCY_SKIPPED, output.status().get("b"));
        assertFalse(output.executionOrder().contains("b"));
    }

    @Test
    void cycleMembersRejectedButUnrelatedFieldsSurvive() {
        // a ↔ b 成环，c 无关
        InitFixSlice a = sliceWithDeps("a", Set.of("b"));
        InitFixSlice b = sliceWithDeps("b", Set.of("a"));
        InitFixSlice c = sliceWithDeps("c", Set.of());
        InitFixDependencyGraph.Input input = new InitFixDependencyGraph.Input(
                Map.of("a", a, "b", b, "c", c), Set.of());
        InitFixDependencyGraph.Output output = InitFixDependencyGraph.resolve(input, Map.of());
        assertEquals(InitFixFieldResult.Status.DEPENDENCY_SKIPPED, output.status().get("a"));
        assertEquals(InitFixFieldResult.Status.DEPENDENCY_SKIPPED, output.status().get("b"));
        assertEquals(InitFixFieldResult.Status.PATCHED, output.status().get("c"));
        assertEquals(List.of("c"), output.executionOrder());
    }

    @Test
    void topologicalOrderDependenciesFirst() {
        // c 依赖 b，b 依赖 a
        InitFixSlice a = sliceWithDeps("a", Set.of());
        InitFixSlice b = sliceWithDeps("b", Set.of("a"));
        InitFixSlice c = sliceWithDeps("c", Set.of("b"));
        InitFixDependencyGraph.Input input = new InitFixDependencyGraph.Input(
                Map.of("a", a, "b", b, "c", c), Set.of());
        InitFixDependencyGraph.Output output = InitFixDependencyGraph.resolve(input, Map.of());
        List<String> order = output.executionOrder();
        assertEquals(List.of("a", "b", "c"), order);
    }

    @Test
    void externalDependencyTreatedAsSatisfied() {
        // a 依赖外部字段 raw（不在候选集）→ 视为已满足，a 放行
        InitFixSlice a = sliceWithDeps("a", Set.of("raw"));
        InitFixDependencyGraph.Input input = new InitFixDependencyGraph.Input(Map.of("a", a), Set.of());
        InitFixDependencyGraph.Output output = InitFixDependencyGraph.resolve(input, Map.of());
        assertEquals(InitFixFieldResult.Status.PATCHED, output.status().get("a"));
        assertEquals(List.of("a"), output.executionOrder());
    }
}
