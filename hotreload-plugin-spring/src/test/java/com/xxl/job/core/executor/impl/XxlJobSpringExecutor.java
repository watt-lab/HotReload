package com.xxl.job.core.executor.impl;

import com.xxl.job.core.executor.XxlJobExecutor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

/**
 * 测试桩：对应 xxl-job-core 的 {@code XxlJobSpringExecutor}，保留 {@code applicationContext} 字段。
 */
public class XxlJobSpringExecutor extends XxlJobExecutor implements ApplicationContextAware {

    private ApplicationContext applicationContext;

    public XxlJobSpringExecutor() {
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    public ApplicationContext getApplicationContext() {
        return applicationContext;
    }
}
