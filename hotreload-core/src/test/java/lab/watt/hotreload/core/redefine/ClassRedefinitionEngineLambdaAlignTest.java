package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lambda 槽位对齐集成测试（JUnit5 + TestClassCompiler + FakeInstrumentation）：
 * v1 同一方法内两个 lambda（a、b），v2 删除第一个（保留 b）；
 * 断言提交字节中旧槽位仍存在、b 的实现未串位、invokedynamic 句柄指向旧 b 槽位；
 * 无法读取旧字节且槽位不一致时保守跳过并提示重启。
 */
class ClassRedefinitionEngineLambdaAlignTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 删除第一个 lambda：槽位对齐 + 孤儿兜底桩
    // ------------------------------------------------------------------

    @Test
    void alignsShiftedLambdaSlotsAndEmitsOrphanStub() throws Exception {
        String pkg = uniquePackage("lambda-delete");
        String host = pkg + ".LambdaHost";
        String v1 = source(pkg,
                "        Supplier<String> a = () -> \"a\";\n"
                        + "        Supplier<String> b = () -> \"b\";\n"
                        + "        return which == 0 ? a : b;\n");
        String v2 = source(pkg,
                "        Supplier<String> b = () -> \"b\";\n"
                        + "        return b;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("lambda-delete"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            byte[] v1Bytes = readClassBytes(hostClass, host);

            Map<String, Set<String>> oldConstants = lambdaStringConstants(v1Bytes);
            String oldASlot = slotWithConstant(oldConstants, "a");
            String oldBSlot = slotWithConstant(oldConstants, "b");
            assertNotNull(oldASlot, "v1 应包含返回 \"a\" 的 lambda 槽位: " + oldConstants);
            assertNotNull(oldBSlot, "v1 应包含返回 \"b\" 的 lambda 槽位: " + oldConstants);
            assertFalse(oldASlot.equals(oldBSlot), "v1 应有两个不同的 lambda 槽位");
            Map<String, String> oldDescriptors = methodDescriptors(v1Bytes);

            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(host));

            assertTrue(result.failed().isEmpty(), result.failed().toString());
            assertTrue(result.skipped().isEmpty(), result.skipped().toString());
            assertEquals(List.of(hostClass), result.redefined());
            ClassDefinition definition = fake.definitions().stream()
                    .filter(d -> d.getDefinitionClass() == hostClass)
                    .findFirst()
                    .orElse(null);
            assertNotNull(definition, "宿主类应提交重定义");
            byte[] submitted = definition.getDefinitionClassFile();

            // 旧槽位名集合应完全保留（被删 lambda 的槽位由兜底桩占位）
            Map<String, Set<String>> newConstants = lambdaStringConstants(submitted);
            assertEquals(oldConstants.keySet(), newConstants.keySet(),
                    "提交字节应保留全部旧 lambda 槽位名");
            assertEquals(oldDescriptors.get(oldASlot), methodDescriptors(submitted).get(oldASlot),
                    "孤儿兜底桩描述符应与旧槽位一致");
            assertEquals(oldDescriptors.get(oldBSlot), methodDescriptors(submitted).get(oldBSlot),
                    "重命名后的 b 实现描述符应与旧槽位一致");

            // b 的实现未串位：包含常量 "b" 的 lambda 方法必须是旧 b 槽位
            assertTrue(newConstants.get(oldBSlot).contains("b"),
                    "旧 b 槽位的方法体应保留常量 \"b\": " + newConstants);
            Set<String> methodsWithB = new HashSet<>();
            for (Map.Entry<String, Set<String>> entry : newConstants.entrySet()) {
                if (entry.getValue().contains("b")) {
                    methodsWithB.add(entry.getKey());
                }
            }
            assertEquals(Set.of(oldBSlot), methodsWithB, "b 的实现不得串到其它槽位");

            // 被删 lambda 的旧槽位是安全兜底桩：不含旧常量 "a"
            assertFalse(newConstants.get(oldASlot).contains("a"),
                    "孤儿槽位不应包含已删除 lambda 的常量: " + newConstants);

            // 新 invokedynamic 句柄应指向旧 b 槽位
            assertEquals(Set.of(oldBSlot), lambdaImplHandleNames(submitted, internal(host)),
                    "新 invokedynamic 的 lambda 实现句柄应改写为旧 b 槽位");
            // 重写后结构与旧类一致，可被安全门放行
            assertEquals(AnonymousClassDriftResolver.snapshot(hostClass),
                    AnonymousClassDriftResolver.parse(submitted),
                    "重写后字节结构应与旧类一致");
        }
    }

    // ------------------------------------------------------------------
    // 2) 旧字节从类加载时的 digest 缓存读取（dev 快照目录被原地覆盖、resource 读不到旧字节）：
    //    仍能按指纹对齐顺移槽位，不跳过
    // ------------------------------------------------------------------

    @Test
    void alignsShiftedLambdaSlotsUsingCachedOldBytesWhenResourceOverwritten() throws Exception {
        String pkg = uniquePackage("lambda-digest");
        String host = pkg + ".LambdaHost";
        String v1 = source(pkg,
                "        Supplier<String> a = () -> \"a\";\n"
                        + "        Supplier<String> b = () -> \"b\";\n"
                        + "        return which == 0 ? a : b;\n");
        String v2 = source(pkg,
                "        Supplier<String> b = () -> \"b\";\n"
                        + "        return b;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("lambda-digest"))) {
            compiler.compileV1(host, v1);
            Class<?> v1Loaded = compiler.loadV1(host);
            byte[] v1Bytes = readClassBytes(v1Loaded, host);
            assertNotNull(v1Bytes);

            // resource 不提供旧字节（模拟 dev-classes 被新字节原地覆盖）
            NoResourceLoader loader = new NoResourceLoader(
                    ClassRedefinitionEngineLambdaAlignTest.class.getClassLoader());
            Class<?> hostClass = loader.define(host, v1Bytes);

            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            // 模拟类加载时 transformer 缓存原始字节
            fake.fireTransform(loader, internal(host), null,
                    watchRootDomain(compiler.watchRoot()), v1Bytes);

            RedefinitionResult result = engine.redefine(List.of(host));

            assertTrue(result.failed().isEmpty(), result.failed().toString());
            assertTrue(result.skipped().isEmpty(), result.skipped().toString());
            assertEquals(List.of(hostClass), result.redefined(),
                    "有旧字节缓存时应完成槽位对齐并重定义: " + result.failureHints());
            ClassDefinition definition = fake.definitions().stream()
                    .filter(d -> d.getDefinitionClass() == hostClass)
                    .findFirst()
                    .orElse(null);
            assertNotNull(definition, "应提交重定义");
            Map<String, Set<String>> oldConstants = lambdaStringConstants(v1Bytes);
            String oldASlot = slotWithConstant(oldConstants, "a");
            String oldBSlot = slotWithConstant(oldConstants, "b");
            Map<String, Set<String>> newConstants = lambdaStringConstants(definition.getDefinitionClassFile());
            assertEquals(Set.of(oldASlot, oldBSlot), newConstants.keySet(),
                    "提交字节应保留全部旧 lambda 槽位名");
            assertTrue(newConstants.get(oldBSlot).contains("b"), "旧 b 槽位应保留真实实现");
            assertFalse(newConstants.get(oldASlot).contains("a"), "已删除 lambda 的旧槽位应由兜底桩占位");
        }
    }

    // ------------------------------------------------------------------
    // 3) 无法确定映射（读不到旧实现字节且新旧槽位不一致）：跳过 + 重启 hint
    // ------------------------------------------------------------------

    @Test
    void skipsWhenOldBytesUnavailableAndLambdaSlotsDiffer() throws Exception {
        String pkg = uniquePackage("lambda-skip");
        String host = pkg + ".LambdaHost";
        String v1 = source(pkg,
                "        Supplier<String> a = () -> \"a\";\n"
                        + "        Supplier<String> b = () -> \"b\";\n"
                        + "        return which == 0 ? a : b;\n");
        String v2 = source(pkg,
                "        Supplier<String> b = () -> \"b\";\n"
                        + "        return b;\n");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("lambda-skip"))) {
            compiler.compileV1(host, v1);
            Class<?> v1Loaded = compiler.loadV1(host);
            byte[] v1Bytes = readClassBytes(v1Loaded, host);
            assertNotNull(v1Bytes);

            // 用不提供 class 资源字节的类加载器定义旧类，模拟原地编译覆盖旧字节的真实场景
            NoResourceLoader loader = new NoResourceLoader(
                    ClassRedefinitionEngineLambdaAlignTest.class.getClassLoader());
            Class<?> hostClass = loader.define(host, v1Bytes);

            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(host));

            assertTrue(result.redefined().isEmpty(), "无法确定映射时不得提交重定义");
            assertTrue(fake.definitions().isEmpty(), "无法确定映射时不得调用 redefineClasses");
            assertTrue(result.skipped().contains(host), result.skipped().toString());
            assertTrue(result.failureHints().stream()
                            .anyMatch(h -> h.contains("重启") && h.contains("Lambda")),
                    "应给出包含重启的 Lambda 槽位映射失败 hint: " + result.failureHints());
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static String source(String pkg, String body) {
        return "package " + pkg + ";\n\n"
                + "import java.util.function.Supplier;\n\n"
                + "public class LambdaHost {\n"
                + "    public Supplier<String> pair(int which) {\n"
                + body
                + "    }\n"
                + "}\n";
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.lambda." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static String internal(String className) {
        return className.replace('.', '/');
    }

    private static java.security.ProtectionDomain watchRootDomain(Path root) throws Exception {
        java.security.CodeSource codeSource =
                new java.security.CodeSource(root.toUri().toURL(), (java.security.cert.Certificate[]) null);
        return new java.security.ProtectionDomain(codeSource, null);
    }

    private static byte[] readClassBytes(Class<?> cls, String className) throws IOException {
        try (InputStream in = cls.getClassLoader().getResourceAsStream(internal(className) + ".class")) {
            assertNotNull(in, "应能读取旧类字节: " + className);
            return in.readAllBytes();
        }
    }

    private static String slotWithConstant(Map<String, Set<String>> constants, String value) {
        for (Map.Entry<String, Set<String>> entry : constants.entrySet()) {
            if (entry.getValue().contains(value)) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * 读取所有 lambda$ 方法的字符串常量。
     */
    private static Map<String, Set<String>> lambdaStringConstants(byte[] classBytes) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!name.startsWith("lambda$")) {
                    return null;
                }
                Set<String> constants = new LinkedHashSet<>();
                result.put(name, constants);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof String text) {
                            constants.add(text);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return result;
    }

    private static Map<String, String> methodDescriptors(byte[] classBytes) {
        Map<String, String> result = new HashMap<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                result.put(name, descriptor);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return result;
    }

    private static Set<String> lambdaImplHandleNames(byte[] classBytes, String hostInternal) {
        Set<String> names = new LinkedHashSet<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInvokeDynamicInsn(String indyName, String indyDesc, Handle bsm,
                                                       Object... bsmArgs) {
                        if (bsmArgs == null) {
                            return;
                        }
                        for (Object arg : bsmArgs) {
                            if (arg instanceof Handle handle
                                    && hostInternal.equals(handle.getOwner())
                                    && handle.getTag() >= Opcodes.H_INVOKEVIRTUAL
                                    && handle.getName().startsWith("lambda$")) {
                                names.add(handle.getName());
                            }
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return names;
    }

    /**
     * 不提供 class 资源字节的类加载器，用于模拟旧字节不可读。
     */
    private static final class NoResourceLoader extends ClassLoader {

        NoResourceLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            return null;
        }
    }
}
