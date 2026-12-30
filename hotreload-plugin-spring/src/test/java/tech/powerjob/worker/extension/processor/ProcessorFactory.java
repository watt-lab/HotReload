package tech.powerjob.worker.extension.processor;

import java.util.Set;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.extension.processor.ProcessorFactory}。
 */
public interface ProcessorFactory {

    Set<String> supportTypes();

    ProcessorBean build(ProcessorDefinition processorDefinition);
}
