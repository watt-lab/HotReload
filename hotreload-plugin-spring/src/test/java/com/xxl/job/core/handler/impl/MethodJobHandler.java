package com.xxl.job.core.handler.impl;

import com.xxl.job.core.biz.model.ReturnT;
import com.xxl.job.core.handler.IJobHandler;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * 测试桩：对应 xxl-job-core 2.3/2.4 的 {@code MethodJobHandler}（字段名与构造器签名保持一致）。
 */
public class MethodJobHandler extends IJobHandler {

    private final Object target;
    private final Method method;
    private final Method initMethod;
    private final Method destroyMethod;

    public MethodJobHandler(Object target, Method method, Method initMethod, Method destroyMethod) {
        this.target = target;
        this.method = method;
        this.initMethod = initMethod;
        this.destroyMethod = destroyMethod;
    }

    public MethodJobHandler(Object target, Method method) {
        this(target, method, null, null);
    }

    @Override
    public ReturnT<String> execute(String param) throws Exception {
        Object bean = target;
        if (bean instanceof Class<?> clazz) {
            Constructor<?> constructor = clazz.getDeclaredConstructor();
            constructor.setAccessible(true);
            bean = constructor.newInstance();
        }
        method.setAccessible(true);
        Object result;
        if (method.getParameterCount() == 0) {
            result = method.invoke(bean);
        } else {
            result = method.invoke(bean, param);
        }
        if (result instanceof ReturnT<?> returnT) {
            @SuppressWarnings("unchecked")
            ReturnT<String> typed = (ReturnT<String>) returnT;
            return typed;
        }
        return ReturnT.SUCCESS(result == null ? null : String.valueOf(result));
    }
}
