package lab.watt.hotreload.plugin.spring;

import java.lang.reflect.Field;
import java.lang.ref.WeakReference;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Holds an atomic snapshot of a servlet FilterChainProxy's security chains. */
public final class SpringSecurityFilterState {
    private static final Map<Object, State> STATES = new WeakHashMap<>();
    private static final Map<Object, Object> PROXY_BY_FACTORY = new WeakHashMap<>();

    private SpringSecurityFilterState() { }

    /** Called on the request thread before FilterChainProxy reads its chain list. */
    public static synchronized void observe(Object proxy) {
        if (STATES.containsKey(proxy)) return;
        try {
            Class<?> type = proxy.getClass();
            while (type != null && !type.getName().equals("org.springframework.security.web.FilterChainProxy")) {
                type = type.getSuperclass();
            }
            if (type == null) return;
            Field field = type.getDeclaredField("filterChains");
            field.setAccessible(true);
            Object value = field.get(proxy);
            if (value instanceof List<?> list) {
                State state = new State(list);
                field.set(proxy, state.chains);
                STATES.put(proxy, state);
            }
        } catch (ReflectiveOperationException ignored) {
            // A different Spring Security implementation is not supported.
        }
    }

    static synchronized void rememberProxy(Object beanFactory, Object proxy) {
        if (beanFactory != null && proxy != null) PROXY_BY_FACTORY.put(beanFactory, proxy);
    }

    static synchronized Object proxyForFactory(Object beanFactory) {
        return beanFactory == null ? null : PROXY_BY_FACTORY.get(beanFactory);
    }

    /** Currently active chain instance for a chain bean name, or null when unknown. */
    static synchronized Object currentChainFor(Object proxy, String beanName) {
        State state = STATES.get(proxy);
        return state == null ? null : state.currentByName.get(beanName);
    }

    /**
     * Replaces the whole chain list (additions, removals and reordering included) while keeping
     * the same FilterChainProxy instance, so callers that cached it stay valid.
     *
     * @param oldToNew old chain instance -> new chain instance (used by {@link #resolveBean})
     * @param byName   chain bean name -> new chain instance
     */
    static synchronized boolean replaceAll(Object proxy, Object beanFactory, List<Object> newChains,
                                           Map<Object, Object> oldToNew, Map<String, Object> byName) {
        State state = STATES.get(proxy);
        if (state == null || newChains == null || newChains.isEmpty()) return false;
        Object owner = state.beanFactory == null ? null : state.beanFactory.get();
        if (owner != null && owner != beanFactory) return false;
        if (oldToNew != null && !oldToNew.isEmpty()) {
            // 之前映射到旧链的原始单例，继续串联到新链
            for (Map.Entry<Object, Object> entry : new ArrayList<>(state.current.entrySet())) {
                Object mapped = oldToNew.get(entry.getValue());
                if (mapped != null) state.current.put(entry.getKey(), mapped);
            }
            for (Map.Entry<Object, Object> entry : oldToNew.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    state.current.put(entry.getKey(), entry.getValue());
                }
            }
        }
        if (byName != null) state.currentByName.putAll(byName);
        state.chains.update(newChains);
        state.beanFactory = new WeakReference<>(beanFactory);
        return true;
    }

    /** Resolve the original singleton to the current chain for later BeanFactory lookups. */
    public static synchronized Object resolveBean(Object beanFactory, Object bean, Class<?> requiredType) {
        for (State state : STATES.values()) {
            if (state.beanFactory == null || state.beanFactory.get() != beanFactory) continue;
            Object current = state.current.get(bean);
            if (current != null && (requiredType == null || requiredType.isInstance(current))) return current;
        }
        return bean;
    }

    static synchronized boolean isObserved(Object proxy) { return STATES.containsKey(proxy); }

    private static final class State {
        final SnapshotList chains;
        final Map<Object, Object> current = new IdentityHashMap<>();
        final Map<String, Object> currentByName = new HashMap<>();
        WeakReference<Object> beanFactory;
        State(List<?> initial) { this.chains = new SnapshotList(initial); }
    }

    private static final class SnapshotList extends AbstractList<Object> {
        private final AtomicReference<List<Object>> current;
        SnapshotList(List<?> initial) { current = new AtomicReference<>(List.copyOf(initial)); }
        List<Object> snapshot() { return current.get(); }
        void update(List<Object> next) { current.set(List.copyOf(next)); }
        @Override public Object get(int index) { return current.get().get(index); }
        @Override public int size() { return current.get().size(); }
        @Override public Iterator<Object> iterator() { return current.get().iterator(); }
    }
}
