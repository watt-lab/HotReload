package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.RemovedMemberReaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RemovedMemberReaders} 单测：覆盖 plan 3.5 的 8 类场景（编译 v1/v2 多类夹具）。
 */
class RemovedMemberReadersTest {

    @TempDir
    Path tempDir;

    // 1) 删除 public 方法且外部类调用 → hits 拒绝
    @Test
    void deletePublicMethodWithExternalReaderHits() throws Exception {
        String pkg = uniquePackage("rmr-hits");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public String value() { return \"v1\"; }\n"
                + "}\n"
                + "class Reader {\n"
                + "    String read(Target t) { return t.value(); }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public String other() { return \"v2\"; }\n"
                + "}\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, reader, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, reader, v2b);
        assertTrue(analyze(target, pre, post, Set.of(target)).dangerous(internal(target)),
                "删除 public 方法被外部读者引用应 hits 拒绝");
    }

    // 2) 删除 private 方法仅 Nest 内调用 → 允许
    @Test
    void deletePrivateMethodOnlyNestCallAllowed() throws Exception {
        String pkg = uniquePackage("rmr-nest");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    private String secret() { return \"s\"; }\n"
                + "    public String call() { return secret(); }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public String call() { return \"v2\"; }\n"
                + "}\n";
        Map<String, byte[]> v1b = compileV1(target, v1);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, null, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, null, v2b);
        assertFalse(analyze(target, pre, post, Set.of(target)).dangerous(internal(target)),
                "仅 Nest 内私有方法删除应允许");
    }

    // 3) 接口新增抽象方法且现有实现未覆盖 → abstractMissing 拒绝
    @Test
    void interfaceAddAbstractMethodImplementorMissing() throws Exception {
        String pkg = uniquePackage("rmr-abs");
        String itf = pkg + ".Shape";
        String impl = pkg + ".Circle";
        String v1 = "package " + pkg + ";\n"
                + "public interface Shape { }\n"
                + "class Circle implements Shape { }\n";
        String v2 = "package " + pkg + ";\n"
                + "public interface Shape { int area(); }\n";
        Map<String, byte[]> v1b = compileV1(itf, v1, impl);
        Map<String, byte[]> v2b = compileV2(itf, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(itf, impl, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(itf, impl, v2b);
        assertTrue(analyze(itf, pre, post, Set.of(itf)).dangerous(internal(itf)),
                "接口新增抽象方法且实现类未覆盖应 abstractMissing 拒绝");
    }

    // 4) 字段遮蔽导致字段改指向 → retargeted 记录（不拒绝）
    @Test
    void fieldShadowingRecordsRetargeted() throws Exception {
        String pkg = uniquePackage("rmr-retarget");
        String ancestor = pkg + ".A";
        String impl = pkg + ".B";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "class A { int x = 1; }\n"
                + "class B extends A { }\n"
                + "class Reader { int read(B b) { return b.x; } }\n";
        String v2 = "package " + pkg + ";\n"
                + "class A { int x = 1; }\n"
                + "class B extends A { int x = 2; }\n"
                + "class Reader { int read(B b) { return b.x; } }\n";
        Map<String, byte[]> v1b = compileV1(ancestor, v1, impl, reader);
        Map<String, byte[]> v2b = compileV2(ancestor, v2, impl, reader);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(ancestor, null, v1b);
        pre.put(internal(impl), ClassStructureDiff.fromBytes(v1b.get(impl)));
        pre.put(internal(reader), ClassStructureDiff.fromBytes(v1b.get(reader)));
        Map<String, ClassStructureDiff.ClassInfo> post = world(ancestor, null, v2b);
        post.put(internal(impl), ClassStructureDiff.fromBytes(v2b.get(impl)));
        post.put(internal(reader), ClassStructureDiff.fromBytes(v2b.get(reader)));
        assertTrue(analyze(ancestor, pre, post, Set.of(ancestor)).hasRetargeted(internal(ancestor)),
                "字段遮蔽应记录 retargeted");
        assertFalse(analyze(ancestor, pre, post, Set.of(ancestor)).dangerous(internal(ancestor)),
                "字段改指向不应拒绝");
    }

    // 5) 虚分派因父类方法删除/迁移而变化 → dispatchShifted 拒绝
    @Test
    void virtualDispatchShiftedRejected() throws Exception {
        String pkg = uniquePackage("rmr-dispatch");
        String target = pkg + ".T";
        String sup = pkg + ".S";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "class T extends S { public void m() {} }\n"
                + "class S { }\n"
                + "class Reader { void call(T t) { t.m(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "class T extends S { }\n"
                + "class S { public void m() {} }\n"
                + "class Reader { void call(T t) { t.m(); } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, sup, reader);
        Map<String, byte[]> v2b = compileV2(target, v2, sup, reader);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, null, v1b);
        pre.put(internal(sup), ClassStructureDiff.fromBytes(v1b.get(sup)));
        pre.put(internal(reader), ClassStructureDiff.fromBytes(v1b.get(reader)));
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, null, v2b);
        post.put(internal(sup), ClassStructureDiff.fromBytes(v2b.get(sup)));
        post.put(internal(reader), ClassStructureDiff.fromBytes(v2b.get(reader)));
        assertTrue(analyze(target, pre, post, Set.of(target)).dangerous(internal(target)),
                "虚分派改变应 dispatchShifted 拒绝");
    }

    // 6) static/instance 翻转或访问不兼容 → incompatibleAccess 拒绝
    @Test
    void staticFlipIncompatibleAccess() throws Exception {
        String pkg = uniquePackage("rmr-flip");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public static int count = 1; }\n"
                + "class Reader { int read() { return Target.count; } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, reader, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, null, v2b);
        post.put(internal(reader), ClassStructureDiff.fromBytes(v1b.get(reader)));
        assertTrue(analyze(target, pre, post, Set.of(target)).dangerous(internal(target)),
                "static/instance 翻转应 incompatibleAccess 拒绝");
    }

    // 7) 读者类字节不可读 → inconclusive fail-closed
    @Test
    void unreadableReaderBytesInconclusive() throws Exception {
        String pkg = uniquePackage("rmr-inconclusive");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Reader { String read(Target t) { return t.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String other() { return \"v2\"; } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = new HashMap<>();
        pre.put(internal(target), ClassStructureDiff.fromBytes(v1b.get(target)));
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("inc-" + System.nanoTime()))) {
            compiler.compileV1(target, v1);
            pre.put(internal(reader), ClassStructureDiff.fromClass(compiler.loadV1(reader)));
        }
        Map<String, ClassStructureDiff.ClassInfo> post = new HashMap<>(pre);
        post.put(internal(target), ClassStructureDiff.fromBytes(v2b.get(target)));
        Function<String, byte[]> readFn = name -> null;
        assertTrue(RemovedMemberReaders.analyze(pre, post, Set.of(internal(target)),
                Map.of(internal(target), changedMembersOf(target, pre, post)), Set.of(), readFn)
                .dangerous(internal(target)), "读者字节不可读应 inconclusive fail-closed");
    }

    // 8) 仅纯新增字段/纯方法体变更不受删除分析影响
    @Test
    void pureAdditionsNotAffected() throws Exception {
        String pkg = uniquePackage("rmr-add");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Reader { String read(Target t) { return t.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v2\"; } public int extra = 1; }\n"
                + "class Reader { String read(Target t) { return t.value(); } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2, reader);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, reader, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, reader, v2b);
        assertFalse(analyze(target, pre, post, Set.of(target)).dangerous(internal(target)),
                "纯新增字段/纯方法体变更不应触发删除分析");
    }

    // 9) 生成类（含 $$ 的 CGLIB/代理类）字节被缓存，非生成类（jar 依赖）不缓存
    @Test
    void generatedClassBytesCachedNonGeneratedNotCached() throws Exception {
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("cache-" + System.nanoTime()))) {
            ClassDigestRegistry registry = new ClassDigestRegistry(List.of(compiler.watchRoot()));
            String pkg = uniquePackage("rmr-cache");
            String target = pkg + ".Target";
            compiler.compileV1(target, "package " + pkg + ";\n"
                    + "public class Target { public String value() { return \"v1\"; } }\n");
            compiler.publishV1(target);
            byte[] bytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            Path foreignDir = tempDir.resolve("foreign-" + System.nanoTime());
            Files.createDirectories(foreignDir);
            ProtectionDomain foreignPd = new ProtectionDomain(
                    new CodeSource(foreignDir.toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            ClassLoader loader = new URLClassLoader(
                    new URL[]{compiler.watchRoot().toUri().toURL()},
                    TestClassCompiler.class.getClassLoader());
            // 生成类（含 $$）：不在 watch 根但应被 loadedBytesCache 缓存
            String generatedInternal = target.replace('.', '/') + "$$CGLIB";
            registry.transform(loader, generatedInternal, null, foreignPd, bytes);
            // 非生成类（无 $$）：不在 watch 根，不应被缓存
            String jarInternal = "com/example/foreign/Foo";
            registry.transform(loader, jarInternal, null, foreignPd, bytes);
            // 验证：loadedBytesCache 中有生成类、无非生成类
            java.lang.reflect.Field cacheField = ClassDigestRegistry.class
                    .getDeclaredField("loadedBytesCache");
            cacheField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<ClassLoader, Map<String, byte[]>> cache =
                    (Map<ClassLoader, Map<String, byte[]>>) cacheField.get(registry);
            Map<String, byte[]> loaderCache = cache.get(loader);
            assertNotNull(loaderCache, "loader 的 loadedBytesCache 应存在");
            assertTrue(loaderCache.containsKey(target + "$$CGLIB"),
                    "生成类（含 $$）应被 loadedBytesCache 缓存");
            assertFalse(loaderCache.containsKey("com.example.foreign.Foo"),
                    "非生成类（jar 依赖）不应被 loadedBytesCache 缓存");
        }
    }

    // 10) 可读的生成/代理字节被正常扫描（不落入 unreadable）
    @Test
    void readableGeneratedBytesScannedNotUnreadable() throws Exception {
        String pkg = uniquePackage("rmr-genread");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Reader { String read(Target t) { return t.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String other() { return \"v2\"; } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2);
        // reader 的 ClassInfo 用反射构建（bytes()==null，模拟生成类未在 preWorld 缓存字节），
        // 但 readBytesFn 提供真实字节（模拟 loadedBytesCache 命中）→ 应扫描并 hits，而非 unreadable
        Map<String, ClassStructureDiff.ClassInfo> pre = new HashMap<>();
        pre.put(internal(target), ClassStructureDiff.fromBytes(v1b.get(target)));
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("genread-" + System.nanoTime()))) {
            compiler.compileV1(target, v1);
            compiler.publishV1(target);
            pre.put(internal(reader), ClassStructureDiff.fromClass(compiler.loadV1(reader)));
        }
        Map<String, ClassStructureDiff.ClassInfo> post = new HashMap<>(pre);
        post.put(internal(target), ClassStructureDiff.fromBytes(v2b.get(target)));
        Function<String, byte[]> readFn = name -> v1b.get(name.replace('/', '.'));
        RemovedMemberReaders.Analysis analysis = RemovedMemberReaders.analyze(
                pre, post, Set.of(internal(target)),
                Map.of(internal(target), changedMembersOf(target, pre, post)), Set.of(), readFn);
        assertTrue(analysis.dangerous(internal(target)),
                "可读生成类字节应被正常扫描（hits），而非落入 unreadable");
        assertFalse(analysis.inconclusive().containsKey(internal(target)),
                "可读字节不应产生 unreadable inconclusive");
    }

    // 10.5) 目标自身派生的 CGLIB FastClass/代理类引用已删除成员：不阻塞删除
    @Test
    void generatedDerivedReaderDoesNotBlockDeletion() throws Exception {
        String pkg = uniquePackage("rmr-genderived");
        String target = pkg + ".Target";
        String fastClass = target + "$$FastClassBySpringCGLIB$$abc";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Target$$FastClassBySpringCGLIB$$abc { String call(Target t) { return t.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String other() { return \"v2\"; } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, fastClass);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, fastClass, v1b);
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, fastClass, v2b);
        RemovedMemberReaders.Analysis analysis = analyze(target, pre, post, Set.of(target));
        assertFalse(analysis.dangerous(internal(target)),
                "目标派生的 CGLIB FastClass/代理类不应阻塞删除: "
                        + analysis.evidence(internal(target)));
    }

    // 10.6) preWorld 混入数组类（无字节）不应让删除判定全局 inconclusive
    @Test
    void arrayClassEntryDoesNotCauseGlobalInconclusive() throws Exception {
        String pkg = uniquePackage("rmr-array");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { }\n";
        Map<String, byte[]> v1b = compileV1(target, v1);
        Map<String, byte[]> v2b = compileV2(target, v2);
        Map<String, ClassStructureDiff.ClassInfo> pre = world(target, null, v1b);
        pre.put("[Ljava/lang/String;", ClassStructureDiff.fromClass(String[].class));
        Map<String, ClassStructureDiff.ClassInfo> post = world(target, null, v2b);
        RemovedMemberReaders.Analysis analysis = analyze(target, pre, post, Set.of(target));
        assertFalse(analysis.dangerous(internal(target)),
                "数组类条目不应触发全局 fail-closed: " + analysis.evidence(internal(target)));
    }

    // 11) 多目标时不可读读者按归属只否决相关目标，不无条件否决无关目标
    @Test
    void unreadableReaderAttributedOnlyToRelatedTarget() throws Exception {
        String pkg = uniquePackage("rmr-attr");
        String targetA = pkg + ".TargetA";
        String targetB = pkg + ".TargetB";
        String reader = pkg + ".Reader";
        // reader 仅在方法签名引用 TargetA，与 TargetB 无关；两目标各删除一个方法
        String v1 = "package " + pkg + ";\n"
                + "public class TargetA { public String value() { return \"v1\"; } }\n"
                + "class TargetB { public String other() { return \"v1\"; } }\n"
                + "class Reader { String read(TargetA a) { return a.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class TargetA { public String renamed() { return \"v2\"; } }\n"
                + "class TargetB { public String renamedB() { return \"v2\"; } }\n";
        Map<String, byte[]> v1b = compileV1(targetA, v1, targetB, reader);
        Map<String, byte[]> v2b = compileV2(targetA, v2, targetB);
        // pre：两目标用字节，reader 用反射（字节不可读）
        Map<String, ClassStructureDiff.ClassInfo> pre = new HashMap<>();
        pre.put(internal(targetA), ClassStructureDiff.fromBytes(v1b.get(targetA)));
        pre.put(internal(targetB), ClassStructureDiff.fromBytes(v1b.get(targetB)));
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("attr-" + System.nanoTime()))) {
            compiler.compileV1(targetA, v1);
            compiler.publishV1(targetA);
            pre.put(internal(reader), ClassStructureDiff.fromClass(compiler.loadV1(reader)));
        }
        Map<String, ClassStructureDiff.ClassInfo> post = new HashMap<>(pre);
        post.put(internal(targetA), ClassStructureDiff.fromBytes(v2b.get(targetA)));
        post.put(internal(targetB), ClassStructureDiff.fromBytes(v2b.get(targetB)));
        Set<String> targets = Set.of(internal(targetA), internal(targetB));
        Map<String, Set<ClassStructureDiff.MemberRef>> changed = new HashMap<>();
        changed.put(internal(targetA), changedMembersOf(targetA, pre, post));
        changed.put(internal(targetB), changedMembersOf(targetB, pre, post));
        // reader 字节不可读（readBytesFn 返回 null），但 reader 方法签名引用 TargetA
        RemovedMemberReaders.Analysis analysis = RemovedMemberReaders.analyze(
                pre, post, targets, changed, Set.of(), n -> null);
        assertTrue(analysis.dangerous(internal(targetA)),
                "不可读读者应归属到其引用的 TargetA（inconclusive 否决）");
        assertFalse(analysis.dangerous(internal(targetB)),
                "不可读读者与 TargetB 无关，不应无条件否决 TargetB");
    }

    // 12) 不可读读者签名不引用任何目标（方法体可能引用但无法读取）→ 全局 fail-closed
    @Test
    void unreadableReaderWithNoSignatureRefFailsClosedGlobal() throws Exception {
        String pkg = uniquePackage("rmr-global-fail");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        // Target 删除 public 方法 value()；Reader 方法签名 void call(Object o) 不引用 Target，
        // 但方法体可能 cast 调用 Target.value()（字节不可读无法扫描）
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Reader { void call(Object o) { } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String other() { return \"v2\"; } }\n";
        Map<String, byte[]> v1b = compileV1(target, v1, reader);
        Map<String, byte[]> v2b = compileV2(target, v2);
        // pre：Target 用字节，Reader 用反射（bytes()==null，签名不引用 Target）
        Map<String, ClassStructureDiff.ClassInfo> pre = new HashMap<>();
        pre.put(internal(target), ClassStructureDiff.fromBytes(v1b.get(target)));
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("global-" + System.nanoTime()))) {
            compiler.compileV1(target, v1);
            compiler.publishV1(target);
            pre.put(internal(reader), ClassStructureDiff.fromClass(compiler.loadV1(reader)));
        }
        Map<String, ClassStructureDiff.ClassInfo> post = new HashMap<>(pre);
        post.put(internal(target), ClassStructureDiff.fromBytes(v2b.get(target)));
        // readBytesFn 返回 null：Reader 字节不可读
        RemovedMemberReaders.Analysis analysis = RemovedMemberReaders.analyze(
                pre, post, Set.of(internal(target)),
                Map.of(internal(target), changedMembersOf(target, pre, post)), Set.of(), n -> null);
        assertTrue(analysis.dangerous(internal(target)),
                "不可读读者签名不引用目标时应全局 fail-closed（inconclusive 否决删除）");
        assertTrue(analysis.inconclusive().containsKey(internal(target)),
                "inconclusive 应包含目标证据");
        boolean hasUnreadable = analysis.inconclusive().get(internal(target)).stream()
                .anyMatch(e -> "UNREADABLE_BYTES".equals(e.refKind()));
        assertTrue(hasUnreadable, "inconclusive 应包含 UNREADABLE_BYTES 证据: "
                + analysis.inconclusive().get(internal(target)));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static String internal(String dotted) {
        return dotted.replace('.', '/');
    }

    private Class<?> loadClass(String pkg, String simple) throws ClassNotFoundException {
        return Class.forName(pkg + "." + simple);
    }

    private static RemovedMemberReaders.Analysis analyze(String target, Map<String, ClassStructureDiff.ClassInfo> pre,
                                                         Map<String, ClassStructureDiff.ClassInfo> post,
                                                         Set<String> batchNames) {
        Set<String> batchRelated = new LinkedHashSet<>();
        for (String name : batchNames) {
            batchRelated.add(internal(name));
        }
        Map<String, Set<ClassStructureDiff.MemberRef>> changed = Map.of(internal(target),
                changedMembersOf(target, pre, post));
        return RemovedMemberReaders.analyze(pre, post, Set.of(internal(target)), changed, batchRelated, n -> null);
    }

    private static Set<ClassStructureDiff.MemberRef> changedMembersOf(String target,
                                                                      Map<String, ClassStructureDiff.ClassInfo> pre,
                                                                      Map<String, ClassStructureDiff.ClassInfo> post) {
        ClassStructureDiff.ClassInfo oldInfo = pre.get(internal(target));
        ClassStructureDiff.ClassInfo newInfo = post.get(internal(target));
        if (oldInfo == null || newInfo == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(ClassStructureDiff.diff(oldInfo, newInfo).removedOrChangedMembers());
    }

    private static Map<String, ClassStructureDiff.ClassInfo> world(String target, String extra,
                                                                   Map<String, byte[]> bytesByName) {
        Map<String, ClassStructureDiff.ClassInfo> world = new HashMap<>();
        if (bytesByName.containsKey(target)) {
            world.put(internal(target), ClassStructureDiff.fromBytes(bytesByName.get(target)));
        }
        if (extra != null && bytesByName.containsKey(extra)) {
            world.put(internal(extra), ClassStructureDiff.fromBytes(bytesByName.get(extra)));
        }
        return world;
    }

    private Map<String, byte[]> compileV1(String target, String source, String... extraClasses) throws Exception {
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("v1-" + System.nanoTime()))) {
            compiler.compileV1(target, source);
            compiler.publishV1(target);
            Map<String, byte[]> bytes = new HashMap<>();
            bytes.put(target, read(compiler, target));
            for (String extra : extraClasses) {
                bytes.put(extra, read(compiler, extra));
            }
            return bytes;
        }
    }

    private Map<String, byte[]> compileV2(String target, String source, String... extraClasses) throws Exception {
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("v2-" + System.nanoTime()))) {
            compiler.compileV1(target, source);
            compiler.publishV1(target);
            Map<String, byte[]> bytes = new HashMap<>();
            bytes.put(target, read(compiler, target));
            for (String extra : extraClasses) {
                bytes.put(extra, read(compiler, extra));
            }
            return bytes;
        }
    }

    private static byte[] read(TestClassCompiler compiler, String className) throws Exception {
        String relative = className.replace('.', '/') + ".class";
        return Files.readAllBytes(compiler.watchRoot().resolve(relative));
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.rmr." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
