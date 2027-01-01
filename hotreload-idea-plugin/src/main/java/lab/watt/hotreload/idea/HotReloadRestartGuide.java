package lab.watt.hotreload.idea;

import java.util.ArrayList;
import java.util.List;

/**
 * 展示无法热重载、需要重启应用的改动清单。
 */
public final class HotReloadRestartGuide {

    private static final String STANDARD_JDK_ITEM_PREFIX = "标准 JDK 下的结构变更";

    private static final List<String> ITEMS = List.of(
            "再次修改父类、删除类文件（自动触发 Fast Restart；连续超过 3 次需手动重启应用）",
            "标准 JDK 下的结构变更：增删方法 / 字段、改注解值、接口增删或修改父类（需使用 JBR 增强模式）",
            "启动期配置（如 context-path 等）与 BOOT-INF/lib 依赖类改动（BOOT-INF/lib 变化自动触发 Fast Restart）",
            "Hibernate 实体结构 / 映射变更（自动触发 Fast Restart），以及 Security 过滤链工厂方法参数仍无法解析 / 配置无法验证",
            "JVM 拒绝重定义的类（JDK 内部类 / 固定类）等无法重定义场景"
    );

    private HotReloadRestartGuide() {
    }

    public static List<String> items() {
        return ITEMS;
    }

    /**
     * 按当前运行模式返回相关项：JBR 增强模式下不再展示标准 JDK 结构变更提示。
     */
    public static List<String> items(boolean enhanced) {
        if (!enhanced) {
            return ITEMS;
        }
        List<String> filtered = new ArrayList<>(ITEMS);
        filtered.removeIf(item -> item.startsWith(STANDARD_JDK_ITEM_PREFIX));
        return filtered;
    }

    public static String text() {
        StringBuilder builder = new StringBuilder();
        for (String item : ITEMS) {
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append("• ").append(item);
        }
        return builder.toString();
    }
}
