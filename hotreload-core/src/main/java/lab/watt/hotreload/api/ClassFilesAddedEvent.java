package lab.watt.hotreload.api;

import java.util.List;

/**
 * 监听目录中新增了类文件（新建 .class，尚未被 JVM 加载）。
 */
public record ClassFilesAddedEvent(List<String> classNames) {

    public ClassFilesAddedEvent {
        classNames = List.copyOf(classNames);
    }
}