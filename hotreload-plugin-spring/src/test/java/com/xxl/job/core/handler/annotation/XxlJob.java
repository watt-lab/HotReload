package com.xxl.job.core.handler.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 测试桩：对应 xxl-job-core 2.3/2.4 的 {@code @XxlJob} 注解（仅声明与真实库一致的关键属性）。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface XxlJob {

    String value();

    String init() default "";

    String destroy() default "";
}
