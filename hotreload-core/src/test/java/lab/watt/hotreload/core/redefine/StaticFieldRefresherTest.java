package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link StaticFieldRefresher} 回归测试（US5 / FR-040..FR-046）。
 *
 * <p>通过 {@link TestClassCompiler} 在测试运行时编译 v1/v2（乃至 v3/v4）源码，
 * 把新版本字节码发布到临时 watch 根目录，再调用刷新器验证：
 * 基线比较保留运行期值、resetStatics 语义、final static（Unsafe）写入、
 * 方法调用/构造器/字符串拼接表达式求值、不可求值表达式跳过、移除初始化表达式
 * 与基线更新、求值中止/单字段失败的隔离。</p>
 *
 * <p>类名带唯一后缀，避免 {@code StaticFieldRefresher} 的静态基线跨测试残留。
 * 注意：非 JBR 环境不会真正重定义已加载类的方法体，因此静态工厂表达式测试让
 * {@code <clinit>} 中的实参变化而工厂方法体保持不变（方法调用本身仍经真实反射执行）；
 * 新增字段依赖 JBR 结构重定义，单测中通过"基线缺 key → 视为变更"路径覆盖。</p>
 */
class StaticFieldRefresherTest {

    // ------------------------------------------------------------------
    // FR-040：初始值未变的字段保留运行期值
    // ------------------------------------------------------------------

    @Test
    void runtimeValuePreservedWhenOtherInitialValueChanges(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("RuntimePreserved");
        String v1 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String label = \"v1\";\n\n"
                        + "    public static int reads() {\n"
                        + "        return counter;\n"
                        + "    }\n");
        String v2 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String label = \"v2\";\n\n"
                        + "    public static int reads() {\n"
                        + "        return counter + 1;\n"
                        + "    }\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("runtime-preserved"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            // 首次刷新建立 v1 基线（此时写入 v1 初值，不影响后续运行期修改）
            refresher.refresh(List.of(cls));

            // 运行期修改计数器
            writeStatic(cls, "counter", 5);

            // v2 只改 label 初始值（方法体也改），counter 初值不变
            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            assertEquals("v2", readStatic(cls, "label"));
            assertEquals(5, readInt(cls, "counter"),
                    "运行期改过的 counter 初始值未变，必须保留为 5");
        }
    }

    @Test
    void unchangedInitialValuesKeepRuntimeValues(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("RuntimeUntouched");
        String v1 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String name = \"n1\";\n\n"
                        + "    public static String tag() {\n"
                        + "        return name;\n"
                        + "    }\n");
        String v2 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String name = \"n1\";\n\n"
                        + "    public static String tag() {\n"
                        + "        return name + \"!\";\n"
                        + "    }\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("runtime-untouched"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));

            writeStatic(cls, "counter", 7);
            writeStatic(cls, "name", "runtime");

            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            assertEquals(7, readInt(cls, "counter"));
            assertEquals("runtime", readStatic(cls, "name"));
        }
    }

    // ------------------------------------------------------------------
    // FR-041：resetStatics=true 全量重置
    // ------------------------------------------------------------------

    @Test
    void resetStaticsTrueResetsAllResolvableFields(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("ResetStatics");
        String v1 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String label = \"v1\";\n"
                        + "    public static int threshold = 1;\n");
        String v2 = classSource(className,
                "    public static int counter = 0;\n"
                        + "    public static String label = \"v2\";\n"
                        + "    public static int threshold = 1;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("reset-statics"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher baselineRefresher = refresher(compiler, false);

            baselineRefresher.refresh(List.of(cls));

            writeStatic(cls, "counter", 9);
            writeStatic(cls, "label", "runtime");
            writeStatic(cls, "threshold", 4);

            compiler.publishV2(className, v2);
            StaticFieldRefresher resetRefresher = refresher(compiler, true);
            resetRefresher.refresh(List.of(cls));

            assertEquals(0, readInt(cls, "counter"), "resetStatics=true 应把未变初值的 counter 重置回 0");
            assertEquals("v2", readStatic(cls, "label"), "resetStatics=true 应写入最新初值");
            assertEquals(1, readInt(cls, "threshold"), "resetStatics=true 应重置所有可解析字段");
        }
    }

    // ------------------------------------------------------------------
    // FR-042：final static 经 Unsafe 写入
    // ------------------------------------------------------------------

    @Test
    void finalStaticFieldsUpdatedViaUnsafe(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("FinalStatic");
        String v1 = classSource(className,
                "    public static final String NAME = \"old\".trim();\n"
                        + "    public static final String[] DATA = new String[]{\"a\", \"b\"};\n"
                        + "    public static final java.math.BigDecimal LIMIT = new java.math.BigDecimal(\"1.5\");\n");
        String v2 = classSource(className,
                "    public static final String NAME = \"new\".trim();\n"
                        + "    public static final String[] DATA = new String[]{\"a\", \"c\"};\n"
                        + "    public static final java.math.BigDecimal LIMIT = new java.math.BigDecimal(\"2.5\");\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("final-static"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));
            assertEquals("old", readStatic(cls, "NAME"));
            assertEquals(new BigDecimal("1.5"), readStatic(cls, "LIMIT"));

            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            assertEquals("new", readStatic(cls, "NAME"));
            assertArrayEquals(new String[]{"a", "c"}, (String[]) readStatic(cls, "DATA"));
            assertEquals(new BigDecimal("2.5"), readStatic(cls, "LIMIT"));
        }
    }

    @Test
    void unchangedCompositeInitializersPreserveRuntimeState(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("CompositePreserved");
        String v1 = classSource(className,
                "    public static final String[] DATA = new String[]{\"a\", \"x\"};\n"
                        + "    public static final java.util.List<String> TAGS =\n"
                        + "            new java.util.ArrayList<>(java.util.List.of(\"a\"));\n"
                        + "    public static int version = 1;\n");
        String v2 = classSource(className,
                "    public static final String[] DATA = new String[]{\"a\", \"x\"};\n"
                        + "    public static final java.util.List<String> TAGS =\n"
                        + "            new java.util.ArrayList<>(java.util.List.of(\"a\"));\n"
                        + "    public static int version = 2;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("composite-preserved"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));

            Object dataBefore = readStatic(cls, "DATA");
            Object tagsBefore = readStatic(cls, "TAGS");
            assertNotNull(dataBefore);
            assertNotNull(tagsBefore);
            ((String[]) dataBefore)[1] = "runtime";
            @SuppressWarnings("unchecked")
            java.util.List<String> runtimeTags = (java.util.List<String>) tagsBefore;
            runtimeTags.add("b");

            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            // 数组/集合初值未变：不得覆盖运行期修改过的字段引用与内容
            assertSame(dataBefore, readStatic(cls, "DATA"));
            assertArrayEquals(new String[]{"a", "runtime"}, (String[]) readStatic(cls, "DATA"));
            assertSame(tagsBefore, readStatic(cls, "TAGS"));
            assertEquals(List.of("a", "b"), readStatic(cls, "TAGS"));
            // 同类的可解析变更字段照常刷新
            assertEquals(2, readInt(cls, "version"));
        }
    }

    // ------------------------------------------------------------------
    // FR-043：方法调用 / 构造器 / 静态工厂 / 字符串拼接表达式
    // ------------------------------------------------------------------

    @Test
    void methodCallConstructorFactoryAndConcatInitializersRefreshed(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("ComplexInit");
        String v1 = classSource(className,
                "    public static final java.util.List<String> TAGS = java.util.List.of(\"a\");\n"
                        + "    public static final java.math.BigDecimal PRICE =\n"
                        + "            new java.math.BigDecimal(\"1.5\");\n"
                        + "    public static String PREFIX = \"p1\";\n"
                        + "    public static final String FULL = PREFIX + \"-\" + 1;\n"
                        + "    public static final String COMPUTED = make(\"x\");\n\n"
                        + "    public static String make(String value) {\n"
                        + "        return \"made:\" + value;\n"
                        + "    }\n");
        String v2 = classSource(className,
                "    public static final java.util.List<String> TAGS = java.util.List.of(\"a\", \"b\");\n"
                        + "    public static final java.math.BigDecimal PRICE =\n"
                        + "            new java.math.BigDecimal(\"2.5\");\n"
                        + "    public static String PREFIX = \"p2\";\n"
                        + "    public static final String FULL = PREFIX + \"-\" + 2;\n"
                        + "    public static final String COMPUTED = make(\"y\");\n\n"
                        + "    public static String make(String value) {\n"
                        + "        return \"made:\" + value;\n"
                        + "    }\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("complex-init"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));

            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            assertEquals(List.of("a", "b"), readStatic(cls, "TAGS"));
            assertEquals(new BigDecimal("2.5"), readStatic(cls, "PRICE"));
            assertEquals("p2", readStatic(cls, "PREFIX"));
            assertEquals("p2-2", readStatic(cls, "FULL"));
            assertEquals("made:y", readStatic(cls, "COMPUTED"));
        }
    }

    // ------------------------------------------------------------------
    // FR-044 / FR-046：不可求值表达式跳过且不误伤同批其它字段
    // ------------------------------------------------------------------

    @Test
    void unresolvedInitializerSkippedWithoutAffectingOtherFields(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("UnresolvedInit");
        String v1 = classSource(className,
                "    public static final Runnable HOOK = () -> { };\n"
                        + "    public static String note = \"n1\";\n"
                        + "    public static int value = 1;\n");
        String v2 = classSource(className,
                "    public static final Runnable HOOK = () -> { };\n"
                        + "    public static String note = \"n2\";\n"
                        + "    public static int value = 2;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("unresolved-init"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));
            Object hookBefore = readStatic(cls, "HOOK");
            assertNotNull(hookBefore);

            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));

            // lambda 初始化经 invokedynamic（LambdaMetafactory）无法安全求值：保持运行期对象不变
            assertSame(hookBefore, readStatic(cls, "HOOK"));
            // 同类的其它可解析字段照常刷新
            assertEquals("n2", readStatic(cls, "note"));
            assertEquals(2, readInt(cls, "value"));
        }
    }

    // ------------------------------------------------------------------
    // FR-045：移除初始化表达式保持运行值并更新基线 / 恢复时按新增 key 写入
    // ------------------------------------------------------------------

    @Test
    void removedInitializerKeepsRuntimeValueAndUpdatesBaseline(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("InitializerRemoved");
        String v1 = classSource(className,
                "    public static String temp = \"x\";\n"
                        + "    public static int stable = 1;\n");
        String v2 = classSource(className,
                "    public static String temp;\n"
                        + "    public static int stable = 1;\n");
        String v3 = classSource(className,
                "    public static String temp = \"y\";\n"
                        + "    public static int stable = 1;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("initializer-removed"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));
            writeStatic(cls, "temp", "runtime");

            // v2 移除 temp 的初始化表达式：保持运行值，同时基线更新为不含 temp
            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));
            assertEquals("runtime", readStatic(cls, "temp"));
            assertEquals(1, readInt(cls, "stable"));

            // v3 恢复初始化表达式：基线中无 temp → 视为变更并写入新初值
            compiler.publishV2(className, v3);
            refresher.refresh(List.of(cls));
            assertEquals("y", readStatic(cls, "temp"));

            // v4 初值保持 "y" 但运行期再次被改：应保留运行值（基线已恢复正常）
            writeStatic(cls, "temp", "runtime2");
            compiler.publishV2(className, v3);
            refresher.refresh(List.of(cls));
            assertEquals("runtime2", readStatic(cls, "temp"));
        }
    }

    @Test
    void allInitializersRemovedStillUpdatesBaseline(@TempDir Path tempDir) throws Exception {
        String className = uniqueClassName("NoClinit");
        String v1 = classSource(className,
                "    public static String temp = \"x\";\n"
                        + "    public static int stable = 1;\n");
        String v2 = classSource(className,
                "    public static String temp;\n"
                        + "    public static int stable;\n");
        String v3 = classSource(className,
                "    public static String temp = \"z\";\n"
                        + "    public static int stable = 2;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(newPath(tempDir, "no-clinit"))) {
            compiler.compileV1(className, v1);
            compiler.publishV1(className);
            Class<?> cls = compiler.loadV1(className);
            StaticFieldRefresher refresher = refresher(compiler, false);

            refresher.refresh(List.of(cls));
            writeStatic(cls, "temp", "runtime");

            // v2 没有任何初始化表达式（无 <clinit>）：保持运行值，但基线必须更新为空
            compiler.publishV2(className, v2);
            refresher.refresh(List.of(cls));
            assertEquals("runtime", readStatic(cls, "temp"));
            assertEquals(1, readInt(cls, "stable"));

            // v3 恢复初值：基线为空 → 两个字段都视为变更并写入
            compiler.publishV2(className, v3);
            refresher.refresh(List.of(cls));
            assertEquals("z", readStatic(cls, "temp"));
            assertEquals(2, readInt(cls, "stable"));
        }
    }

    // ------------------------------------------------------------------
    // 求值中止保守跳过 + 同批类隔离
    // ------------------------------------------------------------------

    @Test
    void abortedClinitSkippedWithoutAffectingOtherClasses(@TempDir Path tempDir) throws Exception {
        String badClass = uniqueClassName("AbortedClinit");
        String goodClass = uniqueClassName("GoodAfterAborted");

        String badV1 = classSource(badClass,
                "    public static int safe = 1;\n\n"
                        + "    static {\n"
                        + "        try {\n"
                        + "            safe = 2;\n"
                        + "        } catch (RuntimeException e) {\n"
                        + "            safe = 3;\n"
                        + "        }\n"
                        + "    }\n");
        String badV2 = classSource(badClass,
                "    public static int safe = 5;\n\n"
                        + "    static {\n"
                        + "        try {\n"
                        + "            safe = 6;\n"
                        + "        } catch (RuntimeException e) {\n"
                        + "            safe = 7;\n"
                        + "        }\n"
                        + "    }\n");
        String goodV1 = classSource(goodClass,
                "    public static String label = \"g1\";\n");
        String goodV2 = classSource(goodClass,
                "    public static String label = \"g2\";\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("aborted-clinit"))) {
            compiler.compileV1(badClass, badV1);
            compiler.compileV1(goodClass, goodV1);
            compiler.publishV1(badClass);
            compiler.publishV1(goodClass);
            Class<?> badCls = compiler.loadV1(badClass);
            Class<?> goodCls = compiler.loadV1(goodClass);
            StaticFieldRefresher refresher = refresher(compiler, false);

            // 首次刷新：bad 的 <clinit> 含 try-catch，求值器中止 → 整类保守跳过
            refresher.refresh(List.of(badCls, goodCls));

            writeStatic(badCls, "safe", 10);

            compiler.publishV2(badClass, badV2);
            compiler.publishV2(goodClass, goodV2);
            refresher.refresh(List.of(badCls, goodCls));

            assertEquals(10, readInt(badCls, "safe"),
                    "求值中止的类应保守跳过，不覆盖运行期值");
            assertEquals("g2", readStatic(goodCls, "label"),
                    "同批其它可求值类仍应正常刷新");
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static StaticFieldRefresher refresher(TestClassCompiler compiler, boolean resetStatics) {
        return new StaticFieldRefresher(List.of(compiler.watchRoot()), resetStatics);
    }

    private static Path newPath(Path tempDir, String child) {
        return tempDir.resolve(child);
    }

    private static String uniqueClassName(String base) {
        return "lab.watt.hotreload.generated.sf." + base + "_" + Long.toHexString(System.nanoTime());
    }

    private static String classSource(String className, String body) {
        int dot = className.lastIndexOf('.');
        String pkg = className.substring(0, dot);
        String simple = className.substring(dot + 1);
        return "package " + pkg + ";\n\n"
                + "public class " + simple + " {\n"
                + body
                + "}\n";
    }

    private static Object readStatic(Class<?> cls, String name) throws Exception {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static int readInt(Class<?> cls, String name) throws Exception {
        Object value = readStatic(cls, name);
        return ((Number) value).intValue();
    }

    private static void writeStatic(Class<?> cls, String name, Object value) throws Exception {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
