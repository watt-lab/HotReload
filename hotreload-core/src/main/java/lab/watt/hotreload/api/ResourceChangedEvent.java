package lab.watt.hotreload.api;

import java.nio.file.Path;
import java.util.List;

/**
 * 监听目录中变更的资源文件（不含 .class）。
 */
public record ResourceChangedEvent(List<Path> paths) {

    public ResourceChangedEvent {
        paths = List.copyOf(paths);
    }
}
