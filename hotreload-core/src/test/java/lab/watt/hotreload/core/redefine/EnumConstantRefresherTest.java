package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EnumConstantRefresher} 回归测试（FR-050..FR-055）：
 * 运行时编译 v1/v2 枚举源码，用 URLClassLoader 加载 v1 类（执行旧 {@code <clinit>}），
 * v2 字节码仅写入临时 watch 根目录供 refresher 解析，不加载进 JVM（无需 JBR/Instrumentation）。
 */
class EnumConstantRefresherTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 测试用例
    // ------------------------------------------------------------------

    @Test
    void addedParameterizedConstantIsInstantiatedWithOrdinalAfterExisting() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.add.AddColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.add;

                public enum AddColor {
                    RED("red", 1),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    AddColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.add;

                public enum AddColor {
                    RED("red", 1),
                    GREEN("green", 2),
                    BLUE("blue", 3);

                    private final String code;
                    private final int order;

                    AddColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("add"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            // 预置 Class 枚举缓存（模拟运行期已调用过 valueOf）
            Object redBefore = valueOf(enumClass, "RED");
            Object greenBefore = valueOf(enumClass, "GREEN");
            assertEquals(2, values(enumClass).length);

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] after = values(enumClass);
            assertArrayEquals(new String[]{"RED", "GREEN", "BLUE"}, names(after));
            assertSame(redBefore, after[0], "既有 RED 身份不变");
            assertSame(greenBefore, after[1], "既有 GREEN 身份不变");

            Object blue = valueOf(enumClass, "BLUE");
            assertNotNull(blue);
            assertSame(blue, after[2], "新常量应与 values() 中元素为同一实例");
            assertEquals("BLUE", ((Enum<?>) blue).name());
            assertEquals(2, ((Enum<?>) blue).ordinal(), "新常量 ordinal 续接已有常量");
            assertEquals("blue", invokeString(blue, "getCode"));
            assertEquals(3, invokeInt(blue, "getOrder"));

            // Enum.valueOf 与 Class.getEnumConstants 在清理 Class 缓存后可见新常量
            assertSame(blue, enumValueOf(enumClass, "BLUE"));
            Object[] enumConstants = enumClass.getEnumConstants();
            assertArrayEquals(new String[]{"RED", "GREEN", "BLUE"}, names(enumConstants));
            assertSame(blue, enumConstants[2]);
            assertSame(redBefore, enumConstants[0]);
        }
    }

    @Test
    void staticFinalFieldsAndValuesArrayAreConsistentAfterRefresh() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.values.ValuesColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.values;

                public enum ValuesColor {
                    RED("r", 1),
                    GREEN("g", 2);

                    private final String code;
                    private final int order;

                    ValuesColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.values;

                public enum ValuesColor {
                    RED("r", 1),
                    GREEN("g", 2),
                    BLUE("b", 3);

                    private final String code;
                    private final int order;

                    ValuesColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("values"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = enumClass.getField("RED").get(null);
            Object greenBefore = enumClass.getField("GREEN").get(null);

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] values = values(enumClass);
            Object[] rawValues = rawValues(enumClass);
            assertEquals(3, rawValues.length, "$VALUES 应包含既有常量与新增常量");
            assertArrayEquals(names(values), names(rawValues));
            for (int i = 0; i < values.length; i++) {
                assertSame(values[i], rawValues[i], "$VALUES 与 values() 顺序/实例一致");
            }

            // 既有 static final 常量字段未被替换
            assertSame(redBefore, enumClass.getField("RED").get(null));
            assertSame(greenBefore, enumClass.getField("GREEN").get(null));

            Object blue = values[2];
            assertSame(blue, enumValueOf(enumClass, "BLUE"));

            // EnumMap 在清理 Class 缓存后可识别新常量
            assertEquals("b", enumMapRoundTrip(enumClass, blue, "b"));
            assertEquals("r", enumMapRoundTrip(enumClass, redBefore, "r"));
            assertTrue(enumMapSize(enumClass, redBefore, blue) == 2);
        }
    }

    @Test
    void existingConstantBusinessFieldsAreUpdatedWithoutReplacingIdentity() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.update.UpdateColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.update;

                public enum UpdateColor {
                    RED("red", 1),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    UpdateColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.update;

                public enum UpdateColor {
                    RED("crimson", 10),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    UpdateColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("update"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = valueOf(enumClass, "RED");
            Object greenBefore = valueOf(enumClass, "GREEN");
            assertEquals("red", invokeString(redBefore, "getCode"));
            assertEquals(1, invokeInt(redBefore, "getOrder"));

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object redAfter = valueOf(enumClass, "RED");
            assertSame(redBefore, redAfter, "已有常量实例身份必须保持不变");
            assertEquals("crimson", invokeString(redBefore, "getCode"), "final 实例字段 code 应更新");
            assertEquals(10, invokeInt(redBefore, "getOrder"), "final 实例字段 order 应更新");
            assertEquals("RED", ((Enum<?>) redBefore).name(), "name 不变");
            assertEquals(0, ((Enum<?>) redBefore).ordinal(), "ordinal 不变");

            Object[] after = values(enumClass);
            assertEquals(2, after.length);
            assertSame(redBefore, after[0]);
            assertSame(greenBefore, after[1], "未变化的 GREEN 身份不变");
            assertEquals("green", invokeString(greenBefore, "getCode"));
            assertEquals(2, invokeInt(greenBefore, "getOrder"));

            // 直接读取 private final 字段确认写入生效
            Field codeField = enumClass.getDeclaredField("code");
            codeField.setAccessible(true);
            assertEquals("crimson", codeField.get(redBefore));
            Field orderField = enumClass.getDeclaredField("order");
            orderField.setAccessible(true);
            assertEquals(10, orderField.getInt(redBefore));
        }
    }

    @Test
    void failedNewConstantIsSkippedWithoutBreakingExistingOrOtherNewConstants() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.iso.IsoColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.iso;

                public enum IsoColor {
                    RED("red", 1),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    IsoColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        // v2 引入了 v1 已加载类不存在的三参业务构造器：PURPLE 实例化失败，应仅跳过该项
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.iso;

                public enum IsoColor {
                    RED("red", 1),
                    GREEN("green", 2),
                    BLUE("blue", 3),
                    PURPLE("purple", 4, true);

                    private final String code;
                    private final int order;
                    private final boolean extra;

                    IsoColor(String code, int order) {
                        this(code, order, false);
                    }

                    IsoColor(String code, int order, boolean extra) {
                        this.code = code;
                        this.order = order;
                        this.extra = extra;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }

                    public boolean isExtra() {
                        return extra;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("iso"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = valueOf(enumClass, "RED");
            Object greenBefore = valueOf(enumClass, "GREEN");

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] after = values(enumClass);
            assertArrayEquals(new String[]{"RED", "GREEN", "BLUE"}, names(after));
            for (Object constant : after) {
                assertNotEquals("PURPLE", ((Enum<?>) constant).name(), "失败的 PURPLE 不应进入 $VALUES");
            }
            assertSame(redBefore, after[0]);
            assertSame(greenBefore, after[1]);

            Object blue = valueOf(enumClass, "BLUE");
            assertNotNull(blue);
            assertEquals("blue", invokeString(blue, "getCode"));
            assertEquals(3, invokeInt(blue, "getOrder"));
            assertEquals(2, ((Enum<?>) blue).ordinal());

            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> enumValueOf(enumClass, "PURPLE"));
            assertTrue(error.getMessage().contains("PURPLE"));
        }
    }

    @Test
    void unchangedConstantsAreNotRebuiltAndKeepIdentity() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.same.SameColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.same;

                public enum SameColor {
                    RED("red", 1),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    SameColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        // 仅改方法体/新增方法，常量定义及字段值不变
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.same;

                public enum SameColor {
                    RED("red", 1),
                    GREEN("green", 2);

                    private final String code;
                    private final int order;

                    SameColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }

                    public String describe() {
                        return name() + ":" + code + ":" + order;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("same"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = valueOf(enumClass, "RED");
            Object greenBefore = valueOf(enumClass, "GREEN");
            Object[] valuesBefore = values(enumClass);
            Object[] rawBefore = rawValues(enumClass);

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] valuesAfter = values(enumClass);
            assertEquals(2, valuesAfter.length);
            assertSame(valuesBefore[0], valuesAfter[0]);
            assertSame(valuesBefore[1], valuesAfter[1]);
            assertSame(redBefore, valueOf(enumClass, "RED"));
            assertSame(greenBefore, valueOf(enumClass, "GREEN"));
            assertSame(rawBefore, rawValues(enumClass), "无变化时不应重建 $VALUES 数组");
            assertEquals("red", invokeString(redBefore, "getCode"));
            assertEquals(1, invokeInt(redBefore, "getOrder"));
        }
    }

    @Test
    void anonymousSubclassConstantFieldsAreUpdatedWithoutReplacingIdentity() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.anon.AnonOp";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.anon;

                public enum AnonOp {
                    ADD("add", 1) {
                        public int apply(int a, int b) {
                            return a + b;
                        }
                    },
                    SUB("sub", 2) {
                        public int apply(int a, int b) {
                            return a - b;
                        }
                    };

                    private final String code;
                    private final int order;

                    AnonOp(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }

                    public abstract int apply(int a, int b);
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.anon;

                public enum AnonOp {
                    ADD("plus", 10) {
                        public int apply(int a, int b) {
                            return a + b;
                        }
                    },
                    SUB("sub", 2) {
                        public int apply(int a, int b) {
                            return a - b;
                        }
                    };

                    private final String code;
                    private final int order;

                    AnonOp(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }

                    public abstract int apply(int a, int b);
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("anon"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object addBefore = valueOf(enumClass, "ADD");
            Object subBefore = valueOf(enumClass, "SUB");
            assertNotEquals(enumClass, addBefore.getClass(), "匿名子类体常量的实例类型应为 Enum$N");
            assertEquals(5, invokeInt2(addBefore, "apply", 2, 3));

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object addAfter = valueOf(enumClass, "ADD");
            assertSame(addBefore, addAfter, "匿名子类常量身份不变");
            assertEquals("plus", invokeString(addBefore, "getCode"));
            assertEquals(10, invokeInt(addBefore, "getOrder"));
            assertEquals("ADD", ((Enum<?>) addBefore).name());
            assertEquals(0, ((Enum<?>) addBefore).ordinal());
            assertEquals(5, invokeInt2(addBefore, "apply", 2, 3));

            Object[] after = values(enumClass);
            assertSame(addBefore, after[0]);
            assertSame(subBefore, after[1]);
            assertEquals("sub", invokeString(subBefore, "getCode"));
            assertEquals(2, invokeInt(subBefore, "getOrder"));
        }
    }

    @Test
    void newConstantOnPlainEnumWithoutBusinessArgsIsInstantiated() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.plain.PlainColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.plain;

                public enum PlainColor {
                    RED,
                    GREEN
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.plain;

                public enum PlainColor {
                    RED,
                    GREEN,
                    BLUE
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("plain"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = valueOf(enumClass, "RED");

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] after = values(enumClass);
            assertArrayEquals(new String[]{"RED", "GREEN", "BLUE"}, names(after));
            assertSame(redBefore, after[0]);
            Object blue = valueOf(enumClass, "BLUE");
            assertNotNull(blue);
            assertSame(blue, after[2]);
            assertEquals(2, ((Enum<?>) blue).ordinal());
            assertEquals("BLUE", ((Enum<?>) blue).name());
        }
    }

    @Test
    void newConstantWithComputedArgumentsIsEvaluatedAndInstantiated() throws Exception {
        String className = "lab.watt.hotreload.core.redefine.enumtest.expr.ExprColor";
        String v1 = """
                package lab.watt.hotreload.core.redefine.enumtest.expr;

                public enum ExprColor {
                    RED("red", 1);

                    private final String code;
                    private final int order;

                    ExprColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;
        String v2 = """
                package lab.watt.hotreload.core.redefine.enumtest.expr;

                public enum ExprColor {
                    RED("red", 1),
                    BLUE("bl" + Integer.toString(3), 1 + Integer.parseInt("2"));

                    private final String code;
                    private final int order;

                    ExprColor(String code, int order) {
                        this.code = code;
                        this.order = order;
                    }

                    public String getCode() {
                        return code;
                    }

                    public int getOrder() {
                        return order;
                    }
                }
                """;

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("expr"))) {
            compiler.compileV1(className, v1);
            Class<?> enumClass = compiler.loadV1(className);
            compiler.publishV1(className);

            Object redBefore = valueOf(enumClass, "RED");

            compiler.publishV2(className, v2);
            new EnumConstantRefresher(List.of(compiler.watchRoot())).refresh(List.of(enumClass));

            Object[] after = values(enumClass);
            assertArrayEquals(new String[]{"RED", "BLUE"}, names(after));
            assertSame(redBefore, after[0]);

            Object blue = valueOf(enumClass, "BLUE");
            assertNotNull(blue);
            assertEquals("bl3", invokeString(blue, "getCode"));
            assertEquals(3, invokeInt(blue, "getOrder"));
            assertEquals(1, ((Enum<?>) blue).ordinal());
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Object[] values(Class<?> enumClass) throws Exception {
        Method values = enumClass.getMethod("values");
        return (Object[]) values.invoke(null);
    }

    private static Object valueOf(Class<?> enumClass, String name) throws Exception {
        Method valueOf = enumClass.getMethod("valueOf", String.class);
        return valueOf.invoke(null, name);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object enumValueOf(Class<?> enumClass, String name) {
        return Enum.valueOf((Class) enumClass, name);
    }

    private static Object[] rawValues(Class<?> enumClass) throws Exception {
        Field field = enumClass.getDeclaredField("$VALUES");
        field.setAccessible(true);
        return (Object[]) field.get(null);
    }

    private static String[] names(Object[] constants) {
        String[] result = new String[constants.length];
        for (int i = 0; i < constants.length; i++) {
            result[i] = ((Enum<?>) constants[i]).name();
        }
        return result;
    }

    private static String invokeString(Object target, String methodName) throws Exception {
        Method method = target.getClass().getMethod(methodName);
        method.setAccessible(true);
        return (String) method.invoke(target);
    }

    private static int invokeInt(Object target, String methodName) throws Exception {
        Method method = target.getClass().getMethod(methodName);
        method.setAccessible(true);
        return ((Number) method.invoke(target)).intValue();
    }

    private static int invokeInt2(Object target, String methodName, int a, int b) throws Exception {
        Method method = target.getClass().getMethod(methodName, int.class, int.class);
        method.setAccessible(true);
        return ((Number) method.invoke(target, a, b)).intValue();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object enumMapRoundTrip(Class<?> enumClass, Object key, String value) {
        EnumMap map = new EnumMap(enumClass);
        map.put((Enum) key, value);
        return map.get(key);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static int enumMapSize(Class<?> enumClass, Object key1, Object key2) {
        EnumMap map = new EnumMap(enumClass);
        map.put((Enum) key1, "a");
        map.put((Enum) key2, "b");
        return map.size();
    }
}
