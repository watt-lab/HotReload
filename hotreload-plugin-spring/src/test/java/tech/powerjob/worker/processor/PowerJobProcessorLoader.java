package tech.powerjob.worker.processor;

import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.extension.processor.ProcessorDefinition;
import tech.powerjob.worker.extension.processor.ProcessorFactory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.processor.PowerJobProcessorLoader}
 * （保留真实类字段名 {@code processorFactoryList} / {@code def2Bean} 与 {@code computeIfAbsent} 缓存语义）。
 */
public class PowerJobProcessorLoader implements ProcessorLoader {

    private final List<ProcessorFactory> processorFactoryList;
    private final Map<ProcessorDefinition, ProcessorBean> def2Bean = new ConcurrentHashMap<>(128);

    public PowerJobProcessorLoader(List<ProcessorFactory> processorFactoryList) {
        this.processorFactoryList = processorFactoryList;
    }

    @Override
    public ProcessorBean load(ProcessorDefinition definition) {
        return def2Bean.computeIfAbsent(definition, ignore -> {
            final String processorType = definition.getProcessorType();
            for (ProcessorFactory pf : processorFactoryList) {
                if (!Optional.ofNullable(pf.supportTypes()).orElse(Collections.emptySet()).contains(processorType)) {
                    continue;
                }
                try {
                    ProcessorBean bean = pf.build(definition);
                    if (bean != null) {
                        return bean;
                    }
                } catch (Throwable ignored) {
                    // 与真实实现一致：单个工厂失败继续尝试下一个
                }
            }
            throw new IllegalStateException("fetch Processor failed, definition=" + definition);
        });
    }

    /** 测试辅助：当前缓存条目数。 */
    public int cachedSizeForTest() {
        return def2Bean.size();
    }
}
