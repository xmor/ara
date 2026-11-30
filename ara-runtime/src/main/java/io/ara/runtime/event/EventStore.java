package io.ara.runtime.event;

import io.ara.core.agent.AgentResponse;
import io.ara.core.event.AraEvent;

import java.util.List;

/**
 * The broker's inbox: every published event, and which of its deliveries are still open.
 *
 * <p>Two guarantees rest on it. <b>Idempotence</b>: {@link #store} refuses an event whose
 * {@link AraEvent#key()} it has already seen, so a source that returns the same mail twice (it
 * crashed before acknowledging) starts nothing twice. <b>No loss</b>: the event — attachments
 * included — is kept until each of its deliveries has completed, so a restart can run again what
 * was interrupted ({@link #pending()}). Afterwards the content may go; only the key must be
 * remembered for as long as a source could repeat it.
 *
 * <p>{@link #inMemory()} gives neither across a restart and remembers a bounded number of keys:
 * enough for tests and for an application that keeps no history. A persistent implementation
 * (Studio's, on its database) gives both.
 *
 * <p>Implementations must be thread-safe: deliveries complete concurrently.
 */
public interface EventStore {

    /** An event still owed to a trigger. */
    record PendingDelivery(AraEvent event, String triggerId) { }

    /**
     * Stores {@code event} with one open delivery per id in {@code triggerIds} (possibly none: the
     * key is still remembered, so the event is not processed again). Returns {@code false}, and
     * stores nothing, when the key is already known.
     */
    boolean store(AraEvent event, List<String> triggerIds);

    /** Closes the delivery of {@code event} to {@code triggerId} with its outcome. */
    void completed(AraEvent event, String triggerId, AgentResponse response);

    /** Every delivery stored and not yet completed, oldest event first. */
    List<PendingDelivery> pending();

    /** A store kept in memory that remembers the most recent 10,000 keys. */
    static EventStore inMemory() {
        return new InMemoryEventStore(10_000);
    }
}
