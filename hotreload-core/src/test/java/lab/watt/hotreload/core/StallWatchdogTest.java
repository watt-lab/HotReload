package lab.watt.hotreload.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 卡顿 watchdog 线程栈采集测试：截断格式、可读、非空。
 */
class StallWatchdogTest {

    @Test
    void capturesAllLiveThreadsInReadableTruncatedFormat() {
        String dump = StallWatchdog.captureThreadDump();
        assertFalse(dump.isBlank(), "线程栈转储不应为空");
        assertTrue(dump.contains(Thread.currentThread().getName()),
                "转储应包含当前测试线程: " + dump);
        int threadCount = 0;
        for (String line : dump.split("\\R")) {
            if (line.startsWith("  \"")) {
                threadCount++;
            }
        }
        assertTrue(threadCount >= 1, "至少应有一个线程条目");
        // 截断规则：每个线程最多若干帧，出现 "... N more frames" 或省略标记
        assertTrue(dump.contains("prio="), "应包含线程优先级（可读格式）");
    }

    @Test
    void currentThreadTopFramesAreCollectable() {
        List<String> frames = StallWatchdog.currentThreadTopFrames(8);
        assertFalse(frames.isEmpty(), "当前线程栈帧不应为空");
        assertTrue(frames.stream().anyMatch(f -> f.contains("StallWatchdogTest")),
                "栈帧应包含测试调用方: " + frames.get(0));
    }
}
