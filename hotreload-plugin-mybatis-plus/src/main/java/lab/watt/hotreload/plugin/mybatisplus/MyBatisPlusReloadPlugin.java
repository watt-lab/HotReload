package lab.watt.hotreload.plugin.mybatisplus;

import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadLog;

/**
 * MyBatis / MyBatis-Plus 插件：
 * <ul>
 *     <li>监听 Mapper XML 变更（修改 / 新增 / 删除），在运行中的 Configuration 上重解析映射，解析失败回滚保留旧映射</li>
 *     <li>新增类文件时自动注册新 Mapper 接口并初始化 MP 实体 TableInfo</li>
 *     <li>类重定义时刷新 Mapper 注解 SQL / 实体 TableInfo / typeHandler</li>
 * </ul>
 */
public final class MyBatisPlusReloadPlugin implements ReloadPlugin {
    private volatile boolean active;

    @Override
    public String name() {
        return "mybatis-plus";
    }

    @Override
    public void init(PluginEnvironment environment) {
        active = false;
        try {
            Class.forName("org.apache.ibatis.session.Configuration", false,
                    MyBatisPlusReloadPlugin.class.getClassLoader());
        } catch (Throwable t) {
            HotReloadLog.info("[mybatis] MyBatis is not on the classpath, plugin inactive");
            return;
        }
        MyBatisXmlReloader.setWatchRoots(environment.watchRoots());
        MyBatisInstrumentation.install(environment.instrumentation());
        active = true;
    }

    @Override
    public void onClassesRedefined(ClassesRedefinedEvent event) {
        if (!active) return;
        // Mapper 注解 SQL / 实体 TableInfo / typeHandler / Interceptor 热重载
        MyBatisMapperReloader.handle(event.classes());
    }

    @Override
    public void onResourceChanged(ResourceChangedEvent event) {
        if (!active) return;
        MyBatisXmlReloader.handle(event.paths());
    }

    @Override
    public void onClassFilesAdded(ClassFilesAddedEvent event) {
        if (!active || event == null) return;
        try {
            MyBatisMapperReloader.handleAdded(event.classNames());
        } catch (Throwable t) {
            HotReloadLog.warn("[mybatis] added class handling failed: " + t, t);
        }
    }
}
