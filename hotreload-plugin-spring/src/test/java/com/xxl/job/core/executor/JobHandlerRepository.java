package com.xxl.job.core.executor;

import com.xxl.job.core.handler.IJobHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 测试桩：对应 xxl-job-core 的 {@code JobHandlerRepository}（静态注册表 + 静态入口）。
 * 额外提供测试钩子用于模拟单个任务注册失败与重置全局注册表。
 */
public class JobHandlerRepository {

    private static final ConcurrentMap<String, IJobHandler> jobHandlerRepository = new ConcurrentHashMap<>();

    private static volatile String failOnRegisterName;

    public static IJobHandler registJobHandler(String name, IJobHandler jobHandler) {
        if (name != null && name.equals(failOnRegisterName)) {
            throw new IllegalStateException("simulated xxl-job handler registration failure for '" + name + "'");
        }
        return jobHandlerRepository.put(name, jobHandler);
    }

    public static IJobHandler loadJobHandler(String name) {
        return jobHandlerRepository.get(name);
    }

    public static IJobHandler removeJobHandler(String name) {
        return jobHandlerRepository.remove(name);
    }

    // ---- 测试辅助（真实库无此方法） ----

    public static void failOnRegister(String name) {
        failOnRegisterName = name;
    }

    public static void clearForTest() {
        jobHandlerRepository.clear();
        failOnRegisterName = null;
    }

    public static Map<String, IJobHandler> snapshotForTest() {
        return new LinkedHashMap<>(jobHandlerRepository);
    }
}
