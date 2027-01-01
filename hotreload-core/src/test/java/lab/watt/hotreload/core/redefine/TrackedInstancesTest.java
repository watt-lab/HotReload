package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TrackedInstances} 单元测试：按 Class 快照、按身份去重、异常隔离与清理。
 */
class TrackedInstancesTest {

    static class Sample {
        private final int id;

        private Sample(int id) {
            this.id = id;
        }
    }

    private static final class EqualsAlwaysTrue {
        @Override
        public boolean equals(Object obj) {
            return true;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void registersSnapshotsAndDeduplicatesByIdentity() {
        Class<?> type = Sample.class;
        TrackedInstances.clear(type);
        assertFalse(TrackedInstances.hasTracked(type));

        Sample first = new Sample(1);
        Sample second = new Sample(2);
        TrackedInstances.register(first);
        TrackedInstances.register(first);
        TrackedInstances.register(second);

        assertTrue(TrackedInstances.hasTracked(type));
        List<Object> snapshot = TrackedInstances.snapshot(type);
        assertEquals(2, snapshot.size(), "同一实例重复注册应按身份去重");
        assertSame(first, snapshot.get(0));
        assertSame(second, snapshot.get(1));
        assertEquals(2, TrackedInstances.count(type));

        TrackedInstances.clear(type);
        assertFalse(TrackedInstances.hasTracked(type));
        assertTrue(TrackedInstances.snapshot(type).isEmpty());
    }

    @Test
    void usesIdentityInsteadOfEqualsAndHashCode() {
        Class<?> type = EqualsAlwaysTrue.class;
        TrackedInstances.clear(type);

        EqualsAlwaysTrue a = new EqualsAlwaysTrue();
        EqualsAlwaysTrue b = new EqualsAlwaysTrue();
        TrackedInstances.register(a);
        TrackedInstances.register(b);

        List<Object> snapshot = TrackedInstances.snapshot(type);
        assertEquals(2, snapshot.size(), "equals 恒为 true 的不同实例不得被合并");
        assertSame(a, snapshot.get(0));
        assertSame(b, snapshot.get(1));
        TrackedInstances.clear(type);
    }

    @Test
    void isolateNullAndUnknownTypeLookups() {
        TrackedInstances.register(null);
        assertFalse(TrackedInstances.hasTracked(null));
        assertTrue(TrackedInstances.snapshot(null).isEmpty());
        assertEquals(0, TrackedInstances.count(null));
    }

    @Test
    void snapshotForCoversTrackedSubclassInstances() {
        Class<?> base = Sample.class;
        TrackedInstances.clear(base);
        Sample baseInstance = new Sample(1);
        TrackedInstances.register(baseInstance);

        SubClass sub = new SubClass(2);
        TrackedInstances.register(sub);

        List<Object> snapshot = TrackedInstances.snapshotFor(base);
        assertTrue(snapshot.contains(baseInstance), "应包含基类自身实例");
        assertTrue(snapshot.contains(sub), "应包含已跟踪子类实例");
        assertEquals(2, snapshot.size());
        TrackedInstances.clear(base);
    }

    private static final class SubClass extends Sample {
        private SubClass(int id) {
            super(id);
        }
    }
}
