package com.xxl.job.core.handler;

import com.xxl.job.core.biz.model.ReturnT;

/**
 * 测试桩：对应 xxl-job-core 的抽象类 {@code IJobHandler}。
 */
public abstract class IJobHandler {

    public abstract ReturnT<String> execute(String param) throws Exception;

    public void init() {
    }

    public void destroy() {
    }
}
