package lab.watt.hotreload.api;

import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 插件初始化时拿到的环境信息。
 */
public record PluginEnvironment(Instrumentation instrumentation,
                                List<Path> watchRoots,
                                Map<String, String> properties) {

    public PluginEnvironment {
        watchRoots = List.copyOf(watchRoots);
        properties = Map.copyOf(properties);
    }
}
