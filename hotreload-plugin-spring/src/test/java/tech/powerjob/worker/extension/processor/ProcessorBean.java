package tech.powerjob.worker.extension.processor;

import tech.powerjob.worker.core.processor.sdk.BasicProcessor;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.extension.processor.ProcessorBean}
 * （真实类用 Lombok {@code @Accessors(chain = true)}，setter 返回 this）。
 */
public class ProcessorBean {

    private transient BasicProcessor processor;
    private transient ClassLoader classLoader;

    public BasicProcessor getProcessor() {
        return processor;
    }

    public ProcessorBean setProcessor(BasicProcessor processor) {
        this.processor = processor;
        return this;
    }

    public ClassLoader getClassLoader() {
        return classLoader;
    }

    public ProcessorBean setClassLoader(ClassLoader classLoader) {
        this.classLoader = classLoader;
        return this;
    }
}
