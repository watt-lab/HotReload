package lab.watt.hotreload.api;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件向核心请求自动 Fast Restart 的轻量线程内通道。
 *
 * <p>插件回调（如 Hibernate 实体结构变更刷新）通过 {@link #requestRestart(String)} 发出重启原因，
 * {@code ReloadCoordinator} 在本轮插件回调结束后 {@link #drain()} 并交给 {@code RestartManager}。</p>
 */
public final class RestartRequestBus {

    private static final ThreadLocal<List<String>> REQUESTS = ThreadLocal.withInitial(ArrayList::new);

    private RestartRequestBus() {
    }

    public static void requestRestart(String reason) {
        if (reason == null || reason.isBlank()) {
            return;
        }
        REQUESTS.get().add(reason.trim());
    }

    public static List<String> drain() {
        List<String> list = REQUESTS.get();
        if (list.isEmpty()) {
            return List.of();
        }
        List<String> copy = List.copyOf(list);
        list.clear();
        return copy;
    }

    public static void clear() {
        REQUESTS.remove();
    }
}
