package tech.powerjob.worker.processor;

import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.extension.processor.ProcessorDefinition;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.processor.ProcessorLoader}。
 */
public interface ProcessorLoader {

    ProcessorBean load(ProcessorDefinition definition);
}
