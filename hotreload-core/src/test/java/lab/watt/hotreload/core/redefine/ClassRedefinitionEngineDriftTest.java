package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClassRedefinitionEngine} 集成测试（动态代理 stub 的 Instrumentation，不加载真实 agent）：
 * 验证引擎对匿名内部类序号漂移的跳/迁移行为、宿主引用改写、歧义时整组跳过不崩，
 * 以及 JDK 代理重生成失败不影响主重定义结果。
 */
class ClassRedefinitionEngineDriftTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 删除首个匿名类造成漂移：引擎自动迁移旧 $2 并改写宿主引用
    // ------------------------------------------------------------------

    @Test
    void engineMigratesDriftedAnonymousClassAndRewritesHostReferences() throws Exception {
        String pkg = uniquePackage("engine-delete");
        String host = pkg + ".DriftOuter";
        String v1 = outerSource(pkg, """
                    public Object first() {
                        return new A() {
                            public String tag() {
                                return "a1";
                            }
                        };
                    }

                    public Object second() {
                        return new B() {
                            public int code() {
                                return 1;
                            }
                        };
                    }
                """);
        String v2 = outerSource(pkg, """
                    public Object first() {
                        return null;
                    }

                    public Object second() {
                        return new B() {
                            public int code() {
                                return 2;
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("engine-delete"))) {
            compiler.compileV1(host, v1);
            Class<?> outerV1 = compiler.loadV1(host);
            Class<?> anon1 = compiler.loadV1(host + "$1");
            Class<?> anon2 = compiler.loadV1(host + "$2");
            clearClassFiles(compiler.watchRoot());
            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(outerV1, anon1, anon2);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            // 模拟真实事件：宿主与新命名的 $1 文件变化；旧 $2 的 class 文件已删除不在批次里
            RedefinitionResult result = engine.redefine(List.of(host, host + "$1"));

            assertTrue(result.failed().isEmpty(), result.failed().toString());
            assertEquals(Set.of(outerV1, anon2), new HashSet<>(result.redefined()),
                    "宿主与漂移后承载 B 内容的旧 $2 应被重定义；被删除的旧 $1 不应被重定义");
            assertTrue(result.skipped().contains(host + "$1"), result.skipped().toString());
            assertTrue(result.failureHints().stream()
                            .anyMatch(h -> h.contains(host + "$1") && h.contains("重启")),
                    "被删除的旧匿名类应给出重启 hint: " + result.failureHints());

            ClassDefinition anon2Definition = definitionFor(fake, anon2);
            assertNotNull(anon2Definition, "旧 $2 应提交新 $1 的字节（改名后）");
            ClassReader anon2Reader = new ClassReader(anon2Definition.getDefinitionClassFile());
            assertEquals(internal(host + "$2"), anon2Reader.getClassName());
            assertEquals(List.of(internal(host + "$B")), Arrays.asList(anon2Reader.getInterfaces()));
            assertEquals(AnonymousClassDriftResolver.snapshot(anon2),
                    AnonymousClassDriftResolver.parse(anon2Definition.getDefinitionClassFile()),
                    "改名后字节结构应与旧 $2 一致");

            ClassDefinition hostDefinition = definitionFor(fake, outerV1);
            assertNotNull(hostDefinition);
            assertEquals(List.of(host + "$2"), newTypes(hostDefinition.getDefinitionClassFile(), "second"),
                    "宿主 v2 里对 新$1 的引用应改写为旧 $2");
            assertTrue(collectReferencedClasses(hostDefinition.getDefinitionClassFile())
                            .contains(internal(host + "$2")),
                    "宿主字节应引用旧 $2 而非新 $1");
        }
    }

    // ------------------------------------------------------------------
    // 2) 无法唯一映射：整组跳过、不提交任何定义、给 hint，不崩
    // ------------------------------------------------------------------

    @Test
    void engineSkipsWholeGroupWhenDriftMappingIsAmbiguous() throws Exception {
        String pkg = uniquePackage("engine-ambiguous");
        String host = pkg + ".DriftOuter";
        String v1 = outerSource(pkg, """
                    public Object first() {
                        return new A() {
                            public String tag() {
                                return "a1";
                            }
                        };
                    }

                    public Object second() {
                        return new B() {
                            public int code() {
                                return 1;
                            }
                        };
                    }
                """);
        String v2 = outerSource(pkg, """
                    public Object first() {
                        return new C() {
                            public void ping() {
                            }
                        };
                    }

                    public Object second() {
                        return new A() {
                            public String tag() {
                                return "a1";
                            }
                        };
                    }

                    public Object third() {
                        return new B() {
                            public int code() {
                                return 1;
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("engine-ambiguous"))) {
            compiler.compileV1(host, v1);
            Class<?> outerV1 = compiler.loadV1(host);
            Class<?> anon1 = compiler.loadV1(host + "$1");
            Class<?> anon2 = compiler.loadV1(host + "$2");
            clearClassFiles(compiler.watchRoot());
            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(outerV1, anon1, anon2);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(host, host + "$1", host + "$2"));

            assertTrue(result.redefined().isEmpty(), "歧义时整组跳过");
            assertTrue(fake.definitions().isEmpty(), "歧义时不得调用 redefineClasses");
            assertTrue(result.skipped().containsAll(List.of(host, host + "$1", host + "$2")),
                    result.skipped().toString());
            assertTrue(result.failureHints().stream()
                            .anyMatch(h -> h.contains("无法唯一映射") && h.contains("重启")),
                    result.failureHints().toString());
        }
    }

    // ------------------------------------------------------------------
    // 3) 接口重定义后的代理重生成：失败隔离，不影响已重定义接口
    // ------------------------------------------------------------------

    @Test
    void proxyRegenerationFailureDoesNotAffectRedefinedInterface() throws Exception {
        String pkg = uniquePackage("engine-proxy");
        String ifaceName = pkg + ".ProxyTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "    default String hello() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public interface ProxyTarget {\n"
                + "    String greet();\n"
                + "    default String hello() {\n"
                + "        return \"v2\";\n"
                + "    }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("engine-proxy"))) {
            compiler.compileV1(ifaceName, v1);
            Class<?> iface = compiler.loadV1(ifaceName);
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    (p, method, args) -> "stub");
            Class<?> proxyClass = proxy.getClass();
            String proxyName = proxyClass.getName();

            clearClassFiles(compiler.watchRoot());
            compiler.publishV2(ifaceName, v2);

            FakeInstrumentation fake = new FakeInstrumentation(iface, proxyClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(ifaceName));

            assertTrue(result.redefined().contains(iface), "已重定义的接口必须保留在结果里");
            assertFalse(result.redefined().contains(proxyClass));
            assertTrue(result.failed().isEmpty(), result.failed().toString());

            List<ClassDefinition> definitions = fake.definitions();
            assertTrue(definitions.stream().anyMatch(d -> d.getDefinitionClass() == iface));
            ClassDefinition proxyDefinition = definitions.stream()
                    .filter(d -> d.getDefinitionClass() == proxyClass).findFirst().orElse(null);
            if (proxyDefinition == null) {
                // 常规 JDK 17 未开放 java.lang.reflect 时：失败只告警 + hint，不影响主结果
                assertTrue(result.failureHints().stream()
                                .anyMatch(h -> h.contains(proxyName) && h.contains("重启")),
                        "代理未重生成时应有重启 hint: " + result.failureHints());
            } else {
                assertTrue(JdkProxyRegenerator.isCompatibleGeneratedProxy(proxyName,
                        JdkProxyRegenerator.interfaceNames(proxyClass.getInterfaces()),
                        proxyDefinition.getDefinitionClassFile()));
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.drift." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static String outerSource(String pkg, String body) {
        return "package " + pkg + ";\n\n"
                + "public class DriftOuter {\n"
                + "    public interface A { String tag(); }\n"
                + "    public interface B { int code(); }\n"
                + "    public interface C { void ping(); }\n\n"
                + body
                + "}\n";
    }

    private static void clearClassFiles(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> classFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".class"))
                    .collect(Collectors.toList());
            for (Path path : classFiles) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static ClassDefinition definitionFor(FakeInstrumentation fake, Class<?> cls) {
        return fake.definitions().stream()
                .filter(definition -> definition.getDefinitionClass() == cls)
                .findFirst()
                .orElse(null);
    }

    private static String internal(String className) {
        return className.replace('.', '/');
    }

    private static Set<String> collectReferencedClasses(byte[] classBytes) {
        Set<String> refs = new HashSet<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                              String[] interfaces) {
                if (superName != null) {
                    refs.add(superName);
                }
                if (interfaces != null) {
                    refs.addAll(Arrays.asList(interfaces));
                }
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (name != null) {
                    refs.add(name);
                }
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        refs.add(type);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                                boolean isInterface) {
                        refs.add(owner);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG);
        return refs;
    }

    private static List<String> newTypes(byte[] classBytes, String methodName) {
        List<String> types = new ArrayList<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!methodName.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.NEW) {
                            types.add(type.replace('/', '.'));
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG);
        return types;
    }
}
