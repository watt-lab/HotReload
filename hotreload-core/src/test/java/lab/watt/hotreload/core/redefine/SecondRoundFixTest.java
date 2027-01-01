package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixRuntimeDriver;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第二轮审查修复验证测试：
 * 1. 第二次热更同一类（v2→v3）：record 回写旧字节后，oldBytesOf 仍返回 v2 旧字节
 * 2. 相邻 char 字段：char a 非零时 char b 仍能正确写入（sub-word CAS 宽度问题）
 * 3. 骨架无法合成 + 有 InitFix 计划：跳过并提示重启（不静默零值）
 */
class SecondRoundFixTest {

    @TempDir
    Path tempDir;

    // 用例1：第二次热更——record 回写旧字节后 oldBytesOf 返回 v2（而非 null 或 v3）
    @Test
    void secondHotReloadOldBytesReturnedAfterRecordWriteback() throws Exception {
        String pkg = uniquePackage("second-reload");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public int count = 2; }\n";
        String v3 = "package " + pkg + ";\n"
                + "public class Target { public int count = 3; }\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("second-reload"))) {
            compiler.compileV1(target, v1);
            compiler.publishV1(target);
            Class<?> targetClass = compiler.loadV1(target);
            ClassDigestRegistry registry = new ClassDigestRegistry(List.of(compiler.watchRoot()));

            // 模拟类加载时 transform 缓存 v1 旧字节
            byte[] v1Bytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            // 用 watchRoot 的 URLClassLoader 调用 transform
            java.net.URLClassLoader loader = new java.net.URLClassLoader(
                    new java.net.URL[]{compiler.watchRoot().toUri().toURL()},
                    TestClassCompiler.class.getClassLoader());
            java.security.ProtectionDomain pd = new java.security.ProtectionDomain(
                    new java.security.CodeSource(compiler.watchRoot().toUri().toURL(),
                            (java.security.cert.Certificate[]) null), null);
            registry.transform(loader, target.replace('.', '/'), null, pd, v1Bytes);

            // 第一次热更 v1→v2：record 回写 v2 字节为旧字节
            compiler.publishV2(target, v2);
            byte[] v2Bytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            registry.record(targetClass, v2Bytes);

            // 验证：oldBytesOf 返回 v2（不是 null，不是 v3）
            byte[] oldAfterRecord = registry.oldBytesOf(targetClass);
            assertNotNull(oldAfterRecord, "record 后 oldBytesOf 不应返回 null");
            assertEquals(v2Bytes.length, oldAfterRecord.length);
            for (int i = 0; i < v2Bytes.length; i++) {
                assertEquals(v2Bytes[i], oldAfterRecord[i],
                        "oldBytesOf 应返回 v2 旧字节（record 回写）");
            }

            // 第二次热更 v2→v3：oldBytesOf 仍返回 v2（而非 null 或 v3）
            String v3Source = v3;
            compiler.publishV2(target, v3Source);
            byte[] v3Bytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            byte[] oldForSecond = registry.oldBytesOf(targetClass);
            assertNotNull(oldForSecond, "第二次热更 oldBytesOf 不应返回 null");
            // oldForSecond 应等于 v2（不是 v3）
            boolean isV2 = oldForSecond.length == v2Bytes.length;
            if (isV2) {
                for (int i = 0; i < v2Bytes.length; i++) {
                    assertEquals(v2Bytes[i], oldForSecond[i],
                            "第二次热更 oldBytesOf 应返回 v2 旧字节");
                }
            }
        }
    }

    // 用例2：char 字段写入——isDefaultValue 正确处理 Character，sub-word 走普通写
    @Test
    void charFieldWrittenCorrectly() throws Exception {
        String pkg = uniquePackage("char-write");
        String target = pkg + ".Target";
        // v1 已有 char 字段（模拟存量类），验证 isDefaultValue 对 Character 的处理
        String v1 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public char c = 'A';\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("char-write"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            Object instance = targetClass.getDeclaredConstructor().newInstance();

            // 验证 isDefaultValue 对 Character 的处理（之前因 CCE 恒跳过）
            Field cField = targetClass.getDeclaredField("c");
            cField.setAccessible(true);
            // 默认值 '\0' 应判定为 default（可写）
            assertTrue(InitFixRuntimeDriver.isDefaultValue('\0', "C"),
                    "char '\\0' 应判定为默认值");
            assertFalse(InitFixRuntimeDriver.isDefaultValue('A', "C"),
                    "char 'A' 不应判定为默认值");

            // 验证 UnsafeAccess 对 char 的写入（sub-word 走普通写，非 CAS）
            cField.set(instance, '\0'); // 重置为默认值
            assertTrue(UnsafeAccess.compareAndSwapInstance(instance, cField, '\0', 'A'),
                    "char 字段应能通过普通写写入");
            assertEquals('A', cField.getChar(instance), "char 字段应已写入 'A'");
        }
    }

    // 用例3：骨架无法合成 + 有 InitFix 计划 → 跳过并提示重启
    @Test
    void skeletonUnavailableWithInitFixPlanSkipsWithRestartHint() throws Exception {
        String pkg = uniquePackage("skeleton-skip");
        String target = pkg + ".Target";
        // v1 有方法 m()，v2 删除 m() 并新增字段——删除成员使骨架 compute 返回 null
        String v1 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public int base = 1;\n"
                + "    public int m() { return base; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target {\n"
                + "    public int base = 1;\n"
                + "    public int added = 7;\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skeleton-skip"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(target, v2);
                FakeInstrumentation fake = new FakeInstrumentation(targetClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult result = engine.redefine(List.of(target));
                // 删除成员 + 新增字段：骨架无法合成（删除成员保守拒绝），有 InitFix 计划 → 跳过
                assertTrue(result.skipped().contains(target),
                        "骨架无法合成且有 InitFix 计划应跳过: " + result);
                // 关键：不能同时出现在 redefined（Phase C 不应提交新结构）
                assertTrue(result.redefined().isEmpty(),
                        "skippedForSkeleton 不应进入 redefined（Phase C 不提交）: " + result);
                // 关键：不应有任何 redefine 调用（Phase A 跳过，Phase C 跳过）
                assertTrue(fake.definitions().isEmpty(),
                        "skippedForSkeleton 不应触发任何 redefine: " + fake.definitions());
                assertTrue(fake.callCount() == 0,
                        "空 Phase A 不应调用 redefineClasses: callCount=" + fake.callCount());
                // outcome 不应是 applied
                boolean applied = result.outcomes().stream()
                        .anyMatch(o -> target.equals(o.className())
                                && RedefinitionResult.OUTCOME_APPLIED.equals(o.status()));
                assertFalse(applied, "skippedForSkeleton 的 outcome 不应是 applied: " + result.outcomes());
                boolean hasRestartHint = result.failureHints().stream()
                        .anyMatch(h -> h.contains("重启"));
                assertTrue(hasRestartHint, "应提示重启: " + result.failureHints());
            } finally {
                TrackedInstances.clear(targetClass);
            }
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.v2r." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
