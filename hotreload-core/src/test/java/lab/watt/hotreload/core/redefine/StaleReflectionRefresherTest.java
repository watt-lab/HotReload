package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StaleReflectionRefresher} 测试：模拟 CGLIB 代理（目标类子类）在静态 final 字段缓存
 * 目标类 Member；重定义后应把声明类属于本次重定义类的缓存 Member 重绑为当前反射对象，
 * 其它类的缓存与非 Member 字段保持不变。
 */
class StaleReflectionRefresherTest {

    public static class Target {
        public int count;

        public Target() {
        }

        public String run(String input) {
            return input;
        }
    }

    /** 模拟 CGLIB 代理：继承目标类，在静态 final 字段缓存目标类的 Member。 */
    public static class RebindFixture extends Target {
        static final Method CACHED_METHOD;
        static final Method OTHER_METHOD;
        static final Constructor<?> CACHED_CTOR;
        static final Field CACHED_FIELD;
        static final String NOT_MEMBER = "keep";

        static {
            try {
                CACHED_METHOD = Target.class.getDeclaredMethod("run", String.class);
                OTHER_METHOD = String.class.getDeclaredMethod("length");
                CACHED_CTOR = Target.class.getDeclaredConstructor();
                CACHED_FIELD = Target.class.getDeclaredField("count");
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** 独立夹具用于幂等测试，避免被其它测试改写静态字段后相互影响。 */
    public static class IdempotentFixture extends Target {
        static final Method CACHED_METHOD = cachedMethod();

        private static Method cachedMethod() {
            try {
                return Target.class.getDeclaredMethod("run", String.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** 非生成类且与 Target 无继承关系：即使缓存了 Target 的 Method 也不在候选范围。 */
    public static class UnrelatedHolder {
        static final Method CACHED = cachedMethod();

        private static Method cachedMethod() {
            try {
                return Target.class.getDeclaredMethod("run", String.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    @Test
    void rebindsStaleMembersInGeneratedSubclassAndSkipsUnrelated() throws Exception {
        Method sentinelMethod = Object.class.getDeclaredMethod("toString");
        Constructor<?> sentinelCtor = Object.class.getDeclaredConstructor();
        Field sentinelField = Integer.class.getDeclaredField("value");

        int rebound = StaleReflectionRefresher.refresh(
                new Class<?>[]{RebindFixture.class, Target.class, UnrelatedHolder.class},
                List.of(Target.class),
                (redefined, stale) -> {
                    if (stale instanceof Method) {
                        return sentinelMethod;
                    }
                    if (stale instanceof Constructor<?>) {
                        return sentinelCtor;
                    }
                    if (stale instanceof Field) {
                        return sentinelField;
                    }
                    return null;
                });

        assertEquals(3, rebound, "应只重绑声明类为 Target 的三个静态 Member 字段");
        assertSame(sentinelMethod, readStatic(RebindFixture.class, "CACHED_METHOD"));
        assertSame(sentinelCtor, readStatic(RebindFixture.class, "CACHED_CTOR"));
        assertSame(sentinelField, readStatic(RebindFixture.class, "CACHED_FIELD"));
        assertSame(RebindFixture.OTHER_METHOD, readStatic(RebindFixture.class, "OTHER_METHOD"),
                "声明类非重定义类的 Member 不应改动");
        assertSame(UnrelatedHolder.CACHED, readStatic(UnrelatedHolder.class, "CACHED"),
                "非生成且非子类的类不在候选范围");
        assertEquals("keep", readStatic(RebindFixture.class, "NOT_MEMBER"));
    }

    @Test
    void freshResolverMapsStaleMemberToCurrentReflectionEquivalent() throws Exception {
        StaleReflectionRefresher.FreshResolver resolver = new StaleReflectionRefresher.FreshResolver();
        Method stale = Target.class.getDeclaredMethod("run", String.class);
        Member freshMethod = resolver.resolve(Target.class, stale);
        assertEquals(Target.class.getDeclaredMethod("run", String.class), freshMethod);
        assertEquals(Target.class.getDeclaredConstructor(),
                resolver.resolve(Target.class, Target.class.getDeclaredConstructor()));
        assertEquals(Target.class.getDeclaredField("count"),
                resolver.resolve(Target.class, Target.class.getDeclaredField("count")));
        // 重定义后已不存在的方法无法找到等价成员：返回 null，保守不重绑
        assertNull(resolver.resolve(Target.class, String.class.getDeclaredMethod("length")));
    }

    @Test
    void productionResolverRebindsCachedMethodToFreshEquivalent() throws Exception {
        int rebound = StaleReflectionRefresher.refresh(
                new Class<?>[]{IdempotentFixture.class, Target.class},
                List.of(Target.class),
                new StaleReflectionRefresher.FreshResolver());
        assertEquals(1, rebound);
        Object cached = readStatic(IdempotentFixture.class, "CACHED_METHOD");
        assertTrue(cached instanceof Method);
        Method method = (Method) cached;
        assertSame(Target.class, method.getDeclaringClass());
        assertEquals("run", method.getName());
        // 重绑后的 Member 来自重定义后的类，注解解析正常
        assertEquals(1, method.getParameterAnnotations().length);
    }

    private static Object readStatic(Class<?> cls, String name) throws Exception {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
