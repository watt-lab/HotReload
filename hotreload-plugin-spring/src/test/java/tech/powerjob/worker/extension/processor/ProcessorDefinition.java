package tech.powerjob.worker.extension.processor;

import java.io.Serializable;
import java.util.Objects;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.extension.processor.ProcessorDefinition}
 * （equals/hashCode 与真实类一致：processorType + processorInfo）。
 */
public class ProcessorDefinition implements Serializable {

    private String processorType;
    private String processorInfo;

    public String getProcessorType() {
        return processorType;
    }

    public ProcessorDefinition setProcessorType(String processorType) {
        this.processorType = processorType;
        return this;
    }

    public String getProcessorInfo() {
        return processorInfo;
    }

    public ProcessorDefinition setProcessorInfo(String processorInfo) {
        this.processorInfo = processorInfo;
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ProcessorDefinition that = (ProcessorDefinition) o;
        return Objects.equals(processorType, that.processorType)
                && Objects.equals(processorInfo, that.processorInfo);
    }

    @Override
    public int hashCode() {
        return Objects.hash(processorType, processorInfo);
    }

    @Override
    public String toString() {
        return "ProcessorDefinition{processorType='" + processorType + "', processorInfo='" + processorInfo + "'}";
    }
}
