package groovy.lang;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试用 GroovySystem stub：记录 MetaClassRegistry.removeMetaClass 调用。
 */
public final class GroovySystem {

    private static final MetaClassRegistry REGISTRY = new MetaClassRegistry();

    private GroovySystem() {
    }

    public static MetaClassRegistry getMetaClassRegistry() {
        return REGISTRY;
    }

    public static List<Class<?>> removedMetaClasses() {
        return REGISTRY.removed;
    }

    public static void reset() {
        REGISTRY.removed.clear();
    }

    public static final class MetaClassRegistry {

        private final List<Class<?>> removed = new ArrayList<>();

        public void removeMetaClass(Class<?> theClass) {
            removed.add(theClass);
        }
    }
}
