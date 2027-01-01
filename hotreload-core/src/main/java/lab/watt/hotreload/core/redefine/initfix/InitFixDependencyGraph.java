package lab.watt.hotreload.core.redefine.initfix;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 依赖闭包与成环（FR-INIT-06）：从各候选切片提取字段依赖，迭代不动点传播拒绝，
 * Tarjan SCC 仅拒绝环成员（不毒死无关字段），拓扑排序依赖先执行，出口闭合校验。
 */
final class InitFixDependencyGraph {

    private InitFixDependencyGraph() {
    }

    /**
     * 依赖分析输入：候选字段名 → 切片（可空）。
     */
    record Input(Map<String, InitFixSlice> slices, Set<String> t0Fields) {
    }

    /**
     * 依赖分析输出：字段 → 最终状态与原因。
     */
    record Output(Map<String, InitFixFieldResult.Status> status,
                  Map<String, String> reason,
                  List<String> executionOrder) {
    }

    /**
     * 执行依赖闭包：被拒/成环字段标记 {@code DEPENDENCY_SKIPPED}，依赖先执行拓扑排序。
     *
     * @param input    切片输入（仅 PATCHED 候选参与；T0 字段视为无依赖）
     * @param existing 已判决字段结果（T0 / ANALYSIS_REJECTED / SHADOWED_FIELD 的初值）
     */
    static Output resolve(Input input, Map<String, InitFixFieldResult> existing) {
        Map<String, InitFixFieldResult.Status> status = new LinkedHashMap<>();
        Map<String, String> reason = new HashMap<>();
        Map<String, Set<String>> dependencies = new TreeMap<>();

        // 1) 初始状态：T0/拒绝字段直接落账，其余为 PATCHED 候选
        Set<String> candidates = new LinkedHashSet<>(input.slices().keySet());
        for (Map.Entry<String, InitFixFieldResult> entry : existing.entrySet()) {
            status.put(entry.getKey(), entry.getValue().status());
            if (entry.getValue().reason() != null) {
                reason.put(entry.getKey(), entry.getValue().reason());
            }
        }
        for (String field : candidates) {
            if (!status.containsKey(field)) {
                status.put(field, InitFixFieldResult.Status.PATCHED);
            }
        }
        for (Map.Entry<String, InitFixSlice> entry : input.slices().entrySet()) {
            dependencies.put(entry.getKey(), new LinkedHashSet<>(entry.getValue().dependencies()));
        }

        // 2) 迭代不动点：被拒/跳过传播连带拒绝（DEPENDENCY_SKIPPED）
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String field : candidates) {
                if (status.get(field) != InitFixFieldResult.Status.PATCHED) {
                    continue;
                }
                Set<String> deps = dependencies.get(field);
                if (deps == null) {
                    continue;
                }
                for (String dep : deps) {
                    InitFixFieldResult.Status depStatus = status.get(dep);
                    if (depStatus == null) {
                        continue; // 未知依赖：出口闭合校验兜底
                    }
                    if (depStatus != InitFixFieldResult.Status.PATCHED
                            && depStatus != InitFixFieldResult.Status.NOTHING_TO_PATCH) {
                        status.put(field, InitFixFieldResult.Status.DEPENDENCY_SKIPPED);
                        reason.put(field, "dependency rejected: " + dep + " (" + depStatus + ")");
                        changed = true;
                        break;
                    }
                }
            }
        }

        // 3) Tarjan SCC：仅拒绝环成员（环内字段全部 DEPENDENCY_SKIPPED）
        markCycles(candidates, dependencies, status, reason);

        // 4) 拓扑排序（依赖先执行；输出仅含 PATCHED）
        List<String> executionOrder = topologicalOrder(candidates, dependencies, status);

        // 5) 出口闭合校验：放行字段的依赖要么 T0、要么在放行集、要么是已有正确值的外部字段
        for (String field : new ArrayList<>(executionOrder)) {
            Set<String> deps = dependencies.get(field);
            if (deps == null) {
                continue;
            }
            for (String dep : deps) {
                InitFixFieldResult.Status depStatus = status.get(dep);
                if (depStatus == null) {
                    continue; // 外部已有字段：视为已满足
                }
                if (depStatus != InitFixFieldResult.Status.PATCHED
                        && depStatus != InitFixFieldResult.Status.NOTHING_TO_PATCH) {
                    status.put(field, InitFixFieldResult.Status.DEPENDENCY_SKIPPED);
                    reason.put(field, "exit closure failed: dependency " + dep
                            + " not patched or T0");
                    executionOrder.remove(field);
                    break;
                }
            }
        }
        return new Output(Collections.unmodifiableMap(status),
                Collections.unmodifiableMap(reason), List.copyOf(executionOrder));
    }

    /** Tarjan 强连通分量：环成员标记 DEPENDENCY_SKIPPED（不毒死无关字段）。 */
    private static void markCycles(Set<String> candidates, Map<String, Set<String>> dependencies,
                                    Map<String, InitFixFieldResult.Status> status,
                                    Map<String, String> reason) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> lowlink = new HashMap<>();
        Map<String, Boolean> onStack = new HashMap<>();
        Deque<String> stack = new ArrayDeque<>();
        int[] counter = new int[]{0};
        for (String field : candidates) {
            if (index.containsKey(field)) {
                continue;
            }
            strongConnect(field, candidates, dependencies, index, lowlink, onStack, stack,
                    counter, status, reason);
        }
    }

    private static void strongConnect(String field, Set<String> candidates,
                                       Map<String, Set<String>> dependencies,
                                       Map<String, Integer> index,
                                       Map<String, Integer> lowlink,
                                       Map<String, Boolean> onStack,
                                       Deque<String> stack, int[] counter,
                                       Map<String, InitFixFieldResult.Status> status,
                                       Map<String, String> reason) {
        index.put(field, counter[0]);
        lowlink.put(field, counter[0]);
        counter[0]++;
        stack.push(field);
        onStack.put(field, true);

        Set<String> deps = dependencies.get(field);
        if (deps != null) {
            for (String dep : deps) {
                if (!candidates.contains(dep)) {
                    continue;
                }
                if (!index.containsKey(dep)) {
                    strongConnect(dep, candidates, dependencies, index, lowlink, onStack,
                            stack, counter, status, reason);
                    lowlink.put(field, Math.min(lowlink.get(field), lowlink.get(dep)));
                } else if (Boolean.TRUE.equals(onStack.get(dep))) {
                    lowlink.put(field, Math.min(lowlink.get(field), index.get(dep)));
                }
            }
        }
        if (lowlink.get(field).equals(index.get(field))) {
            List<String> component = new ArrayList<>();
            String popped;
            do {
                popped = stack.pop();
                onStack.put(popped, false);
                component.add(popped);
            } while (!popped.equals(field));
            if (component.size() > 1) {
                for (String cycleMember : component) {
                    if (status.get(cycleMember) == InitFixFieldResult.Status.PATCHED) {
                        status.put(cycleMember, InitFixFieldResult.Status.DEPENDENCY_SKIPPED);
                        reason.put(cycleMember, "dependency cycle detected: " + component);
                    }
                }
            }
        }
    }

    /** 拓扑排序（Kahn；仅输出 PATCHED 且依赖已放行字段）。 */
    private static List<String> topologicalOrder(Set<String> candidates,
                                                  Map<String, Set<String>> dependencies,
                                                  Map<String, InitFixFieldResult.Status> status) {
        Map<String, Set<String>> reverse = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (String field : candidates) {
            if (status.get(field) != InitFixFieldResult.Status.PATCHED) {
                continue;
            }
            inDegree.put(field, 0);
        }
        for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
            String field = entry.getKey();
            if (status.get(field) != InitFixFieldResult.Status.PATCHED) {
                continue;
            }
            for (String dep : entry.getValue()) {
                if (status.get(dep) == InitFixFieldResult.Status.PATCHED) {
                    reverse.computeIfAbsent(dep, k -> new LinkedHashSet<>()).add(field);
                    inDegree.merge(field, 1, Integer::sum);
                }
            }
        }
        Deque<String> ready = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.push(entry.getKey());
            }
        }
        List<String> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String field = ready.pop();
            order.add(field);
            Set<String> dependents = reverse.get(field);
            if (dependents != null) {
                for (String dependent : dependents) {
                    int remaining = inDegree.merge(dependent, -1, Integer::sum);
                    if (remaining == 0) {
                        ready.push(dependent);
                    }
                }
            }
        }
        return order;
    }
}
