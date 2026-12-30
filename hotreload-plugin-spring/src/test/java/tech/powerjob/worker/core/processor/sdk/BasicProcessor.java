package tech.powerjob.worker.core.processor.sdk;

import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.core.processor.sdk.BasicProcessor}。
 */
public interface BasicProcessor {

    ProcessResult process(TaskContext context) throws Exception;
}
