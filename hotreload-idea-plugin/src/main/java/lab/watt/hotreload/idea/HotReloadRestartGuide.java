package lab.watt.hotreload.idea;

import java.util.List;

/**
 * 展示无法热重载、需要重启应用的改动清单。
 */
public final class HotReloadRestartGuide {

    private static final List<String> ITEMS = List.of(
            "再次修改父类、非 JBR 下修改父类或接口、删除类文件（类层级变更受 JBR 构建与 GC 影响）",
            "启动期配置 / 端口变更 / 新增依赖 / Spring Boot fat-jar",
            "Security 过滤链工厂方法参数无法解析 / 配置无法验证（定义增删、顺序变化已支持热重建）",
            "仅标准 JDK 下增删方法 / 字段（需改用 JBR）",
            "其它 README 标注不支持项：改层级、无法重定义的类"
    );

    private HotReloadRestartGuide() {
    }

    public static List<String> items() {
        return ITEMS;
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
