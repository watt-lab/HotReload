package lab.watt.hotreload.plugin.spring;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Tracks mappings registered explicitly through Spring's public API. */
public final class SpringMvcManualMappings {
    private static final Map<Object, Set<Object>> MAPPINGS = new WeakHashMap<>();
    private static final ThreadLocal<Boolean> REBUILDING = ThreadLocal.withInitial(() -> false);

    private SpringMvcManualMappings() { }

    public static synchronized void registered(Object handlerMapping, Object mapping) {
        if (!REBUILDING.get()) {
            MAPPINGS.computeIfAbsent(handlerMapping, ignored -> new HashSet<>()).add(mapping);
        }
    }

    public static synchronized void unregistered(Object handlerMapping, Object mapping) {
        if (!REBUILDING.get()) {
            Set<Object> mappings = MAPPINGS.get(handlerMapping);
            if (mappings != null) mappings.remove(mapping);
        }
    }

    static synchronized Set<Object> snapshot(Object handlerMapping) {
        return new HashSet<>(MAPPINGS.getOrDefault(handlerMapping, Collections.emptySet()));
    }

    static void beginRebuild() { REBUILDING.set(true); }
    static void endRebuild() { REBUILDING.remove(); }
}
