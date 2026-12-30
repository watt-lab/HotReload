package tech.powerjob.worker.common;

import tech.powerjob.worker.processor.ProcessorLoader;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.common.WorkerRuntime}
 * （真实类用 Lombok {@code @Data}，仅保留处理加载器字段及 getter/setter）。
 */
public class WorkerRuntime {

    private ProcessorLoader processorLoader;

    public ProcessorLoader getProcessorLoader() {
        return processorLoader;
    }

    public void setProcessorLoader(ProcessorLoader processorLoader) {
        this.processorLoader = processorLoader;
    }
}
