package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JdkProxyRegenerator} 单测：判定/接口集比较/生成字节校验等纯逻辑，
 * 以及接口层级变化时跳过并给 hint、生成失败隔离（不抛出、无副作用）。
 */
class JdkProxyRegeneratorTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 纯逻辑：判定与接口集比较
    // ------------------------------------------------------------------

    @Test
    void decideRegeneratesWhenInterfaceSetUnchanged() {
        assertEquals(JdkProxyRegenerator.Decision.REGENERATE,
                JdkProxyRegenerator.decide(true, true,
                        List.of("pkg.IfaceA", "pkg.IfaceB"), List.of("pkg.IfaceB", "pkg.IfaceA"), true),
                "接口集相同（忽略顺序）且生成器可用 -> 可重生成");
        assertEquals(JdkProxyRegenerator.Decision.SKIP_NOT_AFFECTED,
                JdkProxyRegenerator.decide(true, false,
                        List.of("pkg.IfaceA"), List.of("pkg.IfaceA"), true));
        assertEquals(JdkProxyRegenerator.Decision.SKIP_NOT_PROXY,
                JdkProxyRegenerator.decide(false, true,
                        List.of("pkg.IfaceA"), List.of("pkg.IfaceA"), true));
        assertEquals(JdkProxyRegenerator.Decision.SKIP_GENERATOR_UNAVAILABLE,
                JdkProxyRegenerator.decide(true, true,
                        List.of("pkg.IfaceA"), List.of("pkg.IfaceA"), false));
    }

    @Test
    void decideSkipsWhenInterfaceSetChanged() {
        assertEquals(JdkProxyRegenerator.Decision.SKIP_INTERFACE_CHANGED,
                JdkProxyRegenerator.decide(true, true,
                        List.of("pkg.IfaceA"), List.of("pkg.IfaceA", "pkg.IfaceB"), true),
                "新增被代理接口 -> 接口集变化，无法 redefine");
        assertEquals(JdkProxyRegenerator.Decision.SKIP_INTERFACE_CHANGED,
                JdkProxyRegenerator.decide(true, true,
                        List.of("pkg.IfaceA", "pkg.IfaceB"), List.of("pkg.IfaceA"), true),
                "移除被代理接口 -> 接口集变化，无法 redefine");
    }

    @Test
    void interfaceSetHelpersIgnoreOrderAndDuplicates() {
        assertTrue(JdkProxyRegenerator.interfaceSetsEqual(List.of("a.B", "a.A"), List.of("a.A", "a.B")));
        assertTrue(JdkProxyRegenerator.interfaceSetsEqual(List.of("a.A", "a.A"), List.of("a.A")));
        assertTrue(JdkProxyRegenerator.interfaceSetsEqual(List.of(), List.of()));
        assertFalse(JdkProxyRegenerator.interfaceSetsEqual(List.of("a.A"), List.of("a.A", "a.B")));
        assertFalse(JdkProxyRegenerator.interfaceSetsEqual(List.of("a.A"), List.of()));
        assertTrue(JdkProxyRegenerator.interfaceNames(new Class<?>[]{Runnable.class, java.io.Serializable.class})
                .equals(List.of("java.io.Serializable", "java.lang.Runnable")));
        assertTrue(JdkProxyRegenerator.interfaceNames(null).isEmpty());
    }

    // ------------------------------------------------------------------
    // 生成的代理字节校验
    // ------------------------------------------------------------------

    @Test
    void generatedBytesCompatibilityChecksNameAndInterfaces() {
        byte[] generated = minimalClass("jdk/proxy2/$Proxy9", "java/lang/reflect/Proxy",
                new String[]{"pkg/IfaceA", "pkg/IfaceB"});
        assertTrue(JdkProxyRegenerator.isCompatibleGeneratedProxy("jdk.proxy2.$Proxy9",
                List.of("pkg.IfaceB", "pkg.IfaceA"), generated));
        assertFalse(JdkProxyRegenerator.isCompatibleGeneratedProxy("jdk.proxy2.$Proxy8",
                List.of("pkg.IfaceA", "pkg.IfaceB"), generated), "类名不一致不能替换");
        assertFalse(JdkProxyRegenerator.isCompatibleGeneratedProxy("jdk.proxy2.$Proxy9",
                List.of("pkg.IfaceA"), generated), "接口集不一致不能替换");
        assertFalse(JdkProxyRegenerator.isCompatibleGeneratedProxy("jdk.proxy2.$Proxy9",
                List.of("pkg.IfaceA", "pkg.IfaceB"), new byte[]{1, 2, 3}), "无法解析的字节视为不兼容");
        assertFalse(JdkProxyRegenerator.isCompatibleGeneratedProxy("jdk.proxy2.$Proxy9",
                List.of("pkg.IfaceA", "pkg.IfaceB"), null));
    }

    // ------------------------------------------------------------------
    // 真实 JDK 代理：受影响判断 + 失败隔离 + 接口层级变化跳过
    // ------------------------------------------------------------------

    @Test
    void affectedProxyAndFailureIsolation() throws Exception {
        String pkg = "lab.watt.hotreload.generated.proxy" + Long.toHexString(System.nanoTime());
        String ifaceName = pkg + ".ProxyTarget";
        String source = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "    default String hello() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("proxy-isolation"))) {
            compiler.compileV1(ifaceName, source);
            Class<?> iface = compiler.loadV1(ifaceName);
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    (p, method, args) -> "stub");
            Class<?> proxyClass = proxy.getClass();
            String proxyName = proxyClass.getName();

            assertTrue(JdkProxyRegenerator.isJdkProxyClass(proxyClass));
            assertFalse(JdkProxyRegenerator.isJdkProxyClass(iface));
            assertFalse(JdkProxyRegenerator.isJdkProxyClass(null));
            assertTrue(JdkProxyRegenerator.isAffectedProxy(proxyClass, Set.of(ifaceName)));
            assertFalse(JdkProxyRegenerator.isAffectedProxy(proxyClass, Set.of("other.Iface")));
            assertFalse(JdkProxyRegenerator.isAffectedProxy(iface, Set.of(ifaceName)));

            FakeInstrumentation fake = new FakeInstrumentation(iface, proxyClass);
            Map<String, List<String>> proxyBefore = Map.of(proxyName,
                    JdkProxyRegenerator.interfaceNames(proxyClass.getInterfaces()));
            Map<String, List<String>> hierarchyBefore = Map.of(ifaceName, List.of());

            JdkProxyRegenerator.Outcome outcome = new JdkProxyRegenerator(fake.proxy())
                    .regenerate(new Class<?>[]{iface, proxyClass}, List.of(iface), proxyBefore, hierarchyBefore);

            // 生成能力可能因 JDK/模块开放情况可用或不可用，但两条路径都不能抛异常、不能丢掉已重定义接口
            if (outcome.regenerated().contains(proxyName)) {
                assertTrue(outcome.hints().isEmpty(), outcome.hints().toString());
                assertEquals(1, fake.definitions().size());
                ClassDefinition definition = fake.definitions().get(0);
                assertEquals(proxyClass, definition.getDefinitionClass());
                assertTrue(JdkProxyRegenerator.isCompatibleGeneratedProxy(proxyName,
                        JdkProxyRegenerator.interfaceNames(proxyClass.getInterfaces()),
                        definition.getDefinitionClassFile()));
            } else {
                assertTrue(outcome.skipped().contains(proxyName), "应记录被跳过的代理类");
                assertTrue(fake.definitions().isEmpty(), "失败时不得调用 redefineClasses");
                assertTrue(outcome.hints().stream().anyMatch(h -> h.contains(proxyName) && h.contains("重启")),
                        "失败应给出重启 hint: " + outcome.hints());
            }
        }
    }

    @Test
    void affectedProxyIsSkippedWithHintWhenInterfaceHierarchyChanged() throws Exception {
        String pkg = "lab.watt.hotreload.generated.proxy" + Long.toHexString(System.nanoTime());
        String ifaceName = pkg + ".ProxyTarget";
        String source = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("proxy-hierarchy"))) {
            compiler.compileV1(ifaceName, source);
            Class<?> iface = compiler.loadV1(ifaceName);
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    (p, method, args) -> "stub");
            Class<?> proxyClass = proxy.getClass();
            String proxyName = proxyClass.getName();

            FakeInstrumentation fake = new FakeInstrumentation(iface, proxyClass);
            Map<String, List<String>> proxyBefore = Map.of(proxyName,
                    JdkProxyRegenerator.interfaceNames(proxyClass.getInterfaces()));
            // 模拟重定义后接口新增父接口（重定义前快照与当前不一致）
            Map<String, List<String>> hierarchyBefore = Map.of(ifaceName, List.of("some.OtherInterface"));

            JdkProxyRegenerator.Outcome outcome = new JdkProxyRegenerator(fake.proxy())
                    .regenerate(new Class<?>[]{iface, proxyClass}, List.of(iface), proxyBefore, hierarchyBefore);

            assertEquals(List.of(proxyName), outcome.skipped());
            assertTrue(outcome.regenerated().isEmpty());
            assertTrue(fake.definitions().isEmpty(), "接口集变化时不得尝试 redefine 代理类");
            assertTrue(outcome.hints().stream().anyMatch(h -> h.contains(proxyName) && h.contains("重启")
                    && h.contains("接口集合已变化")), outcome.hints().toString());
        }
    }

    @Test
    void nonInterfaceRedefinitionDoesNotTouchProxies() throws Exception {
        String pkg = "lab.watt.hotreload.generated.proxy" + Long.toHexString(System.nanoTime());
        String ifaceName = pkg + ".ProxyTarget";
        String source = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("proxy-non-interface"))) {
            compiler.compileV1(ifaceName, source);
            Class<?> iface = compiler.loadV1(ifaceName);
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    (p, method, args) -> "stub");
            Class<?> proxyClass = proxy.getClass();
            FakeInstrumentation fake = new FakeInstrumentation(iface, proxyClass);
            JdkProxyRegenerator.Outcome outcome = new JdkProxyRegenerator(fake.proxy())
                    .regenerate(new Class<?>[]{iface, proxyClass}, List.of(String.class), Map.of(), Map.of());
            assertTrue(outcome.regenerated().isEmpty());
            assertTrue(outcome.skipped().isEmpty());
            assertTrue(outcome.hints().isEmpty());
            assertTrue(fake.definitions().isEmpty());
        }
    }

    @Test
    void generateProxyBytesNeverThrowsAndReturnsCompatibleBytesWhenSupported() throws Exception {
        String pkg = "lab.watt.hotreload.generated.proxy" + Long.toHexString(System.nanoTime());
        String ifaceName = pkg + ".ProxyTarget";
        String source = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("proxy-generate"))) {
            compiler.compileV1(ifaceName, source);
            Class<?> iface = compiler.loadV1(ifaceName);
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    (p, method, args) -> "stub");
            Class<?> proxyClass = proxy.getClass();
            byte[] bytes = new JdkProxyRegenerator(null).generateProxyBytes(proxyClass);
            if (bytes != null) {
                assertTrue(JdkProxyRegenerator.isCompatibleGeneratedProxy(proxyClass.getName(),
                        JdkProxyRegenerator.interfaceNames(proxyClass.getInterfaces()), bytes),
                        "若成功生成，类名与接口集必须与原代理一致");
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static byte[] minimalClass(String internalName, String superName, String[] interfaces) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null, superName, interfaces);
        writer.visitEnd();
        return writer.toByteArray();
    }
}
