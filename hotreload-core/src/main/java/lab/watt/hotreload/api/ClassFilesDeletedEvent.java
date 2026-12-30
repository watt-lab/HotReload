package lab.watt.hotreload.api;

import java.util.List;

/**
 * 监听目录中的类文件被删除（例如删除源文件后编译产物被清理）。
 */
public record ClassFilesDeletedEvent(List<String> classNames) {

    public ClassFilesDeletedEvent {
        classNames = List.copyOf(classNames);
    }
}