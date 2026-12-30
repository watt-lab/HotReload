package lab.watt.hotreload.plugin.spring;

import java.lang.annotation.Annotation;

/**
 * 注解检测工具：沿元注解递归判断（如 @Service / @RestController 都元注解了 @Component）。
 */
final class SpringAnnotations {

    private SpringAnnotations() {
    }

    static boolean hasAnnotation(Class<?> type, String annotationClassName) {
        return type != null && hasAnnotation(type.getAnnotations(), annotationClassName, 0);
    }

    static boolean hasAnnotation(Annotation[] annotations, String annotationClassName, int depth) {
        if (annotations == null || depth > 3) {
            return false;
        }
        for (Annotation annotation : annotations) {
            Class<? extends Annotation> annotationType = annotation.annotationType();
            if (annotationType.getName().equals(annotationClassName)) {
                return true;
            }
            if (hasAnnotation(annotationType.getAnnotations(), annotationClassName, depth + 1)) {
                return true;
            }
        }
        return false;
    }
}