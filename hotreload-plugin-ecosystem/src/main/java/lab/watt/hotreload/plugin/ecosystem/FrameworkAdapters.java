package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.nio.file.Path;
import java.util.Collection;

/**
 * 框架适配器统一入口：类重定义后对活跃的 Solon / Grails / Quarkus / SAP Commerce(Hybris) 做最佳努力的缓存清理。
 *
 * <p>所有适配器都通过类存在守卫 + 反射访问，未引入对应框架时安静跳过；每个适配器独立 try/catch 隔离，
 * 单个框架失败只记录 debug 日志，不影响其它框架与插件主流程。资源变更（如 SAP {@code items.xml}、
 * Grails 资源）按需触发对应适配器的清理。</p>
 */
final class FrameworkAdapters {

    private FrameworkAdapters() {
    }

    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        run("Solon", () -> SolonFrameworkAdapter.refresh(classes));
        run("Grails", () -> GrailsFrameworkAdapter.refresh(classes));
        run("Quarkus", () -> QuarkusFrameworkAdapter.refresh(classes));
        run("SAP Commerce", () -> SapCommerceFrameworkAdapter.refresh(classes));
    }

    static void onResourceChanged(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        run("Grails", () -> GrailsFrameworkAdapter.onResourceChanged(paths));
        run("SAP Commerce", () -> SapCommerceFrameworkAdapter.onResourceChanged(paths));
    }

    private static void run(String name, AdapterAction action) {
        try {
            action.run();
        } catch (Throwable t) {
            Throwable cause = FrameworkReflection.unwrap(t);
            HotReloadLog.debug("[ecosystem] " + name + " framework adapter skipped: " + cause);
        }
    }

    @FunctionalInterface
    private interface AdapterAction {
        void run() throws Exception;
    }
}
