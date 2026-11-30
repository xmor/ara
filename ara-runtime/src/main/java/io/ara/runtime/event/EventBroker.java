package io.ara.runtime.event;

import io.ara.core.agent.AgentFuture;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventSource;
import io.ara.core.event.EventTrigger;

import java.util.List;
import java.util.Optional;

/**
 * Routes events from sources to the agents that react to them: <em>source → broker → trigger</em>.
 *
 * <p>The three roles are kept apart on purpose — the model of Knative Eventing and of AWS
 * EventBridge. A source only produces events and knows nothing of agents; a trigger only says
 * "events like these start that agent" and knows nothing of where they come from; the broker in
 * between stores each event once, gives it to every trigger whose filter matches, and remembers
 * which deliveries are done. One mailbox can then feed several agents, and adding a source never
 * touches a trigger. The alternative — one object holding a source and its single target — was
 * simpler for exactly one mailbox and one workflow, and had to be split the moment a second
 * workflow wanted the same mail.
 *
 * <p>Schedules are triggers too: the scheduler keeps its own clock and hands each tick to the
 * same {@link TriggerDispatcher}, so overlap, timeout and reporting are one implementation.
 *
 * <p>Implementations are thread-safe.
 */
public interface EventBroker {

    /** Adds {@code trigger}, or replaces the one with the same id. An inactive trigger matches nothing. */
    void putTrigger(EventTrigger trigger);

    /**
     * Removes the trigger. A run in flight finishes; events waiting for it are reported as skipped.
     *
     * @throws java.util.NoSuchElementException if no trigger has that id
     */
    void removeTrigger(String triggerId);

    Optional<EventTrigger> trigger(String triggerId);

    List<EventTrigger> triggers();

    /** Starts polling {@code source} under {@code sourceId}, closing any source previously under that id. */
    void putSource(String sourceId, EventSource source);

    /**
     * Stops polling the source and closes it.
     *
     * @throws java.util.NoSuchElementException if no source has that id
     */
    void removeSource(String sourceId);

    /**
     * Polls the source now, on the calling thread, and publishes what it returns. Waits for a
     * scheduled poll of the same source that is already running, so the two never overlap.
     *
     * @return how many new events the poll published
     * @throws java.util.NoSuchElementException if no source has that id
     * @throws Exception                       what the source threw: it could not be reached
     */
    int pollNow(String sourceId) throws Exception;

    /**
     * Stores {@code event} and dispatches it to every active trigger whose filter matches.
     * Returns at once; the runs proceed in the background.
     *
     * @return how many triggers the event went to; 0 for an event already seen, or that nothing matched
     */
    int publish(AraEvent event);

    /**
     * Runs {@code event} on {@code triggerId}'s agent now, as a one-off: neither the filter nor the
     * trigger's lane is consulted, and the store is not asked whether the event was seen. For a retry
     * of a failed run, or a person pressing "run again" on an event in the history.
     *
     * @throws java.util.NoSuchElementException if no trigger has that id
     */
    AgentFuture redeliver(String triggerId, AraEvent event);

    /**
     * Dispatches again the deliveries the {@link EventStore} still holds open — those a stop or a
     * crash interrupted. Call it once at startup, after the triggers are registered: a delivery
     * whose trigger is gone or inactive is closed as skipped.
     *
     * @return how many deliveries were dispatched again
     */
    int resumePending();

    /** Stops polling, closes the sources. Runs in flight are stopped by the dispatcher's own close. */
    void stop();
}
