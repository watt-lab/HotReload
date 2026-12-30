package com.xxl.job.core.executor;

import com.xxl.job.core.handler.IJobHandler;

/**
 * 测试桩：对应 xxl-job-core 的 {@code XxlJobExecutor} 静态注册入口（委托给 JobHandlerRepository）。
 */
public class XxlJobExecutor {

    public static void registJobHandler(String name, IJobHandler jobHandler) {
        JobHandlerRepository.registJobHandler(name, jobHandler);
    }

    public static IJobHandler loadJobHandler(String name) {
        return JobHandlerRepository.loadJobHandler(name);
    }

    public static IJobHandler removeJobHandler(String name) {
        return JobHandlerRepository.removeJobHandler(name);
    }
}
