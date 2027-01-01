package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixPlan;
import lab.watt.hotreload.core.redefine.offset.LayoutPredictor;
import lab.watt.hotreload.core.redefine.offset.OffsetBindingIndex;
import lab.watt.hotreload.core.redefine.offset.OffsetGateConfig;
import lab.watt.hotreload.core.redefine.offset.SuperclassDriftGate;
import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第三轮收尾测试：
 * 1) 父类新增字段 + 只有子类实例被跟踪 → InitFix 仍分析 base（验证 snapshotFor 分析条件）
 * 2) 偏移门子孙类多级偏移漂移预测（P3 增强后 LayoutPredictor 覆盖已加载子孙类）
 * 3) 继承字段漂移负向/正向对照（E1~E4）、unpredicted fail-closed（E5/E6）、包级私有祖先链（E7）
 */
class ThirdRoundFixTest {

    @TempDir
    Path tempDir;

    // 测试3：父类新增字段 + 只有子类实例被跟踪 → InitFix 仍分析 base
    @Test
    void parentNewFieldWithOnlyChildTrackedIsAnalyzed() throws Exception {
        String pkg = uniquePackage("parent-child");
        String base = pkg + ".Base";
        String child = pkg + ".Child";
        // v1：Base 有 base 字段，Child 继承 Base（Child 包级，避免同文件双 public）
        String v1 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; }\n"
                + "class Child extends Base { public int child = 2; }\n";
        // v2：Base 新增 added 字段
        String v2 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; public int added = 7; }\n"
                + "class Child extends Base { public int child = 2; }\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("parent-child"))) {
            compiler.compileV1(base, v1);
            Class<?> baseClass = compiler.loadV1(base);
            Class<?> childClass = compiler.loadV1(child);
            // 仅注册 child 实例（base 自身无 tracked 实例）
            java.lang.reflect.Constructor<?> childCtor = childClass.getDeclaredConstructor();
            childCtor.setAccessible(true);
            Object childInstance = childCtor.newInstance();
            TrackedInstances.register(childInstance);
            try {
                assertTrue(TrackedInstances.snapshotFor(baseClass).contains(childInstance),
                        "snapshotFor(base) 应包含已跟踪的 child 实例");
                // 直接分析 base（绕过安全门，验证分析条件用 snapshotFor 而非 hasTracked(base)）
                compiler.publishV2(base, v2);
                byte[] v2Bytes = Files.readAllBytes(
                        compiler.watchRoot().resolve(base.replace('.', '/') + ".class"));
                InitFixPlan plan = InitFixEngine.analyze(base, baseClass,
                        Set.of("base:I"), v2Bytes, baseClass.getClassLoader());
                assertTrue(InitFixEngine.hasInstanceFieldWork(plan),
                        "base 新增 added 字段应有 InitFix 工作（snapshotFor 非空即分析）: "
                                + plan.results());
            } finally {
                TrackedInstances.clear(baseClass);
                TrackedInstances.clear(childClass);
            }
        }
    }

    // 测试4：偏移门子孙类多级偏移漂移预测（P3 增强：Mid/Leaf 既有字段偏移漂移应被预测）
    @Test
    void subclassFieldOffsetDriftIsPredicted() throws Exception {
        String pkg = uniquePackage("subclass-drift");
        String root = pkg + ".Root";
        // v1：Mid 有 mid 字段，Leaf 有 leaf 字段
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        // v2：Root 新增 extra 字段 → Mid.mid 和 Leaf.leaf 偏移应漂移
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("subclass-drift"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Class<?> leafClass = c.loadV1(pkg + ".Leaf");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
            loadedBytes.put(midClass.getName().replace('.', '/'), readClass(midClass));
            loadedBytes.put(leafClass.getName().replace('.', '/'), readClass(leafClass));

            c.publishV2(root, v2);
            byte[] newRootBytes = Files.readAllBytes(
                    c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));

            LayoutPredictor.Prediction p = LayoutPredictor.predict(
                    root.replace('.', '/'), newRootBytes, loadedBytes,
                    new Class<?>[]{rootClass, midClass, leafClass});
            assertTrue(p.success(), "预测应成功: " + p.reason());
            // 关键断言：Mid.mid 和 Leaf.leaf 既有字段偏移应漂移（当前实现不预测子孙类，会失败）
            assertTrue(p.driftedFields().contains("mid"),
                    "Mid.mid 偏移应漂移: " + p.driftedFields());
            assertTrue(p.driftedFields().contains("leaf"),
                    "Leaf.leaf 偏移应漂移: " + p.driftedFields());
            assertFalse(p.driftedFields().isEmpty());
        }
    }

    // 测试5：端到端父类+子类tracked两阶段路径（开启实验性偏移门绕过安全门保守拒绝）
    @Test
    void endToEndParentNewFieldWithChildTrackedTwoPhase() throws Exception {
        String pkg = uniquePackage("e2e-parent-child");
        String base = pkg + ".Base";
        String child = pkg + ".Child";
        // v1：Base 有 base 字段和 compute()，Child 继承 Base
        String v1 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; public int compute() { return base + 1; } }\n"
                + "class Child extends Base { public int child = 2; }\n";
        // v2：Base 新增 added 字段，compute() 引用 added
        String v2 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; public int added = 7;"
                + " public int compute() { return base + added; } }\n"
                + "class Child extends Base { public int child = 2; }\n";
        OffsetGateConfig.setEnabled(true);
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("e2e-parent-child"))) {
            compiler.compileV1(base, v1);
            Class<?> baseClass = compiler.loadV1(base);
            Class<?> childClass = compiler.loadV1(child);
            java.lang.reflect.Constructor<?> childCtor = childClass.getDeclaredConstructor();
            childCtor.setAccessible(true);
            Object childInstance = childCtor.newInstance();
            TrackedInstances.register(childInstance);
            try {
                compiler.publishV2(base, v2);
                FakeInstrumentation fake = new FakeInstrumentation(baseClass, childClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(base));
                // 偏移门开启：无持有者 → 放行父类字段变化 → 两阶段管线运行
                assertTrue(result.redefined().contains(baseClass),
                        "父类新增字段+子类tracked应两阶段成功: " + result);
                // 验证两阶段管线：Phase A 骨架 + Phase C 最终字节 = 2 次 redefine
                assertEquals(2, fake.definitions().size(),
                        "应先提交骨架(Phase A)再提交最终字节(Phase C): " + fake.definitions());
                // 解析骨架（definitions[0]）与最终字节（definitions[1]）
                byte[] skeleton = fake.definitions().get(0).getDefinitionClassFile();
                byte[] finalBytes = fake.definitions().get(1).getDefinitionClassFile();
                ClassNode skeletonNode = parse(skeleton);
                ClassNode finalNode = parse(finalBytes);
                // 骨架应包含新增字段 added（新结构）
                assertTrue(hasField(skeletonNode, "added"),
                        "骨架应保留新结构字段 added");
                // 骨架 compute() 保留旧方法体：不引用 added
                assertFalse(methodReferencesField(skeletonNode, "compute", "added"),
                        "骨架 compute() 应保留旧方法体（不引用 added）");
                // 最终字节 compute() 应引用 added（新方法体）
                assertTrue(methodReferencesField(finalNode, "compute", "added"),
                        "最终字节 compute() 应引用 added");
                // 无失败
                assertTrue(result.failed().isEmpty(), "不应有失败: " + result);
                // outcomes 中 Base 为 applied
                assertTrue(result.outcomes().stream()
                                .anyMatch(o -> base.equals(o.className())
                                        && RedefinitionResult.OUTCOME_APPLIED.equals(o.status())),
                        "Base outcome 应为 applied: " + result.outcomes());
                // 子类实例被跟踪到 base（snapshotFor 非空）
                assertFalse(TrackedInstances.snapshotFor(baseClass).isEmpty(),
                        "snapshotFor(base) 应包含已跟踪的 child 实例");
                // 注意：FakeInstrumentation 不真正修改 JVM 已加载 Class 的字段布局，
                // 不断言 childInstance.added == 7（fake 环境下无法成立）
            } finally {
                TrackedInstances.clear(baseClass);
                TrackedInstances.clear(childClass);
                OffsetGateConfig.setEnabled(false);
            }
        }
    }

    // 测试6：RemovedMemberReaders 不可读读者归属（已迁移到 RemovedMemberReadersTest 启用）
    // —— 见 RemovedMemberReadersTest.unreadableReaderWithNoSignatureRefFailsClosedGlobal

    // ==================================================================
    // P3 增强对照测试：继承字段漂移负向/正向、unpredicted fail-closed、包级私有祖先链
    // ==================================================================

    /** E1：继承字段漂移（父类新增字段 → 子类继承字段偏移漂移）且无绑定 → 门放行 + InitFix 补值。 */
    @Test
    void e1InheritedFieldDriftNoBindingAllowedWithInitFix() throws Exception {
        String pkg = uniquePackage("e1-drift");
        String base = pkg + ".Base";
        String child = pkg + ".Child";
        // v1：Base 有 base 字段，Child 继承 Base 并声明 child
        String v1 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; }\n"
                + "class Child extends Base { public int child = 2; }\n";
        // v2：Base 尾部新增 added → Child.child 偏移漂移
        String v2 = "package " + pkg + ";\n"
                + "public class Base { public int base = 1; public int added = 7; }\n"
                + "class Child extends Base { public int child = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e1"))) {
            c.compileV1(base, v1);
            Class<?> baseClass = c.loadV1(base);
            Class<?> childClass = c.loadV1(child);
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(baseClass.getName().replace('.', '/'), readClass(baseClass));
            loadedBytes.put(childClass.getName().replace('.', '/'), readClass(childClass));
            c.publishV2(base, v2);
            byte[] v2Bytes = Files.readAllBytes(c.watchRoot().resolve(base.replace('.', '/') + ".class"));

            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    base, ClassStructureDiff.fromBytes(readClass(baseClass)),
                    ClassStructureDiff.fromBytes(v2Bytes),
                    ClassStructureDiff.diff(ClassStructureDiff.fromBytes(readClass(baseClass)),
                            ClassStructureDiff.fromBytes(v2Bytes)),
                    index, loadedBytes, new Class<?>[]{baseClass, childClass});
            assertTrue(v.applicable(), "应适用判定");
            assertTrue(v.allowed(), "继承字段漂移但无持有者应放行: " + v.reason());

            // InitFix 补值：child 实例被跟踪到 base，base 新增字段应有补值工作
            java.lang.reflect.Constructor<?> childCtor = childClass.getDeclaredConstructor();
            childCtor.setAccessible(true);
            Object childInstance = childCtor.newInstance();
            TrackedInstances.register(childInstance);
            try {
                assertTrue(TrackedInstances.snapshotFor(baseClass).contains(childInstance),
                        "snapshotFor(base) 应包含已跟踪的 child 实例");
                InitFixPlan plan = InitFixEngine.analyze(base, baseClass,
                        Set.of("base:I"), v2Bytes, baseClass.getClassLoader());
                assertTrue(InitFixEngine.hasInstanceFieldWork(plan),
                        "继承字段漂移放行后 InitFix 应有补值工作: " + plan.results());
            } finally {
                TrackedInstances.clear(baseClass);
                TrackedInstances.clear(childClass);
            }
        }
    }

    /** E2：继承字段漂移（前插字段使 Root.base 漂移）且子类持有绑定 → 拒绝。 */
    @Test
    void e2InheritedFieldDriftWithHolderBindingRejected() throws Exception {
        String pkg = uniquePackage("e2-drift");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        // v2：Root 前插 extra → Root.base 偏移漂移（Mid 继承字段）
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int extra = 9; public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e2"))) {
            GateFixture fx = buildGateFixture(c, pkg, root, v1, v2);
            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            // Mid 中以 Mid.class 解析继承字段 base（findVarHandle(Mid.class, "base")）
            index.add(fx.midClass().getName().replace('.', '/'), fx.midClass().getName().replace('.', '/'),
                    "base", OffsetBindingIndex.Kind.VAR_HANDLE, "clinit");
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, fx.oldInfo(), fx.newInfo(), fx.diff(), index, fx.loadedBytes(),
                    new Class<?>[]{fx.rootClass(), fx.midClass()});
            assertTrue(v.applicable());
            assertFalse(v.allowed(), "继承字段漂移且子类持有绑定应拒绝: " + v.reason());
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
        }
    }

    /** E3：子类声明字段漂移（Mid.mid）且绑定其自身字段 → 拒绝（双 owner 查询修复场景）。 */
    @Test
    void e3ChildDeclaredFieldDriftWithBindingRejected() throws Exception {
        String pkg = uniquePackage("e3-drift");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        // v2：Root 尾部新增 extra → Mid.mid 偏移漂移（子类自身声明字段）
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e3"))) {
            GateFixture fx = buildGateFixture(c, pkg, root, v1, v2);
            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            // Mid 中缓存自身声明字段 mid 的偏移（Unsafe.objectFieldOffset）
            index.add(fx.midClass().getName().replace('.', '/'), fx.midClass().getName().replace('.', '/'),
                    "mid", OffsetBindingIndex.Kind.UNSAFE_OFFSET, "m");
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, fx.oldInfo(), fx.newInfo(), fx.diff(), index, fx.loadedBytes(),
                    new Class<?>[]{fx.rootClass(), fx.midClass()});
            assertTrue(v.applicable());
            assertFalse(v.allowed(), "子类声明字段漂移且持有绑定应拒绝: " + v.reason());
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
        }
    }

    /** E4：绑定字段未漂移（尾部追加不影响前写字段）→ 不得拒绝（正向对照）。 */
    @Test
    void e4NoDriftBindingNotRejected() throws Exception {
        String pkg = uniquePackage("e4-nodrift");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 8; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        // v2：Root 尾部追加 tail → base/extra 偏移不变，mid 漂移
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 8; public int tail = 6; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e4"))) {
            GateFixture fx = buildGateFixture(c, pkg, root, v1, v2);
            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            // 绑定未漂移字段 base：不得因该绑定拒绝
            index.add(fx.midClass().getName().replace('.', '/'), fx.midClass().getName().replace('.', '/'),
                    "base", OffsetBindingIndex.Kind.UNSAFE_OFFSET, "m");
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, fx.oldInfo(), fx.newInfo(), fx.diff(), index, fx.loadedBytes(),
                    new Class<?>[]{fx.rootClass(), fx.midClass()});
            assertTrue(v.applicable());
            assertTrue(v.allowed(), "绑定字段未漂移时不得拒绝: " + v.reason());
        }
    }

    /** E5：子孙类字节损坏（无法预测）+ 相关持有者 → fail-closed 拒绝。 */
    @Test
    void e5UnpredictedDescendantWithRelatedHolderFailsClosed() throws Exception {
        String pkg = uniquePackage("e5-unpredicted");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e5"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
            // Mid 字节损坏：defineClass 失败 → Mid 记入 unpredictedClasses
            loadedBytes.put(midClass.getName().replace('.', '/'), new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            c.publishV2(root, v2);
            byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));

            LayoutPredictor.Prediction p = LayoutPredictor.predict(
                    root.replace('.', '/'), newBytes, loadedBytes,
                    new Class<?>[]{rootClass, midClass});
            assertTrue(p.success(), "预测应部分成功: " + p.reason());
            assertTrue(p.unpredictedClasses().contains(midClass.getName().replace('.', '/')),
                    "Mid 字节损坏应记入 unpredictedClasses: " + p.unpredictedClasses());

            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            // 非严格（扫描标记完整）但持有者绑定指向无法预测的 Mid → 相关持有者 → 拒绝
            index.add(midClass.getName().replace('.', '/'), midClass.getName().replace('.', '/'),
                    "mid", OffsetBindingIndex.Kind.UNSAFE_OFFSET, "m");
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, ClassStructureDiff.fromBytes(readClass(rootClass)),
                    ClassStructureDiff.fromBytes(newBytes),
                    ClassStructureDiff.diff(ClassStructureDiff.fromBytes(readClass(rootClass)),
                            ClassStructureDiff.fromBytes(newBytes)),
                    index, loadedBytes, new Class<?>[]{rootClass, midClass});
            assertTrue(v.applicable());
            assertFalse(v.allowed(), "unpredicted 且索引有相关持有者应 fail-closed: " + v.reason());
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
        }
    }

    /** E5b：unpredicted 但无相关持有者且非严格 → 按设计放行（已知漂移字段仍无绑定）。 */
    @Test
    void e5bUnpredictedNoHolderNonStrictAllowed() throws Exception {
        String pkg = uniquePackage("e5b-unpredicted");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e5b"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
            loadedBytes.put(midClass.getName().replace('.', '/'), new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            c.publishV2(root, v2);
            byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));

            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(true);
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, ClassStructureDiff.fromBytes(readClass(rootClass)),
                    ClassStructureDiff.fromBytes(newBytes),
                    ClassStructureDiff.diff(ClassStructureDiff.fromBytes(readClass(rootClass)),
                            ClassStructureDiff.fromBytes(newBytes)),
                    index, loadedBytes, new Class<?>[]{rootClass, midClass});
            assertTrue(v.applicable());
            assertTrue(v.allowed(), "unpredicted 无持有者且非严格应按设计放行: " + v.reason());
        }
    }

    /** E6：扫描不完整（严格模式）→ fail-closed 拒绝。 */
    @Test
    void e6ScanIncompleteFailsClosed() throws Exception {
        String pkg = uniquePackage("e6-strict");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e6"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
            loadedBytes.put(midClass.getName().replace('.', '/'), readClass(midClass));
            c.publishV2(root, v2);
            byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));

            OffsetBindingIndex index = new OffsetBindingIndex();
            index.markScanComplete(false);
            SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                    root, ClassStructureDiff.fromBytes(readClass(rootClass)),
                    ClassStructureDiff.fromBytes(newBytes),
                    ClassStructureDiff.diff(ClassStructureDiff.fromBytes(readClass(rootClass)),
                            ClassStructureDiff.fromBytes(newBytes)),
                    index, loadedBytes, new Class<?>[]{rootClass, midClass});
            assertTrue(v.applicable());
            assertFalse(v.allowed(), "扫描不完整应 fail-closed: " + v.reason());
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
        }
    }

    /** E7：包级私有父类祖先链注入临时加载器，不抛 IllegalAccessError，GP 参与偏移预测。 */
    @Test
    void e7PackagePrivateAncestorChainPredicted() throws Exception {
        String pkg = uniquePackage("e7-ancestor");
        String parent = pkg + ".Parent";
        // v1：GP 为包级私有父类（声明 gp），Parent 继承 GP，Child 再继承 Parent
        String v1 = "package " + pkg + ";\n"
                + "class GP { int gp = 1; }\n"
                + "public class Parent extends GP { public int p = 2; }\n"
                + "class Child extends Parent { public int c = 3; }\n";
        // v2：Parent 前插 extra → GP.gp 不变但 Parent.p / Child.c 偏移漂移
        String v2 = "package " + pkg + ";\n"
                + "class GP { int gp = 1; }\n"
                + "public class Parent extends GP { public int extra = 9; public int p = 2; }\n"
                + "class Child extends Parent { public int c = 3; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("e7"))) {
            c.compileV1(parent, v1);
            Class<?> parentClass = c.loadV1(parent);
            Class<?> gpClass = c.loadV1(pkg + ".GP");
            Class<?> childClass = c.loadV1(pkg + ".Child");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(parentClass.getName().replace('.', '/'), readClass(parentClass));
            loadedBytes.put(gpClass.getName().replace('.', '/'), readClass(gpClass));
            loadedBytes.put(childClass.getName().replace('.', '/'), readClass(childClass));

            c.publishV2(parent, v2);
            byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Parent.class"));

            LayoutPredictor.Prediction p = LayoutPredictor.predict(
                    parent.replace('.', '/'), newBytes, loadedBytes,
                    new Class<?>[]{parentClass, gpClass, childClass});
            assertTrue(p.success(), "包级私有祖先链应成功预测（不抛 IllegalAccessError）: " + p.reason());
            assertTrue(p.unpredictedClasses().isEmpty(), "祖先链字节齐全时不应有 unpredicted: " + p.unpredictedClasses());
            // 若 GP 未注入临时加载器，Parent.p 新旧偏移相同（不漂移）；注入后才能算出漂移
            assertTrue(p.driftedFields().contains("p"), "Parent.p 偏移应漂移: " + p.driftedFields());
            assertTrue(p.driftedFields().contains("c"), "Child.c 偏移应漂移: " + p.driftedFields());
        }
    }

    // ------------------------------------------------------------------
    // E2~E4 共用夹具（编译 v1/v2 + 差分 + loadedBytes）
    // ------------------------------------------------------------------

    /** E2~E4 夹具：变更类 Root 的旧/新结构差分与已加载字节。 */
    private record GateFixture(Class<?> rootClass, Class<?> midClass,
                              ClassStructureDiff.ClassInfo oldInfo, ClassStructureDiff.ClassInfo newInfo,
                              ClassStructureDiff.DiffResult diff, Map<String, byte[]> loadedBytes) {
    }

    /** 编译 v1/v2（Root + Mid），构建差分与 loadedBytes。 */
    private static GateFixture buildGateFixture(TestClassCompiler c, String pkg, String root,
                                                String v1, String v2) throws Exception {
        c.compileV1(root, v1);
        Class<?> rootClass = c.loadV1(root);
        Class<?> midClass = c.loadV1(pkg + ".Mid");
        Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
        loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
        loadedBytes.put(midClass.getName().replace('.', '/'), readClass(midClass));
        c.publishV2(root, v2);
        byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));
        ClassStructureDiff.ClassInfo oldInfo = ClassStructureDiff.fromBytes(readClass(rootClass));
        ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);
        ClassStructureDiff.DiffResult diff = ClassStructureDiff.diff(oldInfo, newInfo);
        return new GateFixture(rootClass, midClass, oldInfo, newInfo, diff, loadedBytes);
    }

    private static byte[] readClass(Class<?> cls) throws Exception {
        try (var in = cls.getClassLoader().getResourceAsStream(cls.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    private static ClassNode parse(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG);
        return node;
    }

    private static boolean hasField(ClassNode node, String name) {
        if (node.fields == null) {
            return false;
        }
        for (org.objectweb.asm.tree.FieldNode f : node.fields) {
            if (name.equals(f.name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean methodReferencesField(ClassNode node, String methodName, String fieldName) {
        if (node.methods == null) {
            return false;
        }
        for (MethodNode m : node.methods) {
            if (methodName.equals(m.name) && m.instructions != null) {
                for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
                    if (insn instanceof FieldInsnNode fieldInsn
                            && fieldInsn.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD
                            && fieldName.equals(fieldInsn.name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.v3." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
