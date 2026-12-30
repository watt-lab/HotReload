package com.xxl.job.core.biz.model;

/**
 * 测试桩：对应 xxl-job-core 的 {@code ReturnT} 返回模型。
 */
public class ReturnT<T> {

    public static final int SUCCESS_CODE = 200;
    public static final int FAIL_CODE = 500;

    private int code;
    private String msg;
    private T content;

    public ReturnT() {
    }

    public ReturnT(int code, String msg) {
        this.code = code;
        this.msg = msg;
    }

    public ReturnT(T content) {
        this.code = SUCCESS_CODE;
        this.msg = null;
        this.content = content;
    }

    public static <T> ReturnT<T> SUCCESS(T content) {
        return new ReturnT<>(content);
    }

    public static <T> ReturnT<T> FAIL(String msg) {
        return new ReturnT<>(FAIL_CODE, msg);
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public String getMsg() {
        return msg;
    }

    public void setMsg(String msg) {
        this.msg = msg;
    }

    public T getContent() {
        return content;
    }

    public void setContent(T content) {
        this.content = content;
    }
}
