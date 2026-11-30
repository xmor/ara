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
 * so a history can tell "did not run" from "ran and failed". {@code onComplete} runs on the thread
 * that finished the run. Callbacks are best-effort: an exception thrown from one is logged and
 * never affects the run.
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
