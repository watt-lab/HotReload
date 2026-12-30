package tech.powerjob.worker.core.processor;

/**
 * 测试桩：对应 PowerJob 4.x 的 {@code tech.powerjob.worker.core.processor.ProcessResult}
 * （保留 success / msg 字段与常用构造器）。
 */
public class ProcessResult {

    private boolean success = false;
    private String msg;

    public ProcessResult() {
    }

    public ProcessResult(boolean success) {
        this.success = success;
    }

    public ProcessResult(boolean success, String msg) {
        this.success = success;
        this.msg = msg;
    }

    public static ProcessResult success() {
        return new ProcessResult(true);
    }

    public static ProcessResult success(String msg) {
        return new ProcessResult(true, msg);
    }

    public static ProcessResult fail(String msg) {
        return new ProcessResult(false, msg);
    }

    public boolean isSuccess() {
        return success;
    }

    public ProcessResult setSuccess(boolean success) {
        this.success = success;
        return this;
    }

    public String getMsg() {
        return msg;
    }

    public ProcessResult setMsg(String msg) {
        this.msg = msg;
        return this;
    }
}
