package lab.watt.hotreload.core.redefine.safety;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 局部类门（FR-SAFE-06 / US4）。
 *
 * <p>检测局部类（{@code EnclosingMethod} + 数字编号）编号漂移：同名局部类计数 ≥2 且编号映射
 * 无法一一对应时判定漂移，整宿主族拒绝（{@link SafetyCode#LOCAL_CLASS_DRIFT}）。</p>
 */
public final class LocalClassGuard {

    private static final Pattern LOCAL_NAME = Pattern.compile("^(.+)\\$(\\d+)(.+)$");

    private LocalClassGuard() {
    }

    /**
     * 判断目标类是否存在局部类漂移。
     *
     * @param targetInternal 目标内部名
     * @param oldInfo        旧 ClassInfo
     * @param newInfo        新 ClassInfo
     * @param preWorld       pre 类型世界（用于收集同名兄弟局部类）
     */
    public static boolean hasDrift(String targetInternal,
                                  ClassStructureDiff.ClassInfo oldInfo,
                                  ClassStructureDiff.ClassInfo newInfo,
                                  Map<String, ClassStructureDiff.ClassInfo> preWorld) {
        if (newInfo == null) {
            return false;
        }
        if (Boolean.getBoolean("hotreload.debug.localclass")) {
            System.err.println("[LOCALCLASS-DEBUG] target=" + targetInternal
                    + " oldOwner=" + (oldInfo == null ? null : oldInfo.enclosingOwner())
                    + " newOwner=" + newInfo.enclosingOwner()
                    + " preWorldKeys=" + (preWorld == null ? "[]" : preWorld.keySet()));
        }
        boolean oldLocal = oldInfo != null && oldInfo.hasEnclosingMethod();
        boolean newLocal = newInfo.hasEnclosingMethod();
        // 局部性变化：非局部 ↔ 局部 视为漂移
        if (oldLocal != newLocal) {
            return true;
        }
        if (!newLocal) {
            return false;
        }
        // EnclosingMethod 信息变化（宿主方法迁移）
        if (oldInfo != null && ( !java.util.Objects.equals(oldInfo.enclosingOwner(), newInfo.enclosingOwner())
                || !java.util.Objects.equals(oldInfo.enclosingName(), newInfo.enclosingName())
                || !java.util.Objects.equals(oldInfo.enclosingDesc(), newInfo.enclosingDesc()))) {
            return true;
        }
        String host = newInfo.enclosingOwner();
        if (host == null) {
            return false;
        }
        Matcher matcher = LOCAL_NAME.matcher(targetInternal);
        if (!matcher.matches()) {
            return false;
        }
        String base = matcher.group(3);
        int targetIndex;
        try {
            targetIndex = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            return false;
        }
        List<Integer> siblingIndices = collectSiblingIndices(preWorld, host, base);
        if (siblingIndices.size() < 2) {
            // 同名局部类不足 2 个，无法判定编号漂移
            return false;
        }
        // 目标编号必须落在兄弟集合中，且兄弟编号应为连续 1..N
        if (!siblingIndices.contains(targetIndex)) {
            return true;
        }
        List<Integer> sorted = new ArrayList<>(siblingIndices);
        sorted.sort(Integer::compare);
        for (int i = 0; i < sorted.size(); i++) {
            if (sorted.get(i) != i + 1) {
                return true;
            }
        }
        return false;
    }

    private static List<Integer> collectSiblingIndices(Map<String, ClassStructureDiff.ClassInfo> preWorld,
                                                       String host, String base) {
        List<Integer> indices = new ArrayList<>();
        if (preWorld == null) {
            return indices;
        }
        String prefix = host + "$";
        for (String name : preWorld.keySet()) {
            if (name == null || !name.startsWith(prefix)) {
                continue;
            }
            String rest = name.substring(prefix.length());
            Matcher matcher = LOCAL_NAME.matcher(name);
            if (!matcher.matches() || !matcher.group(3).equals(base)) {
                continue;
            }
            // 兄弟必须是局部类（有 EnclosingMethod）
            ClassStructureDiff.ClassInfo info = preWorld.get(name);
            if (info == null || !info.hasEnclosingMethod()) {
                continue;
            }
            try {
                indices.add(Integer.parseInt(matcher.group(2)));
            } catch (NumberFormatException ignored) {
                // ignore
            }
        }
        return indices;
    }
}
