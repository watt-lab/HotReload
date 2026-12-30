package org.apache.dubbo.config.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 测试桩：本地仓库没有 Dubbo 依赖，用同名 FQCN 注解验证 {@code SpringDubboRefresher} 的反射实现。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE})
public @interface DubboService {

    String version() default "";

    String group() default "";

    int timeout() default 0;

    String interfaceName() default "";

    String ref() default "";
}
