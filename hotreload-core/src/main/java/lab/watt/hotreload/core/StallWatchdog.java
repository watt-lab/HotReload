package lab.watt.hotreload.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 卡顿 watchdog 的线程栈采集：单次重载超过阈值时输出一次全线程栈（截断、可读格式），
 * 不中断、不杀任何线程，仅用于诊断卡住的位置。
 */
final class StallWatchdog {

    /** 每个线程最多输出的栈帧数（截断，避免日志爆炸）。 */
    private static final int MAX_FRAMES_PER_THREAD = 12;
    /** 最多输出的线程数。 */
    private static final int MAX_THREADS = 64;

    private StallWatchdog() {
    }

    /**
     * 采集当前 JVM 全部线程的栈（截断格式）：每个线程最多 {@value #MAX_FRAMES_PER_THREAD} 帧，
     * 最多 {@value #MAX_THREADS} 个线程；按线程名排序保证输出稳定。
     */
    static String captureThreadDump() {
        Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
        List<Thread> threads = new ArrayList<>(stacks.keySet());
        threads.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        StringBuilder sb = new StringBuilder(2048);
        for (int i = 0; i < threads.size() && i < MAX_THREADS; i++) {
            Thread thread = threads.get(i);
            StackTraceElement[] frames = stacks.get(thread);
            sb.append("  \"").append(thread.getName()).append('\"');
            if (thread.isDaemon()) {
                sb.append(" daemon");
            }
            sb.append(" prio=").append(thread.getPriority());
            sb.append(" alive=").append(thread.isAlive());
            sb.append('\n');
            if (frames == null || frames.length == 0) {
                sb.append("        (no stack frames)\n");
                continue;
            }
            int limit = Math.min(frames.length, MAX_FRAMES_PER_THREAD);
            for (int f = 0; f < limit; f++) {
                sb.append("        at ").append(frames[f]).append('\n');
            }
            if (frames.length > limit) {
                sb.append("        ... ").append(frames.length - limit).append(" more frames\n");
            }
        }
        if (threads.size() > MAX_THREADS) {
            sb.append("  ... ").append(threads.size() - MAX_THREADS).append(" more threads omitted\n");
        }
        if (sb.isEmpty()) {
            sb.append("  (no live threads)\n");
        }
        return sb.toString();
    }

    /**
     * 供测试/诊断使用的当前线程栈帧数（不做截断），用于断言采集逻辑可用。
     */
    static List<String> currentThreadTopFrames(int maxFrames) {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        List<String> result = new ArrayList<>(Math.min(maxFrames, frames.length));
        for (int i = 0; i < frames.length && i < maxFrames; i++) {
            result.add(frames[i].toString());
        }
        return Collections.unmodifiableList(result);
    }
}
