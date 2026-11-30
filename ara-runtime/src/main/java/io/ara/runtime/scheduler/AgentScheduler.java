package io.ara.runtime.scheduler;

import io.ara.core.agent.AgentFuture;
import io.ara.core.agent.AgentSchedule;

import java.util.List;

/**
 * Manages the lifecycle of {@link AgentSchedule} instances and fires their
 * associated agents according to the configured trigger (ADR-032).
 *
 * <p>Obtained via {@code AraRuntime.scheduler()}. Two implementations exist:
 * <ul>
 *   <li>{@link LocalAgentScheduler}  — single-JVM, in-memory</li>
 *   <li>{@code DistributedAgentScheduler} — DB-pull with {@code SELECT FOR UPDATE
 *       SKIP LOCKED} (ara-cluster, ADR-031/ADR-032)</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * AgentSchedule schedule = AgentSchedule.builder()
 *     .scheduleId("daily-report")
 *     .agentId(agent.id())
 *     .every(Duration.ofHours(24))
 *     .withInput("Genera il report giornaliero")
 *     .build();
 *
 * runtime.scheduler().register(schedule);
 * }</pre>
 *
 * <p><b>A schedule never overlaps with itself.</b> If a trigger fires while the schedule's
 * previous run is still executing, the tick is dropped and nothing is dispatched — the
 * executor is unbounded (one virtual thread per run), so a recurring job whose agent is
 * slower than its own interval would otherwise stack up concurrent executions of itself,
 * each one burning LLM calls and tool dispatches that cannot influence each other. A
 * caller who does want several runs of the same agent in flight at once registers several
 * schedules. The drop is not silent: a {@link ScheduleExecutionListener} sees the fire
 * followed by a completion whose reason says the previous run was still in flight. An
 * explicit {@link #triggerNow} is not a tick and always dispatches, since the caller is
 * holding the returned future.
 */
public interface AgentScheduler {

    /**
     * Registers a schedule. If a schedule with the same {@code scheduleId}
     * already exists it is replaced.
     *
     * <p>If {@code schedule.active()} is {@code false} the schedule is stored
     * but not started.
     */
    void register(AgentSchedule schedule);

    /**
     * Temporarily suspends execution of the schedule identified by
     * {@code scheduleId}. The schedule definition is preserved and can be
     * resumed later with {@link #resume(String)}.
     *
     * @throws java.util.NoSuchElementException if the schedule is not registered
     */
    void pause(String scheduleId);

    /**
     * Resumes a previously paused schedule.
     *
     * @throws java.util.NoSuchElementException if the schedule is not registered
     */
    void resume(String scheduleId);

    /**
     * Cancels and removes the schedule. After this call the schedule no longer
     * exists; use {@link #register(AgentSchedule)} to re-add it.
     *
     * @throws java.util.NoSuchElementException if the schedule is not registered
     */
    void cancel(String scheduleId);

    /**
     * Triggers an immediate one-shot execution of the schedule, regardless of
     * its next scheduled fire time.
     *
     * <p>The returned future tracks the execution to its <em>real</em> end: a {@code maxDuration}
     * timeout frees the schedule to take the next fire and reports the listener, but it does not
     * complete this future — the run is not interrupted, and a caller waiting on it gets the
     * outcome the run actually produced.
     *
     * @return an {@link AgentFuture} tracking the execution
     * @throws java.util.NoSuchElementException if the schedule is not registered
     */
    AgentFuture triggerNow(String scheduleId);

    /** Returns all currently registered schedules. */
    List<AgentSchedule> list();

    /** Starts the internal scheduling machinery. Called by {@code AraRuntime.start()}. */
    void start();

    /** Stops all scheduled jobs and releases resources. Called by {@code AraRuntime.stop()}. */
    void stop();
}
