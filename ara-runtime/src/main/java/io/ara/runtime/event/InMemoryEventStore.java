package io.ara.runtime.event;

import io.ara.core.agent.AgentResponse;
import io.ara.core.event.AraEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link EventStore} in memory: open deliveries in full, completed events reduced to their key,
 * and only the most recent {@code keyLimit} keys remembered.
 *
 * <p>The bound is the point. A process that runs for months must not grow with every event it has
 * ever seen; a key evicted after 10,000 newer ones belongs to an event its source acknowledged
 * long ago and will not return. An event whose deliveries are still open is never evicted.
 *
 * <p>Thread-safe: every method holds this object's monitor, and none does I/O inside it.
 */
final class InMemoryEventStore implements EventStore {

    private final int keyLimit;
    /** Open deliveries per event key, in arrival order. */
    private final Map<String, Open> open = new LinkedHashMap<>();
    /** Keys of events whose deliveries are all complete, oldest first. */
    private final Set<String> done = new LinkedHashSet<>();

    private record Open(AraEvent event, Set<String> triggerIds) { }

    InMemoryEventStore(int keyLimit) {
        if (keyLimit < 1) throw new IllegalArgumentException("keyLimit must be positive");
        this.keyLimit = keyLimit;
    }

    @Override
    public synchronized boolean store(AraEvent event, List<String> triggerIds) {
        String key = event.key();
        if (open.containsKey(key) || done.contains(key)) {
            return false;
        }
        if (triggerIds.isEmpty()) {
            remember(key);
        } else {
            open.put(key, new Open(event, new LinkedHashSet<>(triggerIds)));
        }
        return true;
    }

    @Override
    public synchronized void completed(AraEvent event, String triggerId, AgentResponse response) {
        Open entry = open.get(event.key());
        if (entry == null) {
            return;
        }
        entry.triggerIds().remove(triggerId);
        if (entry.triggerIds().isEmpty()) {
            open.remove(event.key());
            remember(event.key());
        }
    }

    @Override
    public synchronized List<PendingDelivery> pending() {
        List<PendingDelivery> result = new ArrayList<>();
        for (Open entry : open.values()) {
            entry.triggerIds().forEach(triggerId -> result.add(new PendingDelivery(entry.event(), triggerId)));
        }
        return result;
    }

    private void remember(String key) {
        done.add(key);
        if (done.size() > keyLimit) {
            String oldest = done.iterator().next();
            done.remove(oldest);
        }
    }
}
