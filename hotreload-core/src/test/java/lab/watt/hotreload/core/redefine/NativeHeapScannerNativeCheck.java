package lab.watt.hotreload.core.redefine;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native JVMTI 全堆扫描真实验证（CI 专用，不以 Test 结尾，surefire 不扫描）。
 *
 * <p>由 workflow 用 {@code java} 显式运行（非 mvn test），验证 native 库真正可用：
 * <ol>
 *   <li>断言 {@code NativeHeapScanner.current().available()} 为 true（native 已加载且 JVMTI 可用）；</li>
 *   <li>构造未被 {@code TrackedInstances} 注册/追踪的存活对象（强引用保持不被 GC），
 *       断言 {@code scanner.instancesOf(cls)} 能通过 JVMTI 枚举到它，且
 *       {@code TrackedInstances.snapshotFor(cls)} 不包含它——证明不是回退路径；</li>
 *   <li>批量检查：两个类各自实例都能通过 {@code batchInstancesOf} 枚举到，且
 *       {@code TrackedInstances.snapshotFor} 不包含它们，证明单类与批量路径都走 JVMTI。</li>
 * </ol>
 *
 * <p>运行方式（CI 中构建 native 库后，用 -agentpath 加载）：
 * <pre>
 *   java -agentpath:&lt;native库绝对路径&gt; -Dhotreload.native.scan=true \
 *        -Djava.library.path=&lt;native库目录&gt; \
 *        -cp hotreload-core/target/classes:hotreload-core/target/test-classes \
 *        lab.watt.hotreload.core.redefine.NativeHeapScannerNativeCheck
 * </pre>
 * native 不可用时退出码非 0，CI 失败。</p>
 */
public final class NativeHeapScannerNativeCheck {

    private NativeHeapScannerNativeCheck() {
    }

    public static void main(String[] args) throws Exception {
        // 1) native 必须可用
        NativeHeapScanner scanner = NativeHeapScanner.current();
        if (!scanner.available()) {
            System.err.println("FAIL: NativeHeapScanner not available (native library not loaded or JVMTI unavailable)");
            System.exit(1);
        }
        System.out.println("OK: native heap scanner available");

        // 2) 构造未被 TrackedInstances 追踪的存活对象（强引用保持不被 GC）
        Set<NativeCheckTarget> liveTarget = new LinkedHashSet<>();
        NativeCheckTarget target1 = new NativeCheckTarget("check1");
        NativeCheckTarget target2 = new NativeCheckTarget("check2");
        liveTarget.add(target1);
        liveTarget.add(target2);

        Set<NativeCheckOther> liveOther = new LinkedHashSet<>();
        NativeCheckOther other1 = new NativeCheckOther("other1");
        liveOther.add(other1);

        // 3) 单类扫描：JVMTI 应枚举到 target1，TrackedInstances 不应包含它
        Set<Object> found = scanner.instancesOf(NativeCheckTarget.class);
        boolean jvmtiFound = found.contains(target1);
        boolean fallbackFound = TrackedInstances.snapshotFor(NativeCheckTarget.class).contains(target1);
        if (!jvmtiFound) {
            System.err.println("FAIL: JVMTI scan did not find live instance: " + found);
            System.exit(1);
        }
        if (fallbackFound) {
            System.err.println("FAIL: TrackedInstances.snapshotFor found instance — this is the fallback path, not JVMTI");
            System.exit(1);
        }
        System.out.println("OK: single-class JVMTI found live instance not tracked by TrackedInstances (not fallback)");

        // 4) 批量扫描：两个类各自实例都能通过 batchInstancesOf 枚举到
        Map<Class<?>, Set<Object>> batch = scanner.batchInstancesOf(
                List.of(NativeCheckTarget.class, NativeCheckOther.class));
        Set<Object> targetBatch = batch.get(NativeCheckTarget.class);
        Set<Object> otherBatch = batch.get(NativeCheckOther.class);
        if (targetBatch == null || !targetBatch.contains(target1) || !targetBatch.contains(target2)) {
            System.err.println("FAIL: batch scan did not find NativeCheckTarget instances: " + targetBatch);
            System.exit(1);
        }
        if (otherBatch == null || !otherBatch.contains(other1)) {
            System.err.println("FAIL: batch scan did not find NativeCheckOther instance: " + otherBatch);
            System.exit(1);
        }
        // 批量结果也不应来自 TrackedInstances 回退
        if (TrackedInstances.snapshotFor(NativeCheckTarget.class).contains(target1)
                || TrackedInstances.snapshotFor(NativeCheckOther.class).contains(other1)) {
            System.err.println("FAIL: batch results came from TrackedInstances fallback, not JVMTI");
            System.exit(1);
        }
        System.out.println("OK: batch JVMTI found live instances for both classes (not fallback)");

        System.out.println("ALL CHECKS PASSED");
    }

    /** 测试用简单类，不注册到 TrackedInstances。 */
    public static final class NativeCheckTarget {
        private final String id;

        public NativeCheckTarget(String id) {
            this.id = id;
        }

        @Override
        public String toString() {
            return "NativeCheckTarget{" + id + "}";
        }
    }

    /** 第二个测试用简单类，用于批量扫描验证。 */
    public static final class NativeCheckOther {
        private final String id;

        public NativeCheckOther(String id) {
            this.id = id;
        }

        @Override
        public String toString() {
            return "NativeCheckOther{" + id + "}";
        }
    }
}
