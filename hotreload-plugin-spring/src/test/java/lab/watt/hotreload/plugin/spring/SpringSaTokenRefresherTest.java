package lab.watt.hotreload.plugin.spring;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.annotation.SaMode;
import cn.dev33.satoken.strategy.SaAnnotationStrategy;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringSaTokenRefresher} 回归测试：基于本地离线仓库真实 sa-token-core 1.45.0。
 *
 * <p>验证审计结论：Sa-Token 注解策略（{@code SaAnnotationStrategy} / {@code SaStrategy}）每次均直接读取
 * {@code AnnotatedElement.getAnnotation(...)}，没有框架级方法注解缓存；因此本刷新器为安全 no-op，
 * 调用后注解读取能力、处理器映射与策略单例保持不变；空输入、非 Sa-Token 类、类加载器屏蔽 Sa-Token 等路径均不抛异常。</p>
 */
class SpringSaTokenRefresherTest {

    static class PermissionController {
        @SaCheckPermission("user:add")
        public void add() {
        }

        @SaCheckRole("admin")
        @SaCheckPermission(value = {"user:update", "user:delete"}, mode = SaMode.OR)
        public void update() {
        }
    }

    @Test
    void refreshIsSafeNoOpAndKeepsAnnotationLookupIntact() throws Exception {
        Method add = PermissionController.class.getDeclaredMethod("add");
        Method update = PermissionController.class.getDeclaredMethod("update");
        var getAnnotationBefore = SaAnnotationStrategy.instance.getAnnotation;
        Map<Class<?>, ?> handlersBefore = SaAnnotationStrategy.instance.annotationHandlerMap;

        SaCheckPermission addAnnotation = (SaCheckPermission)
                SaAnnotationStrategy.instance.getAnnotation.apply(add, SaCheckPermission.class);
        assertNotNull(addAnnotation);
        assertEquals("user:add", addAnnotation.value()[0]);
        assertTrue(SaAnnotationStrategy.instance.isAnnotationPresent.apply(add, SaCheckPermission.class));
        SaCheckPermission updateAnnotation = (SaCheckPermission)
                SaAnnotationStrategy.instance.getAnnotation.apply(update, SaCheckPermission.class);
        assertNotNull(updateAnnotation);
        assertEquals(SaMode.OR, updateAnnotation.mode());
        assertEquals(2, updateAnnotation.value().length);
        assertNotNull(SaAnnotationStrategy.instance.getAnnotation.apply(update, SaCheckRole.class));

        assertDoesNotThrow(() -> SpringSaTokenRefresher.refreshForClasses(
                List.of(PermissionController.class, PermissionController.class)));

        // 策略单例及函数式字段未被替换/清空，处理器映射完整保留
        assertSame(getAnnotationBefore, SaAnnotationStrategy.instance.getAnnotation);
        assertSame(handlersBefore, SaAnnotationStrategy.instance.annotationHandlerMap);
        assertTrue(handlersBefore.containsKey(SaCheckPermission.class));
        assertTrue(handlersBefore.containsKey(SaCheckRole.class));

        // 重定义后的注解读取仍由当前类元数据实时提供
        assertNotNull(SaAnnotationStrategy.instance.getAnnotation.apply(add, SaCheckPermission.class));
        assertNotNull(SaAnnotationStrategy.instance.getAnnotation.apply(update, SaCheckPermission.class));
        assertNotNull(SaAnnotationStrategy.instance.getAnnotation.apply(update, SaCheckRole.class));
    }

    @Test
    void annotationStrategyDelegatesToElementWithoutCaching() throws Exception {
        MutableElement element = new MutableElement();
        SaCheckPermission annotation = PermissionController.class
                .getDeclaredMethod("add")
                .getAnnotation(SaCheckPermission.class);
        assertNotNull(annotation);
        element.current = annotation;
        assertSame(annotation,
                SaAnnotationStrategy.instance.getAnnotation.apply(element, SaCheckPermission.class));
        element.current = null;
        assertNull(SaAnnotationStrategy.instance.getAnnotation.apply(element, SaCheckPermission.class));
        element.current = annotation;
        assertSame(annotation,
                SaAnnotationStrategy.instance.getAnnotation.apply(element, SaCheckPermission.class));
    }

    @Test
    void emptyOrUnrelatedInputIsNoOp() {
        assertDoesNotThrow(() -> SpringSaTokenRefresher.refreshForClasses(null));
        assertDoesNotThrow(() -> SpringSaTokenRefresher.refreshForClasses(List.of()));
        assertDoesNotThrow(() -> SpringSaTokenRefresher.refreshForClasses(List.of(String.class, Object.class)));
        assertTrue(SaAnnotationStrategy.instance.annotationHandlerMap.containsKey(SaCheckPermission.class));
    }

    @Test
    void skipsSafelyWhenSaTokenClassesAreNotLoadable() {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(new ClassLoader(original) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("cn.dev33.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            assertDoesNotThrow(() -> SpringSaTokenRefresher.refreshForClasses(
                    List.of(PermissionController.class)));
            assertTrue(SaAnnotationStrategy.instance.annotationHandlerMap.containsKey(SaCheckPermission.class));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /** 可切换注解返回值的 {@link AnnotatedElement}，用于验证 Sa-Token 每次实时读取注解而不缓存。 */
    private static final class MutableElement implements AnnotatedElement {
        private Annotation current;

        @Override
        public boolean isAnnotationPresent(Class<? extends Annotation> annotationClass) {
            return getAnnotation(annotationClass) != null;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends Annotation> T getAnnotation(Class<T> annotationClass) {
            return annotationClass != null && annotationClass.isInstance(current) ? (T) current : null;
        }

        @Override
        public Annotation[] getAnnotations() {
            return current == null ? new Annotation[0] : new Annotation[]{current};
        }

        @Override
        public Annotation[] getDeclaredAnnotations() {
            return getAnnotations();
        }
    }
}
