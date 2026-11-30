package io.ara.runtime.event;

import io.ara.core.agent.AgentResponse;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventTrigger;

/**
 * Observes the runs a {@link TriggerDispatcher} starts: the hook an application uses to keep a
 * history, raise alerts or retry.
 *
 * <p><b>Contract.</b> For every dispatch, exactly one {@link #onFire} followed by exactly one
 * {@link #onComplete} — also when nothing ran: an event dropped because the trigger was busy, an
 * agent that is not registered, an input that failed to render. Those are reported as failed
 * responses whose reason says why; a skip's reason starts with {@link TriggerDispatcher#SKIPPED},
 * so a history can tell "did not run" from "ran and failed".
 *
 * <p><b>Threads.</b> {@code onFire} runs on the thread that dispatched the event — the broker's
 * poll thread for a source's event, the caller's for a {@code publish}, the scheduler's tick
 * thread for a schedule — so keep it lightweight: a blocked callback delays whatever else that
 * thread is doing. {@code onComplete} runs on the thread that finished the run (or the deadline
 * bell's, for a run reported timed out); it may do modest work such as a store update, but its
 * duration delays the start of the next waiting event of the same trigger. Through a trigger's
 * lane the stream strictly alternates onFire, onComplete, onFire, ..., so a listener may keep
 * per-run state across the pair; a manual dispatch ({@code dispatchNow}) holds no lane and may
 * interleave with it.
 *
 * <p>Callbacks are best-effort: an exception thrown from one is logged and never affects the run.
 */
public interface TriggerListener {

    /** No-op listener. */
    TriggerListener NONE = new TriggerListener() { };

    /** {@code event} is about to be handed to {@code trigger}'s agent (or found unable to be). */
    default void onFire(EventTrigger trigger, AraEvent event) {
    }

    /** The outcome of that dispatch; a failure when the run failed, timed out or never started. */
    default void onComplete(EventTrigger trigger, AraEvent event, AgentResponse response) {
    }
}
