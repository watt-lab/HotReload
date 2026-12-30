package tech.powerjob.worker.core.processor;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.core.processor.TaskContext}
 * （仅保留测试用到的参数字段与 getter/setter）。
 */
public class TaskContext {

    private String jobParams;
    private String instanceParams;

    public String getJobParams() {
        return jobParams;
    }

    public TaskContext setJobParams(String jobParams) {
        this.jobParams = jobParams;
        return this;
    }

    public String getInstanceParams() {
        return instanceParams;
    }

    public TaskContext setInstanceParams(String instanceParams) {
        this.instanceParams = instanceParams;
        return this;
    }
}
