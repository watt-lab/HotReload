package org.noear.solon;

/**
 * 测试用 Solon 入口 stub：模拟 {@code Solon.context()} 静态方法与可注入的失败场景。
 */
public final class Solon {

    private static Object context;
    private static boolean failOnContext;

    private Solon() {
    }

    public static Object context() {
        if (failOnContext) {
            throw new IllegalStateException("simulated Solon.context() failure");
        }
        return context;
    }

    public static void setContext(Object value) {
        context = value;
    }

    public static void setFailOnContext(boolean value) {
        failOnContext = value;
    }

    public static void reset() {
        context = null;
        failOnContext = false;
    }
}
