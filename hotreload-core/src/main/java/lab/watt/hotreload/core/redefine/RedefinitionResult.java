package lab.watt.hotreload.core.redefine;

import java.util.List;

/**
 * 一轮重定义的结果。
 */
public record RedefinitionResult(List<Class<?>> redefined, List<String> skipped, List<String> failed) {
}
