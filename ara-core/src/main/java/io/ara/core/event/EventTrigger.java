package io.ara.core.event;

import io.ara.core.common.AgentId;

import java.time.Duration;
import java.util.Objects;

/**
 * A rule that starts an agent when an event matches: <em>filter → target</em>.
 *
 * <p>A trigger does not name where its events come from: a source publishes, and every trigger
 * whose filter matches runs. One mailbox can therefore feed several agents (one for invoices,
 * one for complaints), and one agent can be fed by several sources, without either side knowing
 * about the other. A schedule is the degenerate case — a clock source and the one trigger that
 * filters on it.
 *
 * <p>Immutable.
 *
 * @param id            unique among triggers, never blank
 * @param filter        which events start a run
 * @param target        the agent (or workflow host) that runs
 * @param inputTemplate the agent's input, rendered for each event; the schedule date tokens
 *                      ({@code {today}}, {@code {date-1}}, …) and the event tokens
 *                      ({@code {event.subject}}, {@code {event.text}}, {@code {event.data.from}}, …)
 *                      are both available
 * @param maxDuration   a run still going after this long is reported as timed out and the trigger
 *                      accepts the next event — the run itself is not interrupted; {@code null}
 *                      for no limit
 * @param concurrency   what to do with an event that arrives while the previous run of this
 *                      trigger is still going
 * @param active        whether the trigger reacts at all
 */
public record EventTrigger(
        String id,
        EventFilter filter,
        AgentId target,
        String inputTemplate,
        Duration maxDuration,
        Concurrency concurrency,
        boolean active
) {

    /**
     * What happens to an event that arrives while the trigger's previous run is still going.
     *
     * <p>A trigger never runs twice at once: an agent slower than its own events would otherwise
     * pile up concurrent runs without bound. The two choices differ in whether the event matters:
     * <ul>
     *   <li>{@link #SKIP} drops it — right for a clock, where the next tick will come anyway and a
     *       "daily report" that takes 40 minutes should produce one report, not 48.</li>
     *   <li>{@link #QUEUE} keeps it and runs it after the current one, in arrival order — right
     *       for a mail, which is not going to arrive a second time. The queue is bounded; an
     *       event that finds it full is reported as skipped.</li>
     * </ul>
     */
    public enum Concurrency { SKIP, QUEUE }

    public EventTrigger {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(filter, "filter must not be null");
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(inputTemplate, "inputTemplate must not be null");
        Objects.requireNonNull(concurrency, "concurrency must not be null");
        if (id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        if (maxDuration != null && (maxDuration.isNegative() || maxDuration.isZero())) {
            throw new IllegalArgumentException("maxDuration must be positive, or null for no limit");
        }
    }

    /** The same trigger, switched on or off. */
    public EventTrigger withActive(boolean newActive) {
        return new EventTrigger(id, filter, target, inputTemplate, maxDuration, concurrency, newActive);
    }
}
