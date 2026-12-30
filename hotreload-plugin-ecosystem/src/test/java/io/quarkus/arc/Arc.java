package io.quarkus.arc;

/**
 * 测试用 Quarkus Arc stub：模拟 {@code Arc.container()} 静态入口。
 */
public final class Arc {

    private static Object container;
    private static boolean failOnContainer;

    private Arc() {
    }

    public static Object container() {
        if (failOnContainer) {
            throw new IllegalStateException("simulated Arc.container() failure");
        }
        return container;
    }

    public static void setContainer(Object value) {
        container = value;
    }

    public static void setFailOnContainer(boolean value) {
        failOnContainer = value;
    }

    public static void reset() {
        container = null;
        failOnContainer = false;
    }
}
