package lab.watt.hotreload.core.watch;

import java.nio.file.Path;

/**
 * @param path 发生变更的文件
 * @param root 该文件所属的监听根目录（用于把 .class 路径换算成类名）
 * @param kind 变更类型
 */
public record FileChange(Path path, Path root, FileChangeKind kind) {
}
