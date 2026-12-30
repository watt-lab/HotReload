package tech.powerjob.worker.processor.impl;

import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;
import tech.powerjob.worker.core.processor.sdk.BasicProcessor;
import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.extension.processor.ProcessorDefinition;
import tech.powerjob.worker.extension.processor.ProcessorFactory;

import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.processor.impl.BuildInSpringMethodProcessorFactory}
 * （保留静态字段名 {@code jobHandlerRepository} 与「同名方法处理器重复注册抛 naming conflicts」的行为）。
 */
public class BuildInSpringMethodProcessorFactory implements ProcessorFactory {

    private static final List<String> jobHandlerRepository = new LinkedList<>();

    @Override
    public Set<String> supportTypes() {
        return Collections.singleton("BUILT_IN");
    }

    @Override
    public ProcessorBean build(ProcessorDefinition processorDefinition) {
        String info = processorDefinition.getProcessorInfo();
        if (info == null || !info.contains("#")) {
            return null;
        }
        String[] split = info.split("#");
        String methodName = split[1];
        if (jobHandlerRepository.contains(methodName)) {
            throw new IllegalStateException("jobhandler[" + methodName + "] naming conflicts.");
        }
        jobHandlerRepository.add(methodName);
        BasicProcessor processor = new BasicProcessor() {
            @Override
            public ProcessResult process(TaskContext context) {
                return new ProcessResult(true, "method:" + methodName);
            }
        };
        return new ProcessorBean().setProcessor(processor).setClassLoader(processor.getClass().getClassLoader());
    }

    /** 测试辅助：当前已登记的方法处理器名。 */
    public static List<String> snapshotForTest() {
        return new LinkedList<>(jobHandlerRepository);
    }

    /** 测试辅助：清空登记表。 */
    public static void clearForTest() {
        jobHandlerRepository.clear();
    }
}
