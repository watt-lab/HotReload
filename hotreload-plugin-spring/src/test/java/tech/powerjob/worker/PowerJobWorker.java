package tech.powerjob.worker;

import tech.powerjob.worker.common.WorkerRuntime;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.PowerJobWorker}
 * （真实类持有 {@code protected final WorkerRuntime workerRuntime} 字段；桩类省略启动逻辑以便测试注入）。
 */
public class PowerJobWorker {

    protected final WorkerRuntime workerRuntime;

    public PowerJobWorker(WorkerRuntime workerRuntime) {
        this.workerRuntime = workerRuntime;
    }

    public WorkerRuntime getWorkerRuntime() {
        return workerRuntime;
    }
}
