package io.ara.runtime.event;

import io.ara.core.agent.AgentFuture;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.agent.AraAgents;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventAttachment;
import io.ara.core.event.EventTrigger;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaStore;
import io.ara.runtime.agent.AgentRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Turns "this event matched this trigger" into an agent run: the one place where an event — a
 * schedule's tick or a mail — becomes a task, so a clock and a mailbox get the same overlap
 * rule, the same run timeout and the same reporting.
 *
 * <h2>How a dispatch goes</h2>
 * <ol>
 *   <li>The trigger's <em>lane</em> decides whether the event runs now, waits, or is dropped
 *       ({@link EventTrigger.Concurrency}). A trigger never runs twice at once.</li>
 *   <li>{@link TriggerListener#onFire}; the target is looked up in the registry.</li>
 *   <li>The {@link AttachmentPolicy} adapts the attachments to that agent; the remaining ones go
 *       into the {@link MediaStore} and travel with the task as {@link MediaRef}s.</li>
 *   <li>The input is rendered ({@link EventInputs}) and the agent runs on a virtual thread. The
 *       trigger's {@code maxDuration}, when set, schedules a bell on a deadline — a timeout on
 *       the <em>wait</em>, not on the run.</li>
 *   <li>At the first of {deadline bell, real completion}: {@link TriggerListener#onComplete} and
 *       the lane starts the next waiting event if there is one. At the <em>real</em> completion
 *       only: the media are released (see {@code wire}).</li>
 * </ol>
 *
 * <h2>Why a lane rather than the scheduler's flag</h2>
 * The scheduler used to keep one {@code AtomicBoolean} per schedule and drop any tick that found
 * it set. That is {@code SKIP}; a mail cannot be dropped, so {@code QUEUE} needs somewhere to keep
 * the waiting events, and the flag and the queue have to change together ("nothing is running"
 * and "nothing is waiting" must be decided at once, or an event enqueued just as the run finishes
 * is stranded). A small object guarded by its own monitor does that; the monitor is never held
 * across I/O or an agent call — only the two fields are touched inside it.
 *
 * <p><b>Lane lifetime.</b> A lane lives as long as its trigger id: re-registering or pausing a
 * trigger keeps it, so a run of the old definition still blocks a second one. {@link #forget}
 * drops it when the trigger is removed — a run in flight keeps its own reference and releases
 * that, and a trigger later registered under the same id starts with a fresh lane, exactly what
 * cancelling a schedule has always meant.
 *
 * <p><b>Media lifetime.</b> The media store is content-addressed: two triggers fed by the same
 * mail put the same bytes under the same id. Deleting after each run would pull the file from
 * under the other one, so the dispatcher counts how many of its own runs hold each id and deletes
 * on the last release. Media stored by others under the same id (Studio's own uploads) are not
 * counted; such a collision means an identical file in both places, and is accepted. The release
 * happens at the run's real completion, not at its maxDuration deadline: a timed-out run keeps
 * going underneath and may still be reading its own media — a model client resolves the refs at
 * every LLM call that carries them — so deleting at the deadline would pull the file from under
 * a run we are still letting finish.
 *
 * <p>Thread-safe.
 */
public final class TriggerDispatcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TriggerDispatcher.class);

    /** Start of the failure reason of a dispatch that did not run, so a history can tell it apart. */
    public static final String SKIPPED = "skipped: ";

    /**
     * Start of the failure reason of a run given up on at its trigger's {@code maxDuration}. The run
     * was not stopped and may still be executing, so a listener that retries failures must not
     * retry this one: it would start a second run beside the first.
     */
    public static final String TIMED_OUT = "timed out after ";

    /**
     * The reason of a {@code SKIP} drop. Its wording predates event triggers — it was the scheduler's
     * — and listeners match it verbatim (the scheduler's tests, applications counting dropped ticks),
     * so it is kept, "schedule" included. Checklist: changing it breaks every such listener.
     */
    static final String OVERLAP_REASON = "previous run of this schedule is still in flight";

    /** Events a {@code QUEUE} trigger keeps waiting; a burst past this is dropped, not held without bound. */
    static final int QUEUE_LIMIT = 100;

    private final AgentRegistry registry;
    private final MediaStore media;
    private final AttachmentPolicy attachmentPolicy;
    private final ExecutorService agentExecutor = Executors.newVirtualThreadPerTaskExecutor();
    /**
     * The maxDuration bell: one ring per timed-out dispatch, and nothing else. Remove-on-cancel,
     * because a bell is cancelled at every run that ends in time, and by default a cancelled task
     * stays queued until its delay expires — holding its {@code Job}, the event with its
     * attachments, for up to maxDuration after the run ended.
     */
    private final ScheduledThreadPoolExecutor timeoutBell = bell();
    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    /** Guarded by itself: how many runs of this dispatcher currently hold each media id. */
    private final Map<String, Integer> mediaHolds = new HashMap<>();

    /** One dispatch, kept while it waits in a lane. */
    private record Job(EventTrigger trigger, AraEvent event, TriggerListener listener) { }

    /** Per trigger: whether a run is going and which events wait. Guarded by its own monitor. */
    private static final class Lane {
        private boolean running;
        private final ArrayDeque<Job> waiting = new ArrayDeque<>();
    }

    public TriggerDispatcher(AgentRegistry registry, MediaStore media, AttachmentPolicy attachmentPolicy) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.media = Objects.requireNonNull(media, "media must not be null");
        this.attachmentPolicy = Objects.requireNonNull(attachmentPolicy, "attachmentPolicy must not be null");
    }

    /** A dispatcher with no media store: events with attachments fail to dispatch. */
    public TriggerDispatcher(AgentRegistry registry) {
        this(registry, MediaStore.noop(), AttachmentPolicy.AS_IS);
    }

    /**
     * Hands {@code event} to {@code trigger}'s agent, obeying the trigger's concurrency: runs now
     * if the trigger is idle, otherwise skips or queues it. Returns at once; the outcome reaches
     * {@code listener}.
     */
    public void dispatch(EventTrigger trigger, AraEvent event, TriggerListener listener) {
        Job job = new Job(trigger, event, listener);
        Lane lane = lanes.computeIfAbsent(trigger.id(), id -> new Lane());
        String refusal;
        synchronized (lane) {
            if (!lane.running) {
                lane.running = true;
                refusal = null;
            } else if (trigger.concurrency() == EventTrigger.Concurrency.QUEUE && lane.waiting.size() < QUEUE_LIMIT) {
                lane.waiting.add(job);
                return;
            } else {
                refusal = trigger.concurrency() == EventTrigger.Concurrency.QUEUE
                        ? "the queue of this trigger is full (" + QUEUE_LIMIT + " events waiting)"
                        : OVERLAP_REASON;
            }
        }
        if (refusal != null) {
            skip(job, refusal);
            return;
        }
        run(job, lane);
    }

    /**
     * Runs {@code event} at once, whatever the trigger is doing: an explicit one-off request
     * ("run now") whose caller holds the returned future. It neither waits for nor blocks the
     * trigger's lane — silently queueing or dropping a request somebody is waiting on would
     * strand them.
     */
    public AgentFuture dispatchNow(EventTrigger trigger, AraEvent event, TriggerListener listener) {
        return run(new Job(trigger, event, listener), null);
    }

    /** Forgets {@code triggerId}'s lane and drops the events waiting in it, reporting each as skipped. */
    public void forget(String triggerId) {
        Lane lane = lanes.remove(triggerId);
        if (lane == null) {
            return;
        }
        List<Job> dropped;
        synchronized (lane) {
            dropped = new ArrayList<>(lane.waiting);
            lane.waiting.clear();
        }
        dropped.forEach(job -> skip(job, "the trigger was removed before this event could run"));
    }

    /** Stops every run still going and refuses new ones. */
    private static ScheduledThreadPoolExecutor bell() {
        ScheduledThreadPoolExecutor bell = new ScheduledThreadPoolExecutor(1,
                Thread.ofVirtual().name("ara-trigger-timeout-", 0).factory());
        bell.setRemoveOnCancelPolicy(true);
        return bell;
    }

    /** Bells still waiting to ring: one per run going with a maxDuration. For tests. */
    int pendingBells() {
        return timeoutBell.getQueue().size();
    }

    @Override
    public void close() {
        agentExecutor.shutdownNow();
        timeoutBell.shutdownNow();
    }

    // ── one run ───────────────────────────────────────────────────────────────

    /**
     * Starts {@code job}. {@code lane} is the lane it holds, or {@code null} for a manual run,
     * which holds none and must release none.
     *
     * <p><b>Checklist.</b> Every exit must end in exactly one {@link #claimLane}: the agent-missing
     * branch and the synchronous-failure catch (both through {@link #finish}), and then the bell
     * or the completion callback — whichever comes first. A missing claim leaves the lane running
     * forever and the trigger never fires again; a doubled one fires its listener twice.
     */
    private AgentFuture run(Job job, Lane lane) {
        EventTrigger trigger = job.trigger();
        notifyFire(job);
        Optional<AraAgent> agent = registry.findById(trigger.target());
        if (agent.isEmpty()) {
            log.warn("[Trigger] agent {} not found for trigger '{}' — skipping", trigger.target().value(), trigger.id());
            return AgentFuture.completed(finish(job, lane, List.of(), failure(trigger, "agent not found")));
        }
        List<MediaRef> refs = new ArrayList<>();
        try {
            AraEvent prepared = attachmentPolicy.prepare(job.event(), agent.get());
            hold(prepared.attachments(), refs);
            AgentTask task = AgentTask.of(EventInputs.render(trigger.inputTemplate(), prepared));
            if (!refs.isEmpty()) {
                task = task.withMedia(List.copyOf(refs));
            }
            AgentFuture future = AraAgents.executeAsync(agent.get(), task, agentExecutor);
            wire(job, lane, refs, future.async(), task.taskId());
            return future;
        } catch (Throwable t) {
            // Policy, media store, template or executor failed before the run started. Without this
            // catch onFire would have no matching onComplete, and the lane would stay taken.
            log.warn("[Trigger] '{}' failed to dispatch: {}", trigger.id(), t.getMessage());
            return AgentFuture.completed(finish(job, lane, refs, failure(trigger, "failed to dispatch: " + t.getMessage())));
        }
    }

    /**
     * The synchronous exits — the agent is missing, the dispatch failed before the run started —
     * where there is nothing to abandon: media, lane and report all close at once.
     */
    private AgentResponse finish(Job job, Lane lane, List<MediaRef> refs, AgentResponse response) {
        release(refs);
        return finishLane(job, lane, response);
    }

    /**
     * The two clocks of a run that has started.
     *
     * <p>The lane and the listener have one clock: the first of the run's real completion and
     * the trigger's maxDuration bell frees the lane, reports the outcome and starts the next
     * waiting event; the CAS in {@link #claimLane} is the "exactly once" the checklist above
     * promises, now that two callers race for it. A scheduled bell rather than
     * {@code CompletableFuture.orTimeout}, which completed the very future the caller of
     * {@code dispatchNow} holds: their future would die at the deadline instead of tracking the
     * run, and fusing the deadline into the future's completion is what fused it into the media
     * release — the one event the old code reacted to, deleting the file while the run kept
     * going underneath.
     *
     * <p>The media have the other clock: released at the run's <em>real</em> completion, never
     * at the deadline. A timed-out run is not interrupted and may still be reading its own
     * media afterwards — a model client resolves the refs at every LLM call that carries them,
     * and a ReAct loop makes several.
     */
    private void wire(Job job, Lane lane, List<MediaRef> refs, CompletableFuture<AgentResponse> outcome,
                      String taskId) {
        EventTrigger trigger = job.trigger();
        AtomicBoolean laneTaken = new AtomicBoolean();
        ScheduledFuture<?> bell = trigger.maxDuration() == null
                ? null
                : timeoutBell.schedule(
                        () -> claimLane(job, lane, laneTaken, timeoutOf(trigger, taskId)),
                        trigger.maxDuration().toMillis(), TimeUnit.MILLISECONDS);
        outcome.whenComplete((response, error) -> {
            if (bell != null) {
                bell.cancel(false);
            }
            release(refs);
            claimLane(job, lane, laneTaken, outcomeOf(trigger, taskId, response, error));
        });
    }

    /**
     * The one site that frees the lane and reports the outcome: the first of {deadline bell,
     * real completion} to claim the CAS runs it, the loser is a no-op.
     */
    private void claimLane(Job job, Lane lane, AtomicBoolean laneTaken, AgentResponse response) {
        if (!laneTaken.compareAndSet(false, true)) {
            return;
        }
        finishLane(job, lane, response);
    }

    /**
     * Reports the outcome, frees the lane, and starts the next waiting event.
     *
     * <p>The report precedes the next start on purpose: through a trigger's lane the listener
     * sees onFire, onComplete, onFire, ... in strict alternation and may keep per-run state
     * across the pair. The price is that a slow {@code onComplete} delays the next waiting
     * event of the same trigger — {@link TriggerListener}'s javadoc carries that contract.
     */
    private AgentResponse finishLane(Job job, Lane lane, AgentResponse response) {
        Job next = lane == null ? null : nextOrIdle(lane);
        notifyComplete(job, response);
        logOutcome(job.trigger(), response);
        if (next != null) {
            run(next, lane);
        }
        return response;
    }

    /** The next waiting job, keeping the lane taken for it; or marks the lane idle if none waits. */
    private static Job nextOrIdle(Lane lane) {
        synchronized (lane) {
            Job next = lane.waiting.poll();
            if (next == null) {
                lane.running = false;
            }
            return next;
        }
    }

    private void skip(Job job, String reason) {
        log.debug("[Trigger] '{}' skipped — {}", job.trigger().id(), reason);
        notifyFire(job);
        notifyComplete(job, failure(job.trigger(), SKIPPED + reason));
    }

    private static AgentResponse outcomeOf(EventTrigger trigger, String taskId, AgentResponse response, Throwable error) {
        if (response != null) {
            return response;
        }
        return AgentResponse.failure(taskId, trigger.target(),
                "execution failed unexpectedly: " + (error == null ? "no response" : error.getMessage()),
                Duration.ZERO);
    }

    /** The outcome the deadline bell reports: the run is given up on, not stopped. */
    private static AgentResponse timeoutOf(EventTrigger trigger, String taskId) {
        return AgentResponse.failure(taskId, trigger.target(),
                TIMED_OUT + trigger.maxDuration() + ": the run may still be executing underneath",
                Duration.ZERO);
    }

    private static AgentResponse failure(EventTrigger trigger, String reason) {
        return AgentResponse.failure("trigger-" + trigger.id(), trigger.target(), reason, Duration.ZERO);
    }

    private static void logOutcome(EventTrigger trigger, AgentResponse response) {
        if (response.isSuccess()) {
            log.debug("[Trigger] '{}' completed successfully", trigger.id());
        } else if (!response.failureReasonOpt().orElse("").startsWith(SKIPPED)) {
            log.warn("[Trigger] '{}' failed: {}", trigger.id(), response.failureReason());
        }
    }

    // ── media ─────────────────────────────────────────────────────────────────

    /** Stores each attachment and appends its ref to {@code held} as soon as it is held, so a failure
     *  halfway still releases the ones already stored. */
    private void hold(List<EventAttachment> attachments, List<MediaRef> held) {
        for (EventAttachment attachment : attachments) {
            // Stored outside the lock: a media store may write to disk.
            MediaRef ref = media.put(attachment.name(), attachment.mimeType(), attachment.content());
            synchronized (mediaHolds) {
                mediaHolds.merge(ref.mediaId(), 1, Integer::sum);
            }
            held.add(ref);
        }
    }

    private void release(List<MediaRef> refs) {
        for (MediaRef ref : refs) {
            boolean last;
            synchronized (mediaHolds) {
                last = mediaHolds.merge(ref.mediaId(), -1, Integer::sum) <= 0;
                if (last) {
                    mediaHolds.remove(ref.mediaId());
                }
            }
            if (last) {
                deleteQuietly(ref);
            }
        }
    }

    private void deleteQuietly(MediaRef ref) {
        try {
            media.delete(ref.mediaId());
        } catch (RuntimeException e) {
            log.warn("[Trigger] could not delete media {} after the run: {}", ref.mediaId(), e.getMessage());
        }
    }

    // ── listener ──────────────────────────────────────────────────────────────

    private static void notifyFire(Job job) {
        try {
            job.listener().onFire(job.trigger(), job.event());
        } catch (Throwable t) {
            log.error("[Trigger] onFire listener for '{}' threw — ignored", job.trigger().id(), t);
        }
    }

    private static void notifyComplete(Job job, AgentResponse response) {
        try {
            job.listener().onComplete(job.trigger(), job.event(), response);
        } catch (Throwable t) {
            log.error("[Trigger] onComplete listener for '{}' threw — ignored", job.trigger().id(), t);
        }
    }
}
