package lab.watt.hotreload.api;

/**
 * 插件扩展点：通过 META-INF/services/lab.watt.hotreload.api.ReloadPlugin 注册。
 */
public interface ReloadPlugin {

    /**
     * 插件名称，用于日志。
     */
    String name();

    /**
     * agent 启动时调用一次。
     */
    default void init(PluginEnvironment environment) {
    }

    /**
     * 一批类已成功热替换后调用。
     */
    default void onClassesRedefined(ClassesRedefinedEvent event) {
    }

    /**
     * 监听到资源文件（xml / yml / properties 等）发生变更时调用。
     */
    default void onResourceChanged(ResourceChangedEvent event) {
    }

    /**
     * 监听目录中出现新的类文件（尚未被 JVM 加载）时调用。
     */
    default void onClassFilesAdded(ClassFilesAddedEvent event) {
    }

    /**
     * 监听目录中类文件被删除（例如删除源文件后清理输出目录）时调用。
     */
    default void onClassFilesDeleted(ClassFilesDeletedEvent event) {
    }
}
