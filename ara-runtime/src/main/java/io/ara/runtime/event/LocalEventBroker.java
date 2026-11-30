package io.ara.runtime.event;

import io.ara.core.agent.AgentFuture;
import io.ara.core.agent.AgentResponse;
import io.ara.core.common.AgentId;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventSource;
import io.ara.core.event.EventTrigger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-JVM {@link EventBroker}: triggers and sources in memory, events in an {@link EventStore},
 * runs through a {@link TriggerDispatcher} shared with the scheduler.
 *
 * <p><b>Order of a poll.</b> {@code poll → store → acknowledge → dispatch}. The event is stored
 * before the source is told it may forget it, so a crash between the two loses nothing (the
 * source returns it again and the store's deduplication drops the repeat). It is acknowledged
 * before the run, not after: a mail is marked read once ARA holds it, whatever the agent then
 * does with it — retrying a failed run is the store's and the application's job, and tying the
 * mailbox to the run's outcome would make a mail that always fails come back forever.
 *
 * <p><b>Threads.</b> Each source is polled on its own fixed-delay task, so a slow mailbox never
 * delays another. {@link #pollNow} and the scheduled task of the same source take the same
 * {@link ReentrantLock}, held across the poll's I/O on purpose: it is what keeps two polls of one
 * source from reading the same messages at once, and a {@code ReentrantLock} does not pin a
 * virtual thread's carrier as a monitor would.
 *
 * <p>Thread-safe.
 */
public final class LocalEventBroker implements EventBroker {

    private static final Logger log = LoggerFactory.getLogger(LocalEventBroker.class);

    private final TriggerDispatcher dispatcher;
    private final EventStore store;
    private final TriggerListener listener;
    private final ScheduledExecutorService pollExecutor = Executors.newScheduledThreadPool(
            2, Thread.ofVirtual().name("ara-event-poll-", 0).factory());
    private final Map<String, EventTrigger> triggers = new ConcurrentHashMap<>();
    private final Map<String, Polled> sources = new ConcurrentHashMap<>();
    /** Closes the delivery in the store, then tells the application. */
    private final TriggerListener storing;

    /** A source with its polling task and the lock that keeps its polls one at a time. */
    private record Polled(EventSource source, ScheduledFuture<?> task, ReentrantLock lock) { }

    /**
     * @param dispatcher the dispatcher runs go through; shared with the scheduler, not owned
     * @param store      where events and open deliveries are kept
     * @param listener   the application's observer of every run this broker starts
     */
    public LocalEventBroker(TriggerDispatcher dispatcher, EventStore store, TriggerListener listener) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher must not be null");
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.listener = Objects.requireNonNull(listener, "listener must not be null");
        this.storing = new TriggerListener() {
            @Override
            public void onFire(EventTrigger trigger, AraEvent event) {
                LocalEventBroker.this.listener.onFire(trigger, event);
            }

            @Override
            public void onComplete(EventTrigger trigger, AraEvent event, AgentResponse response) {
                // The store first: a listener that throws must not leave the delivery open.
                try {
                    store.completed(event, trigger.id(), response);
                } finally {
                    LocalEventBroker.this.listener.onComplete(trigger, event, response);
                }
            }
        };
    }

    // ── triggers ──────────────────────────────────────────────────────────────

    @Override
    public void putTrigger(EventTrigger trigger) {
        Objects.requireNonNull(trigger, "trigger must not be null");
        triggers.put(trigger.id(), trigger);
        log.info("[Events] trigger '{}' → {} active={}", trigger.id(), trigger.target().value(), trigger.active());
    }

    @Override
    public void removeTrigger(String triggerId) {
        if (triggers.remove(triggerId) == null) {
            throw new NoSuchElementException("No trigger registered with id: " + triggerId);
        }
        dispatcher.forget(triggerId);
        log.info("[Events] trigger '{}' removed", triggerId);
    }

    @Override
    public Optional<EventTrigger> trigger(String triggerId) {
        return Optional.ofNullable(triggers.get(triggerId));
    }

    @Override
    public List<EventTrigger> triggers() {
        return List.copyOf(triggers.values());
    }

    // ── sources ───────────────────────────────────────────────────────────────

    @Override
    public void putSource(String sourceId, EventSource source) {
        Objects.requireNonNull(sourceId, "sourceId must not be null");
        Objects.requireNonNull(source, "source must not be null");
        Duration interval = Objects.requireNonNull(source.interval(), "source interval must not be null");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("source interval must be positive");
        }
        ReentrantLock lock = new ReentrantLock();
        ScheduledFuture<?> task = pollExecutor.scheduleWithFixedDelay(
                () -> pollSafely(sourceId), 0, interval.toMillis(), TimeUnit.MILLISECONDS);
        Polled previous = sources.put(sourceId, new Polled(source, task, lock));
        if (previous != null) {
            shutDown(sourceId, previous);
        }
        log.info("[Events] source '{}' polled every {}", sourceId, interval);
    }

    @Override
    public void removeSource(String sourceId) {
        Polled removed = sources.remove(sourceId);
        if (removed == null) {
            throw new NoSuchElementException("No source registered with id: " + sourceId);
        }
        shutDown(sourceId, removed);
        log.info("[Events] source '{}' removed", sourceId);
    }

    @Override
    public int pollNow(String sourceId) throws Exception {
        Polled polled = sources.get(sourceId);
        if (polled == null) {
            throw new NoSuchElementException("No source registered with id: " + sourceId);
        }
        return poll(polled);
    }

    /**
     * The scheduled poll: never lets an exception escape, because one thrown from a
     * {@code scheduleWithFixedDelay} task silently cancels every later run of it — a mailbox that
     * was unreachable once would never be polled again.
     */
    private void pollSafely(String sourceId) {
        Polled polled = sources.get(sourceId);
        if (polled == null) {
            return;
        }
        try {
            poll(polled);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            log.warn("[Events] source '{}' could not be polled: {}", sourceId, t.getMessage());
        }
    }

    private int poll(Polled polled) throws Exception {
        polled.lock().lockInterruptibly();
        try {
            int published = 0;
            for (AraEvent event : polled.source().poll()) {
                published += publish(event) > 0 ? 1 : 0;
                polled.source().acknowledge(event);
            }
            return published;
        } finally {
            polled.lock().unlock();
        }
    }

    private static void shutDown(String sourceId, Polled polled) {
        polled.task().cancel(false);
        try {
            polled.source().close();
        } catch (Exception e) {
            log.warn("[Events] source '{}' failed to close: {}", sourceId, e.getMessage());
        }
    }

    // ── events ────────────────────────────────────────────────────────────────

    @Override
    public int publish(AraEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        List<EventTrigger> matching = triggers.values().stream()
                .filter(EventTrigger::active)
                .filter(trigger -> EventFilters.matches(trigger.filter(), event))
                .toList();
        if (!store.store(event, matching.stream().map(EventTrigger::id).toList())) {
            log.debug("[Events] '{}' already seen — ignored", event.key());
            return 0;
        }
        if (log.isDebugEnabled()) {
            log.debug("[Events] '{}' {} → {} trigger(s)", event.key(), event.type(), matching.size());
        }
        matching.forEach(trigger -> dispatcher.dispatch(trigger, event, storing));
        return matching.size();
    }

    @Override
    public AgentFuture redeliver(String triggerId, AraEvent event) {
        EventTrigger trigger = triggers.get(triggerId);
        if (trigger == null) {
            throw new NoSuchElementException("No trigger registered with id: " + triggerId);
        }
        return dispatcher.dispatchNow(trigger, Objects.requireNonNull(event, "event must not be null"), storing);
    }

    @Override
    public int resumePending() {
        int resumed = 0;
        for (EventStore.PendingDelivery pending : store.pending()) {
            EventTrigger trigger = triggers.get(pending.triggerId());
            if (trigger == null || !trigger.active()) {
                // A removed trigger leaves no agent to name; the response still needs one.
                AgentId agent = trigger == null ? AgentId.of("unknown") : trigger.target();
                store.completed(pending.event(), pending.triggerId(), AgentResponse.failure(
                        "trigger-" + pending.triggerId(), agent,
                        TriggerDispatcher.SKIPPED + "the trigger no longer exists or is paused", Duration.ZERO));
                continue;
            }
            dispatcher.dispatch(trigger, pending.event(), storing);
            resumed++;
        }
        if (resumed > 0) {
            log.info("[Events] {} interrupted deliveries dispatched again", resumed);
        }
        return resumed;
    }

    @Override
    public void stop() {
        sources.forEach(LocalEventBroker::shutDown);
        sources.clear();
        pollExecutor.shutdownNow();
        log.info("[Events] stopped");
    }
}
