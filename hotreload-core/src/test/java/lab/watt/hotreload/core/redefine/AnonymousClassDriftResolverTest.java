package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.AnonymousClassDriftResolver.ClassStructure;
import lab.watt.hotreload.core.redefine.AnonymousClassDriftResolver.DriftPlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AnonymousClassDriftResolver} 与 {@link BytecodeNameRemapper} 单测：
 * 运行时编译 v1/v2 源码（v1 用 URLClassLoader 加载得到旧结构快照，v2 只读磁盘字节），
 * 验证匿名内部类序号漂移的映射计算、改名后字节结构、宿主引用改写、恒等映射、
 * 插入/重复结构导致的歧义跳过告警，以及 ASM 栈帧/指令引用的改名。
 */
class AnonymousClassDriftResolverTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 中间删除匿名类：序号漂移迁移 + 宿主引用改写
    // ------------------------------------------------------------------

    @Test
    void deletingMiddleAnonymousClassMigratesShiftedContentAndRewritesHost() throws Exception {
        String pkg = uniquePackage("delete");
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

                    public Object third() {
                        return new C() {
                            public void ping() {
                            }
                        };
                    }
                """);
        String v2 = outerSource(pkg, """
                    public Object first() {
                        return new A() {
                            public String tag() {
                                return "a2";
                            }
                        };
                    }

                    public Object second() {
                        return null;
                    }

                    public Object third() {
                        return new C() {
                            public void ping() {
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("delete"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2", "$3");

            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);
            assertEquals(Set.of(host + "$1", host + "$2"), newAnon.keySet(),
                    "v2 删除中间匿名类后应只有新 $1（A）与新 $2（C）");

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertFalse(plan.groupSkipped(), "中间删除可唯一映射，不应整组跳过");
            assertTrue(plan.hasDrift());

            // 映射：旧 $1(A) 恒等；旧 $3(C) -> 新 $2(C)；旧 $2(B) 被删除无法迁移
            assertEquals(host + "$1", plan.oldToNew().get(host + "$1"));
            assertEquals(host + "$2", plan.oldToNew().get(host + "$3"));
            assertEquals(Set.of(host + "$3"), plan.driftedOldNames());
            assertTrue(plan.isUnresolvedOld(host + "$2"));
            assertFalse(plan.isUnresolvedOld(host + "$3"));
            assertEquals(Map.of(host + "$1", host + "$1", host + "$2", host + "$3"), plan.newToOld());

            // 旧 $3 取新 $2 字节并改名为旧 $3：类名/接口/结构均对齐旧 Outer$3
            byte[] rewritten3 = plan.rewrittenBytesFor(host + "$3");
            assertNotNull(rewritten3);
            ClassReader rewrittenReader = new ClassReader(rewritten3);
            assertEquals(internal(host + "$3"), rewrittenReader.getClassName());
            assertEquals(List.of(internal(host + "$C")), Arrays.asList(rewrittenReader.getInterfaces()));
            assertEquals(oldStructures.get(host + "$3"), AnonymousClassDriftResolver.parse(rewritten3),
                    "改名后字节结构应与旧 Outer$3 快照一致");
            assertNull(plan.rewrittenBytesFor(host + "$1"), "恒等映射不需要改名");
            assertNotNull(plan.rewrittenBytesFor(host + "$3"));
            assertTrue(plan.rewrittenBytesFor(host + "$3").length > 0);

            // 旧 $2 被删除：给出跳过 + 重启 hint
            assertTrue(plan.hints().stream().anyMatch(h -> h.contains(host + "$2") && h.contains("重启")),
                    "删除旧匿名类应有 hint: " + plan.hints());

            // 宿主引用改写：v2 宿主里对 新$2（C）的引用改写为旧 $3
            byte[] hostV2 = allV2.get(host);
            assertTrue(collectReferencedClasses(hostV2).contains(internal(host + "$2")));
            byte[] hostRewritten = BytecodeNameRemapper.remap(hostV2, plan.hostReferenceRemap());
            Set<String> rewrittenRefs = collectReferencedClasses(hostRewritten);
            assertTrue(rewrittenRefs.contains(internal(host + "$3")), rewrittenRefs.toString());
            assertFalse(rewrittenRefs.contains(internal(host + "$2")), rewrittenRefs.toString());
            assertTrue(rewrittenRefs.contains(internal(host + "$1")), rewrittenRefs.toString());
            assertEquals(AnonymousClassDriftResolver.parse(hostV2),
                    AnonymousClassDriftResolver.parse(hostRewritten), "宿主结构不应因引用改写变化");
            // 方法体里 new 的目标：first() 仍是 $1，third() 由 新$2 改写为旧 $3
            assertEquals(List.of(host + "$1"), newTypes(hostRewritten, "first"));
            assertEquals(List.of(host + "$3"), newTypes(hostRewritten, "third"));
        }
    }

    // ------------------------------------------------------------------
    // 2) 交换两个匿名类：双向映射 + 双向引用互换
    // ------------------------------------------------------------------

    @Test
    void swappedAnonymousClassesProduceInverseMappingAndHostSwap() throws Exception {
        String pkg = uniquePackage("swap");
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
                        return new B() {
                            public int code() {
                                return 2;
                            }
                        };
                    }

                    public Object second() {
                        return new A() {
                            public String tag() {
                                return "a2";
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("swap"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2");
            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);
            assertEquals(Set.of(host + "$1", host + "$2"), newAnon.keySet());

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertFalse(plan.groupSkipped(), plan.hints().toString());
            assertEquals(Map.of(host + "$1", host + "$2", host + "$2", host + "$1"), plan.oldToNew());
            assertEquals(Map.of(host + "$2", host + "$1", host + "$1", host + "$2"), plan.newToOld());
            assertEquals(Set.of(host + "$1", host + "$2"), plan.driftedOldNames());

            // 旧 $1(A) 取新 $2(A) 字节改名：类名旧 $1、接口 A、结构等于旧快照
            byte[] rewritten1 = plan.rewrittenBytesFor(host + "$1");
            assertEquals(internal(host + "$1"), new ClassReader(rewritten1).getClassName());
            assertEquals(List.of(internal(host + "$A")), Arrays.asList(new ClassReader(rewritten1).getInterfaces()));
            assertEquals(oldStructures.get(host + "$1"), AnonymousClassDriftResolver.parse(rewritten1));
            // 旧 $2(B) 取新 $1(B) 字节改名
            byte[] rewritten2 = plan.rewrittenBytesFor(host + "$2");
            assertEquals(internal(host + "$2"), new ClassReader(rewritten2).getClassName());
            assertEquals(List.of(internal(host + "$B")), Arrays.asList(new ClassReader(rewritten2).getInterfaces()));
            assertEquals(oldStructures.get(host + "$2"), AnonymousClassDriftResolver.parse(rewritten2));

            // 宿主引用改写：新$1(B) -> 旧$2，新$2(A) -> 旧$1
            Map<String, String> remap = plan.hostReferenceRemap();
            assertEquals(internal(host + "$2"), remap.get(internal(host + "$1")));
            assertEquals(internal(host + "$1"), remap.get(internal(host + "$2")));
            byte[] hostRewritten = BytecodeNameRemapper.remap(allV2.get(host), remap);
            assertEquals(List.of(host + "$1"), newTypes(allV2.get(host), "first"));
            assertEquals(List.of(host + "$2"), newTypes(hostRewritten, "first"),
                    "新的 first() 创建 新$1(B)，应改写到旧 $2");
            assertEquals(List.of(host + "$1"), newTypes(hostRewritten, "second"),
                    "新的 second() 创建 新$2(A)，应改写到旧 $1");
        }
    }

    // ------------------------------------------------------------------
    // 3) 结构一致：不改名、不改写宿主
    // ------------------------------------------------------------------

    @Test
    void unchangedStructureKeepsIdentityMapping() throws Exception {
        String pkg = uniquePackage("identity");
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
                        return new A() {
                            public String tag() {
                                return "a2";
                            }
                        };
                    }

                    public Object second() {
                        return new B() {
                            public int code() {
                                return 2;
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("identity"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2");
            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertFalse(plan.groupSkipped());
            assertFalse(plan.hasDrift());
            assertEquals(Map.of(host + "$1", host + "$1", host + "$2", host + "$2"), plan.oldToNew());
            assertEquals(Map.of(host + "$1", host + "$1", host + "$2", host + "$2"), plan.newToOld());
            assertTrue(plan.rewrittenBytes().isEmpty(), "结构一致不应产生改名后的字节");
            assertTrue(plan.hostReferenceRemap().isEmpty(), "结构一致不需要改写宿主引用");
            assertTrue(plan.unresolvedOldNames().isEmpty());
            assertTrue(plan.addedNewNames().isEmpty());
            assertTrue(plan.hints().isEmpty(), plan.hints().toString());
        }
    }

    // ------------------------------------------------------------------
    // 4) 在已有匿名类之前插入新匿名类：重名冲突无法安全迁移 -> 整组跳过
    // ------------------------------------------------------------------

    @Test
    void insertionBeforeExistingAnonymousClassSkipsGroupWithRestartHint() throws Exception {
        String pkg = uniquePackage("insert");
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

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("insert"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2");
            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);
            assertEquals(Set.of(host + "$1", host + "$2", host + "$3"), newAnon.keySet());

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertTrue(plan.groupSkipped(), "新$1(C) 占用旧名且无迁移目标，必须整组跳过");
            assertTrue(plan.hints().stream().anyMatch(h -> h.contains("无法唯一映射") && h.contains("重启")),
                    plan.hints().toString());
            assertTrue(plan.oldToNew().isEmpty());
            assertTrue(plan.rewrittenBytes().isEmpty());
            assertTrue(plan.hostReferenceRemap().isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 5) 同结构重复导致匹配不唯一 -> 整组跳过并告警
    // ------------------------------------------------------------------

    @Test
    void ambiguousDuplicateStructuresSkipGroupWithHint() throws Exception {
        String pkg = uniquePackage("ambiguous");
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
                                return "a";
                            }
                        };
                    }

                    public Object third() {
                        return new A() {
                            public String tag() {
                                return "b";
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("ambiguous"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2");
            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);
            assertEquals(Set.of(host + "$1", host + "$2", host + "$3"), newAnon.keySet());

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertTrue(plan.groupSkipped());
            assertTrue(plan.hints().stream().anyMatch(h -> h.contains("匹配到多个新匿名类") && h.contains("重启")),
                    plan.hints().toString());
            assertTrue(plan.oldToNew().isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 6) 末尾新增匿名类：不影响已有恒等映射，只给新增 hint
    // ------------------------------------------------------------------

    @Test
    void appendedAnonymousClassReportsAddedHintWithoutBlocking() throws Exception {
        String pkg = uniquePackage("append");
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
                        return new A() {
                            public String tag() {
                                return "a2";
                            }
                        };
                    }

                    public Object second() {
                        return new B() {
                            public int code() {
                                return 2;
                            }
                        };
                    }

                    public Object third() {
                        return new C() {
                            public void ping() {
                            }
                        };
                    }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("append"))) {
            compiler.compileV1(host, v1);
            Map<String, ClassStructure> oldStructures = snapshotAnonymous(compiler, host, "$1", "$2");
            Map<String, byte[]> allV2 = compileAndReadV2(compiler, host, v2);
            Map<String, byte[]> newAnon = anonymousClassBytes(allV2, host);
            assertEquals(Set.of(host + "$1", host + "$2", host + "$3"), newAnon.keySet());

            DriftPlan plan = AnonymousClassDriftResolver.plan(host, oldStructures, newAnon);
            assertFalse(plan.groupSkipped());
            assertFalse(plan.hasDrift(), "新增在末尾，已有匿名类序号未漂移");
            assertEquals(Map.of(host + "$1", host + "$1", host + "$2", host + "$2"), plan.oldToNew());
            assertEquals(Set.of(host + "$3"), plan.addedNewNames());
            assertTrue(plan.rewrittenBytes().isEmpty());
            assertTrue(plan.hostReferenceRemap().isEmpty());
            assertTrue(plan.hints().stream().anyMatch(h -> h.contains(host + "$3") && h.contains("重启")),
                    plan.hints().toString());
        }
    }

    // ------------------------------------------------------------------
    // 7) 名称判定助手
    // ------------------------------------------------------------------

    @Test
    void nameHelpersRecognizeAnonymousClassPattern() {
        assertTrue(AnonymousClassDriftResolver.isAnonymousLike("p.Outer$1"));
        assertTrue(AnonymousClassDriftResolver.isAnonymousLike("p.Outer$12"));
        assertTrue(AnonymousClassDriftResolver.isAnonymousLike("p.Outer$1$2"));
        assertFalse(AnonymousClassDriftResolver.isAnonymousLike("p.Outer"));
        assertFalse(AnonymousClassDriftResolver.isAnonymousLike("p.Outer$Builder"));
        assertFalse(AnonymousClassDriftResolver.isAnonymousLike("p.Outer$1$Builder"));
        assertFalse(AnonymousClassDriftResolver.isAnonymousLike("$1"));
        assertFalse(AnonymousClassDriftResolver.isAnonymousLike(null));

        assertEquals("p.Outer", AnonymousClassDriftResolver.hostNameOf("p.Outer$12"));
        assertEquals("p.Outer$1", AnonymousClassDriftResolver.hostNameOf("p.Outer$1$2"));
        assertNull(AnonymousClassDriftResolver.hostNameOf("p.Outer"));
        assertNull(AnonymousClassDriftResolver.hostNameOf("p.Outer$Builder"));
        assertNull(AnonymousClassDriftResolver.hostNameOf("p.Outer$"));
        assertNull(AnonymousClassDriftResolver.hostNameOf(null));
    }

    // ------------------------------------------------------------------
    // 8) 改名器：指令 owner / 类型指令 / 栈帧 / 描述符中的内部名全部改写
    // ------------------------------------------------------------------

    @Test
    void remapperRewritesInstructionsAndStackMapFrames() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "pkg/RemapHost", null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "use",
                "(Lpkg/RemapHost$1;Z)Lpkg/RemapHost$1;", null, null);
        method.visitCode();
        method.visitVarInsn(Opcodes.ILOAD, 1);
        Label elseLabel = new Label();
        method.visitJumpInsn(Opcodes.IFEQ, elseLabel);
        method.visitTypeInsn(Opcodes.NEW, "pkg/RemapHost$1");
        method.visitInsn(Opcodes.DUP);
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, "pkg/RemapHost$1", "<init>", "(Lpkg/RemapHost;)V", false);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        method.visitLabel(elseLabel);
        method.visitFrame(Opcodes.F_FULL, 3,
                new Object[]{"pkg/RemapHost", "pkg/RemapHost$1", Opcodes.INTEGER}, 0, new Object[0]);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();

        Map<String, String> remap = Map.of("pkg/RemapHost$1", "pkg/RemapHost$7");
        byte[] remapped = BytecodeNameRemapper.remap(writer.toByteArray(), remap);

        List<String> frames = new ArrayList<>();
        List<String> typeInsns = new ArrayList<>();
        List<String> methodOwners = new ArrayList<>();
        List<String> descriptors = new ArrayList<>();
        new ClassReader(remapped).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                descriptors.add(descriptor);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
                        if (local != null) {
                            for (Object item : local) {
                                if (item instanceof String text) {
                                    frames.add(text);
                                }
                            }
                        }
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        typeInsns.add(type);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                                boolean isInterface) {
                        methodOwners.add(owner);
                        descriptors.add(descriptor);
                    }
                };
            }
        }, 0);

        assertEquals("(Lpkg/RemapHost$7;Z)Lpkg/RemapHost$7;", descriptors.get(0));
        assertEquals(List.of("pkg/RemapHost$7"), typeInsns);
        assertEquals(List.of("pkg/RemapHost$7"), methodOwners);
        assertTrue(descriptors.contains("(Lpkg/RemapHost;)V"), "未命中的描述符保持原样");
        assertTrue(frames.contains("pkg/RemapHost$7"), "栈帧中的匿名类类型应被改写: " + frames);
        assertFalse(frames.contains("pkg/RemapHost$1"), "栈帧中不应残留旧内部名: " + frames);
    }

    // ------------------------------------------------------------------
    // 编译 / 读取辅助
    // ------------------------------------------------------------------

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.drift." + base + Long.toHexString(System.nanoTime());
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

    /**
     * 加载 v1 匿名类并反射出结构快照；不存在的编号跳过。
     */
    private static Map<String, ClassStructure> snapshotAnonymous(TestClassCompiler compiler, String host,
                                                                  String... suffixes) throws Exception {
        Map<String, ClassStructure> result = new TreeMap<>();
        for (String suffix : suffixes) {
            try {
                Class<?> cls = compiler.loadV1(host + suffix);
                ClassStructure structure = AnonymousClassDriftResolver.snapshot(cls);
                assertNotNull(structure, "旧类结构快照不应失败: " + cls.getName());
                result.put(host + suffix, structure);
            } catch (ClassNotFoundException ignored) {
                // v1 没有这个编号的匿名类
            }
        }
        return result;
    }

    /**
     * 清掉 watchRoot 里 publishV1 遗留的 v1 字节码后编译 v2，使 watchRoot 只含 v2 产物，再读出全部字节。
     */
    private static Map<String, byte[]> compileAndReadV2(TestClassCompiler compiler, String host, String v2Source)
            throws IOException {
        clearClassFiles(compiler.watchRoot());
        compiler.publishV2(host, v2Source);
        return readAllClassFiles(compiler.watchRoot());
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

    private static Map<String, byte[]> readAllClassFiles(Path root) throws IOException {
        Map<String, byte[]> result = new LinkedHashMap<>();
        if (!Files.isDirectory(root)) {
            return result;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> files = stream.filter(Files::isRegularFile).collect(Collectors.toList());
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                if (!fileName.endsWith(".class")) {
                    continue;
                }
                String relative = root.relativize(file).toString().replace('\\', '/');
                String className = relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
                result.put(className, Files.readAllBytes(file));
            }
        }
        return result;
    }

    private static Map<String, byte[]> anonymousClassBytes(Map<String, byte[]> allBytes, String host) {
        Map<String, byte[]> result = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : allBytes.entrySet()) {
            String name = entry.getKey();
            if (host.equals(AnonymousClassDriftResolver.hostNameOf(name))) {
                result.put(name, entry.getValue());
            }
        }
        return result;
    }

    private static String internal(String className) {
        return className.replace('.', '/');
    }

    /**
     * 收集类文件里引用的全部内部类名（类头、InnerClasses、类型指令、方法/字段 owner）。
     */
    private static Set<String> collectReferencedClasses(byte[] classBytes) {
        Set<String> refs = new TreeSet<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                              String[] interfaces) {
                if (superName != null) {
                    refs.add(superName);
                }
                if (interfaces != null) {
                    Collections.addAll(refs, interfaces);
                }
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (name != null) {
                    refs.add(name);
                }
                if (outerName != null) {
                    refs.add(outerName);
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

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        refs.add(owner);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG);
        return refs;
    }

    /**
     * 收集指定方法里 NEW 指令创建的类（内部名）。
     */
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
