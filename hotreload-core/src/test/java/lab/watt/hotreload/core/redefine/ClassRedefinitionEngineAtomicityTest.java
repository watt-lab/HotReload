package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两阶段原子性集成测试（WS-C 3a/3b）：
 * <ul>
 *   <li>3a 宿主+匿名组原子性：宿主（两阶段）与其匿名成员同组；组内任一成员 Phase A 失败 /
 *       被安全门跳过 / skippedForSkeleton → 整组不进 Phase B/C，不记摘要、不进 redefined，
 *       整组标记失败并给出"重启"诊断；</li>
 *   <li>3b 多 ClassLoader 同名类部分成功：target 的所有 Class 定义都成功才算成功，
 *       Phase A/C 部分失败保守标记失败/重启并写 InitFixLedger.REDEFINE_FAILED，不写摘要。</li>
 * </ul>
 */
class ClassRedefinitionEngineAtomicityTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 3a：匿名成员 Phase A 失败 → 宿主（Phase A 已成功）不得进入 Phase B/C
    // ------------------------------------------------------------------

    @Test
    void anonymousMemberPhaseAFailureAbortsWholeHostGroup() throws Exception {
        String pkg = uniquePackage("atomic-anon-fail");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        // v1: first 字段→A 匿名($1)、second 字段→B 匿名($2)；v2 交换两者内容：旧 $1→新 $2、旧 $2→新 $1（漂移）
        // 字段初始化器匿名类的 EnclosingMethod 一致，LocalClassGuard 不误判漂移
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private int base = 1;
                private int added = 7;
                public int compute() { return base + added; }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-anon-fail"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                // 旧 $1 的 Phase A 提交被拒
                fake.failOnClass(firstAnon);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                // 组原子性：整组不得有任何类进 redefined
                assertTrue(result.redefined().isEmpty(),
                        "组内成员失败时整组不得进 redefined: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "宿主应标记失败（Phase A 成功但同组其他成员失败，Phase B/C 中止）: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "Phase A 成功的匿名成员也应因组不完整被中止: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":")),
                        "Phase A 失败的匿名成员应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组中止应给出重启诊断: " + result.failureHints());
                // 只接受宿主骨架与旧 $2 的 Phase A；旧 $1 被拒；宿主未进入 Phase C
                assertEquals(2, fake.definitions().size(),
                        "应只接受宿主骨架与旧 $2 的 Phase A，Phase C 不得提交: " + fake.definitions());
                assertTrue(fake.definitions().stream().noneMatch(d -> d.getDefinitionClass() == firstAnon),
                        "被拒的旧 $1 不应被接受");
                // 台账：宿主 InitFix 计划记 REDEFINE_FAILED
                assertTrue(ledgerHasReason(hostClass, InitFixLedger.ReasonCode.REDEFINE_FAILED),
                        "宿主应记 REDEFINE_FAILED 台账: " + ledgerSnapshot(hostClass));

                // 摘要未记录：新引擎应重新提交并成功
                FakeInstrumentation fake2 = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                ClassRedefinitionEngine engine2 =
                        new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult retry = engine2.redefine(List.of(host));
                assertFalse(retry.redefined().isEmpty(),
                        "整组中止后摘要未记录，应重新提交重试: " + retry);
                assertTrue(retry.redefined().contains(hostClass)
                                && retry.redefined().contains(firstAnon)
                                && retry.redefined().contains(secondAnon),
                        "重试应成功重定义宿主与两个匿名类: " + retry);
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 3a：宿主 Phase A 失败 → 同组匿名成员（Phase A 已成功）也不得记录摘要
    // ------------------------------------------------------------------

    @Test
    void hostPhaseAFailureBlocksAnonymousMembersOfSameGroup() throws Exception {
        String pkg = uniquePackage("atomic-host-fail");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private int base = 1;
                private int added = 7;
                public int compute() { return base + added; }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-host-fail"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                // 宿主骨架的 Phase A 提交被拒
                fake.failOnClass(hostClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                assertTrue(result.redefined().isEmpty(), "宿主失败时整组不得进 redefined: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":"))
                                && result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "Phase A 成功的匿名成员也应因组不完整被中止: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组中止应给出重启诊断: " + result.failureHints());
                // 匿名成员的 Phase A 被接受，但宿主骨架被拒；无 Phase C
                assertEquals(2, fake.definitions().size(),
                        "应只接受两个匿名成员的 Phase A: " + fake.definitions());
                assertTrue(fake.definitions().stream().noneMatch(d -> d.getDefinitionClass() == hostClass),
                        "被拒的宿主骨架不应被接受");
                assertTrue(ledgerHasReason(hostClass, InitFixLedger.ReasonCode.REDEFINE_FAILED),
                        "宿主应记 REDEFINE_FAILED 台账: " + ledgerSnapshot(hostClass));
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 3a：同组成员被安全门跳过 → 整组预中止（其它成员连 Phase A 都不提交）
    // ------------------------------------------------------------------

    @Test
    void gateRejectedMemberAbortsWholeAtomicGroup() throws Exception {
        String pkg = uniquePackage("atomic-gate-drop");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        // v2 宿主字段类型 int→long：安全门 FIELD_TYPE_CHANGED 拒绝宿主；匿名成员仍过门
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private long base = 1;
                public int compute() { return (int) (base + 1); }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-gate-drop"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                assertTrue(result.skipped().contains(host), "宿主被安全门拒绝应跳过: " + result);
                // 整组预中止：匿名成员不得提交任何定义
                assertTrue(result.redefined().isEmpty(), "整组不得进 redefined: " + result);
                assertTrue(fake.definitions().isEmpty(), "同组已有成员被拒时整组不得提交 Phase A: " + fake.definitions());
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":"))
                                && result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "同组其它成员应标记整组中止失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组中止应给出重启诊断: " + result.failureHints());
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 3b：单阶段多 ClassLoader 部分失败 → 整体保守失败，不写摘要
    // ------------------------------------------------------------------

    @Test
    void singlePhaseMultiClassLoaderPartialFailureIsConservative() throws Exception {
        String pkg = uniquePackage("atomic-mcl-single");
        String host = pkg + ".MultiLoaderTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTarget {\n"
                + "    private int count = 1;\n"
                + "    public int val() { return count; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTarget {\n"
                + "    private int count = 2;\n"
                + "    public int val() { return count; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-mcl-single"))) {
            compiler.compileV1(host, v1);
            Class<?> first = compiler.loadV1(host);
            Class<?> second = loadInSecondLoader(compiler, host);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(first, second);
                fake.failOnClass(second);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                // 部分 ClassLoader 失败：整体不得标成功
                assertTrue(result.redefined().isEmpty(), "部分 ClassLoader 失败不得把整体标成功: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "部分失败应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "部分失败应给出重启诊断: " + result.failureHints());
                // 逐个重试只接受第一个 Class，第二个被拒
                assertEquals(1, fake.definitions().size(),
                        "批量失败后逐个重试应只接受第一个 Class: " + fake.definitions());
                assertEquals(first, fake.definitions().get(0).getDefinitionClass());

                // 摘要未写：再次提交应重新提交两个 Class 并成功
                FakeInstrumentation fake2 = new FakeInstrumentation(first, second);
                ClassRedefinitionEngine engine2 =
                        new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult retry = engine2.redefine(List.of(host));
                assertEquals(List.of(first, second), retry.redefined(),
                        "摘要未写时应重新提交两个 Class 并全部成功: " + retry);
            } finally {
                TrackedInstances.clear(first);
                TrackedInstances.clear(second);
            }
        }
    }

    // ------------------------------------------------------------------
    // 3b：两阶段多 ClassLoader Phase A 部分失败 → 停留骨架，不进 Phase B/C
    // ------------------------------------------------------------------

    @Test
    void twoPhaseMultiClassLoaderPhaseAPartialFailureStaysSkeleton() throws Exception {
        String pkg = uniquePackage("atomic-mcl-two");
        String host = pkg + ".MultiLoaderTwoPhase";
        String v1 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTwoPhase {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTwoPhase {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base + added; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-mcl-two"))) {
            compiler.compileV1(host, v1);
            Class<?> first = compiler.loadV1(host);
            Class<?> second = loadInSecondLoader(compiler, host);
            Object instance = first.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(first, second);
                fake.failOnClass(second);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                // Phase A 部分成功：target 不得标成功，不进 Phase B/C
                assertTrue(result.redefined().isEmpty(), "Phase A 部分失败不得把整体标成功: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "Phase A 部分失败应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "Phase A 部分失败应给出重启诊断: " + result.failureHints());
                // 只接受第一个 Class 的骨架；第二个骨架被拒，无 Phase C
                assertEquals(1, fake.definitions().size(),
                        "批量 Phase A 失败后逐个重试应只接受第一个 Class 的骨架: " + fake.definitions());
                assertEquals(first, fake.definitions().get(0).getDefinitionClass());
                assertTrue(ledgerHasReason(first, InitFixLedger.ReasonCode.REDEFINE_FAILED),
                        "宿主应记 REDEFINE_FAILED 台账: " + ledgerSnapshot(first));

                // 摘要未写：再次提交应重新提交两个骨架并走完整两阶段
                FakeInstrumentation fake2 = new FakeInstrumentation(first, second);
                ClassRedefinitionEngine engine2 =
                        new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult retry = engine2.redefine(List.of(host));
                assertEquals(List.of(first, second), retry.redefined(),
                        "Phase A 部分失败摘要未写时应重新提交并完整两阶段成功: " + retry);
                assertEquals(4, fake2.definitions().size(),
                        "重试应提交 2 个骨架 + 2 个最终字节: " + fake2.definitions());
            } finally {
                TrackedInstances.clear(first);
            }
        }
    }

    // ------------------------------------------------------------------
    // 3b：两阶段多 ClassLoader 全部成功 → 两个 Class 都进 redefined
    // ------------------------------------------------------------------

    @Test
    void twoPhaseMultiClassLoaderAllClassesSucceed() throws Exception {
        String pkg = uniquePackage("atomic-mcl-ok");
        String host = pkg + ".MultiLoaderTwoPhaseOk";
        String v1 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTwoPhaseOk {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class MultiLoaderTwoPhaseOk {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base + added; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-mcl-ok"))) {
            compiler.compileV1(host, v1);
            Class<?> first = compiler.loadV1(host);
            Class<?> second = loadInSecondLoader(compiler, host);
            Object instance = first.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(first, second);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));

                assertEquals(List.of(first, second), result.redefined(),
                        "两个 ClassLoader 的同名类都应重定义成功: " + result);
                assertEquals(4, fake.definitions().size(),
                        "应提交 2 个骨架（Phase A）+ 2 个最终字节（Phase C）: " + fake.definitions());
                assertTrue(result.failed().isEmpty(), "不应有失败: " + result);
            } finally {
                TrackedInstances.clear(first);
            }
        }
    }

    // ------------------------------------------------------------------
    // 两阶段原子组：同组含不可重定义 Class → 整组预中止，不提交任何定义
    // ------------------------------------------------------------------

    @Test
    void twoPhaseNonModifiableClassInGroupAbortsWholeGroup() throws Exception {
        String pkg = uniquePackage("atomic-nonmod");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private int base = 1;
                private int added = 7;
                public int compute() { return base + added; }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-nonmod"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                // 宿主走两阶段（新增 added 字段），匿名成员同组；firstAnon 不可重定义
                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                fake.nonModifiable(firstAnon);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(host));
                // 整组预中止：不提交任何定义
                assertTrue(fake.definitions().isEmpty(),
                        "同组含不可重定义类时整组不得提交任何定义: " + fake.definitions());
                assertTrue(result.redefined().isEmpty(), "整组不得进 redefined: " + result);
                // 宿主与两个匿名成员都应标记失败并提示重启
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "宿主应标记失败: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":"))
                                && result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "两个匿名成员都应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组中止应给出重启诊断: " + result.failureHints());
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 单阶段原子组：同组含不可重定义 Class → 整组预中止，不提交任何定义
    // （v2 不新增实例字段，仅改方法体+交换匿名类内容触发匿名漂移，走 singlePhaseCommit）
    // ------------------------------------------------------------------

    @Test
    void singlePhaseNonModifiableClassInGroupAbortsWholeGroup() throws Exception {
        String pkg = uniquePackage("atomic-nonmod-single");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        // v2 不新增实例字段（避免 needsTwoPhase），仅交换匿名类内容触发漂移
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 2; }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-nonmod-single"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            try {
                compiler.publishV2(host, v2);
                // firstAnon 不可重定义 → 同组预中止，走 singlePhaseCommit
                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                fake.nonModifiable(firstAnon);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(host));
                // 整组预中止：不提交任何定义
                assertTrue(fake.definitions().isEmpty(),
                        "单阶段同组含不可重定义类时整组不得提交任何定义: " + fake.definitions());
                assertTrue(result.redefined().isEmpty(), "整组不得进 redefined: " + result);
                // 宿主与两个匿名成员都应标记失败并提示重启
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "宿主应标记失败: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":"))
                                && result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "两个匿名成员都应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组中止应给出重启诊断: " + result.failureHints());
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // Phase C 组级回滚：同组任一成员 Phase C 失败 → 整组不记 redefined/摘要
    // ------------------------------------------------------------------

    @Test
    void phaseCGroupFailureAbortsWholeGroup() throws Exception {
        String pkg = uniquePackage("phase-c-fail");
        String host = pkg + ".PhaseCHost";
        String v1 = "package " + pkg + ";\n"
                + "public class PhaseCHost { public int base = 1; public int compute() { return base + 1; } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class PhaseCHost { public int base = 1; public int added = 7;"
                + " public int compute() { return base + added; } }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("phase-c-fail"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                // failOnCall(2)：第 1 次=Phase A 骨架成功，第 2 次=Phase C 最终字节失败
                FakeInstrumentation fake = new FakeInstrumentation(hostClass).failOnCall(2);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(host));
                // Phase C 失败：不得记 redefined/摘要
                assertTrue(result.redefined().isEmpty(),
                        "Phase C 失败不应记 redefined: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.contains("Phase C")),
                        "应标记 Phase C 失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "应提示重启: " + result.failureHints());
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 多成员原子组 Phase C 失败：宿主 Phase C 失败 → 整组回滚，摘要未写可重试
    // ------------------------------------------------------------------

    @Test
    void multiMemberAtomicGroupPhaseCFailureRollsBackAndRetrySucceeds() throws Exception {
        String pkg = uniquePackage("atomic-phasec-multi");
        String host = pkg + ".AtomicHost";
        String anon1 = host + "$1";
        String anon2 = host + "$2";
        String v1 = atomicHostSource(pkg, """
                private int base = 1;
                public int compute() { return base + 1; }
                private static Object first = new A() { public String tag() { return "a1"; } };
                private static Object second = new B() { public int code() { return 1; } };
                """);
        String v2 = atomicHostSource(pkg, """
                private int base = 1;
                private int added = 7;
                public int compute() { return base + added; }
                private static Object first = new B() { public int code() { return 2; } };
                private static Object second = new A() { public String tag() { return "a2"; } };
                """);
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("atomic-phasec-multi"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> firstAnon = compiler.loadV1(anon1);
            Class<?> secondAnon = compiler.loadV1(anon2);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                // Phase A 批量成功（第 1 次 redefineClasses）：宿主骨架 + 两个匿名最终字节 = 3 个定义
                // Phase C 宿主最终字节失败（第 2 次 redefineClasses）
                FakeInstrumentation fake = new FakeInstrumentation(hostClass, firstAnon, secondAnon)
                        .failOnCall(2);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(host));
                // Phase C 失败：整组不记 redefined/摘要
                assertTrue(result.redefined().isEmpty(),
                        "宿主 Phase C 失败时整组不得进 redefined: " + result);
                // 宿主与两个匿名成员都应标记失败（整组回滚不只标记宿主）
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                        "宿主应标记失败: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon1 + ":")),
                        "firstAnon 也应标记失败: " + result);
                assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(anon2 + ":")),
                        "secondAnon 也应标记失败: " + result);
                assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                        "整组回滚应给出重启诊断: " + result.failureHints());
                // 失败原因包含 Phase C 或整组不一致提示
                assertTrue(result.failed().stream().anyMatch(f -> f.contains("Phase C") || f.contains("整组")),
                        "失败原因应包含 Phase C 或整组不一致: " + result.failed());
                // 宿主 InitFix 台账记 REDEFINE_FAILED
                assertTrue(ledgerHasReason(hostClass, InitFixLedger.ReasonCode.REDEFINE_FAILED),
                        "宿主应记 REDEFINE_FAILED 台账: " + ledgerSnapshot(hostClass));
                // Phase A 提交了 3 个定义（宿主骨架 + 两个匿名最终字节），Phase C 宿主最终字节被拒
                assertEquals(3, fake.definitions().size(),
                        "Phase A 应提交宿主骨架+两个匿名最终字节共 3 个定义: " + fake.definitions());

                // 摘要未写：新引擎重新提交应成功（骨架+最终字节）
                FakeInstrumentation fake2 = new FakeInstrumentation(hostClass, firstAnon, secondAnon);
                ClassRedefinitionEngine engine2 =
                        new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult retry = engine2.redefine(List.of(host));
                assertFalse(retry.redefined().isEmpty(),
                        "整组回滚后摘要未写，应重新提交重试: " + retry);
                assertTrue(retry.redefined().contains(hostClass)
                                && retry.redefined().contains(firstAnon)
                                && retry.redefined().contains(secondAnon),
                        "重试应成功重定义宿主与两个匿名类: " + retry);
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static String atomicHostSource(String pkg, String body) {
        return "package " + pkg + ";\n\n"
                + "public class AtomicHost {\n"
                + "    public interface A { String tag(); }\n"
                + "    public interface B { int code(); }\n"
                + body
                + "}\n";
    }

    /** 用第二个 URLClassLoader（指向同一 v1 输出目录）加载同名类，模拟多 ClassLoader。 */
    private static Class<?> loadInSecondLoader(TestClassCompiler compiler, String className)
            throws Exception {
        URLClassLoader second = new URLClassLoader(
                new URL[]{compiler.v1ClassesUrl()},
                ClassRedefinitionEngineAtomicityTest.class.getClassLoader());
        try {
            return second.loadClass(className);
        } catch (Throwable t) {
            second.close();
            throw t;
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.atomic." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static List<String> ledgerSnapshot(Class<?> owner) throws Exception {
        InitFixLedger ledger = InitFixEngine.ledger();
        java.lang.reflect.Method snapshot = InitFixLedger.class.getDeclaredMethod("snapshot", Class.class);
        snapshot.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> entries = (List<String>) snapshot.invoke(ledger, owner);
        return entries == null ? List.of() : entries;
    }

    private static boolean ledgerHasReason(Class<?> owner, InitFixLedger.ReasonCode code) throws Exception {
        return ledgerSnapshot(owner).stream()
                .anyMatch(e -> e.endsWith("=" + code.name()));
    }
}
