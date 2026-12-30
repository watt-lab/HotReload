package lab.watt.hotreload.plugin.mybatisplus;

import lab.watt.hotreload.core.HotReloadLog;
import org.apache.ibatis.session.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记录运行中的 MyBatis Configuration（由 {@link MyBatisInstrumentation} 的构造器钩子写入）。
 *
 * <p>注意：被 Advice 内联调用的方法必须是 public。</p>
 */
public final class MyBatisConfigurations {

    private static final Set<Configuration> CONFIGURATIONS = ConcurrentHashMap.newKeySet();

    private MyBatisConfigurations() {
    }

    public static void register(Object candidate) {
        if (!(candidate instanceof Configuration configuration)) {
            return;
        }
        if (CONFIGURATIONS.add(configuration)) {
            HotReloadLog.info("[mybatis] configuration registered: " + configuration.getClass().getName());
        }
    }

    static List<Configuration> all() {
        return new ArrayList<>(CONFIGURATIONS);
    }

    static void remove(Object candidate) {
        if (candidate instanceof Configuration configuration) {
            CONFIGURATIONS.remove(configuration);
        }
    }
}