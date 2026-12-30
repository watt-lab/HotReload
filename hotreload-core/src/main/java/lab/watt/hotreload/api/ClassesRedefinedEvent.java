package lab.watt.hotreload.api;

import java.util.List;

/**
 * 一批已成功重定义的类。
 */
public record ClassesRedefinedEvent(List<Class<?>> classes) {

    public ClassesRedefinedEvent {
        classes = List.copyOf(classes);
    }
}
