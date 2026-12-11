package io.ara.core.agent;

import io.ara.core.auth.ExecutionContext;
import io.ara.core.hitl.ApprovalDecision;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.llm.LlmExecutionHints;
import io.ara.core.media.MediaRef;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Represents a task submitted to an {@link AraAgent} for execution.
 *
 * <p>A task carries the user's input and an optional {@code correlationId} that links
 * this task to a broader workflow or multi-agent chain. Flow state — prompt variables
 * and opaque objects such as a {@code SecurityContext} — lives in {@link #runContext}
 * (ADR-041 rev. 2), a single value shared by reference across a delegation chain
 * instead of being copied at every hop.
 *
 * <p>{@link #media} is the task's non-textual input: images and documents the model is
 * meant to look at. It is a component of its own, and deliberately <em>not</em> another
 * entry in {@code runContext.opaque()}, because the two carry opposite guarantees:
 * everything in {@code opaque} must never reach a prompt (that is the whole point of
 * keeping a {@code SecurityContext} out of a naive prompt shaper's reach), while
 * everything in {@code media} is LLM-visible by definition. Merging them would destroy
 * the invariant that justifies {@code opaque}.
 *
 * <p>For streaming executions (when {@link AgentConfig#streamingEnabled()} is
 * {@code true}), a {@link #tokenCallback} can be attached to receive each token
 * as the LLM emits it. The gateway uses this to push SSE events to the client.
 * {@code null} means no streaming callback is registered.
 *
 * <p>{@link #toolCallCallback}, when set, is invoked with a {@link ToolCallEvent} (tool id
 * plus JSON-serialised arguments) each time a tool is about to be dispatched. The gateway
 * emits this as a {@code tool_call} SSE event so the UI can highlight the active tool edge,
 * with its arguments, in real time.
 *
 * <p>{@link #speakCallback}, when set, is invoked with the message text each time
 * {@code ReSpActStrategy} emits a {@link StepType#SPEAK} step — a conversational
 * utterance directed at the user that does not end the task the way a final answer
 * does. The gateway can emit this as a {@code speak} SSE event, distinct from both
 * the token stream (partial text of the eventual answer) and the tool-call event
 * (an environment action, not a user-facing utterance).
 *
 * @param taskId           unique identifier for this task; normally assigned by {@link #of},
 *                         but callers that must correlate the task with externally-keyed
 *                         state can override it via {@link #withTaskId}
 * @param input            the raw natural-language or structured input from the caller;
 *                         may be blank only when {@code media} is non-empty
 * @param media            images and documents the model should look at, in the order they
 *                         should be presented; never {@code null} (empty means text-only)
 * @param runContext       flow state of the current request — prompt variables and
 *                         opaque objects, shared by reference across delegation (ADR-041)
 * @param correlationId    optional identifier linking this task to a larger workflow
 * @param requestedBy      identity of the caller (operator id, upstream agent id, etc.)
 * @param createdAt        wall-clock timestamp of task creation
 * @param tokenCallback    optional callback invoked with each streamed token; {@code null}
 *                         when streaming is not requested
 * @param toolCallCallback optional callback invoked with a {@link ToolCallEvent} just before
 *                         each tool dispatch
 * @param hints            optional per-call LLM execution hints (ADR-017)
 * @param sessionId        optional session identifier; {@code null} means ephemeral
 * @param userId           optional user identifier (ADR-043 rev. 3); {@code null} means
 *                         no cross-session memory for this task — see {@link
 *                         RunContext#userMemory()}
 * @param speakCallback    optional callback invoked with each ReSpAct "speak" message;
 *                         {@code null} when the caller does not want real-time delivery
 *                         of speak steps (they remain visible in {@code
 *                         AgentResponse.steps()} regardless)
 */
public record AgentTask(
        String taskId,
        String input,
        List<MediaRef> media,
        RunContext runContext,
        String correlationId,
        String requestedBy,
        Instant createdAt,
        Consumer<String> tokenCallback,
        Consumer<ToolCallEvent> toolCallCallback,
        LlmExecutionHints hints,
        SessionId sessionId,
        UserId userId,
        Consumer<String> speakCallback
) {

    public AgentTask {
        Objects.requireNonNull(taskId, "taskId must not be null");
        Objects.requireNonNull(input, "input must not be null");
        media = media != null ? List.copyOf(media) : List.of();
        // "Look at this PDF" with no words at all is the most common shape of a task that
        // attaches a document, so blank input is legal exactly when media carries the
        // request instead. A task with neither still says nothing, and stays rejected.
        if (input.isBlank() && media.isEmpty()) {
            throw new IllegalArgumentException(
                    "AgentTask input must not be blank unless media is present");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        runContext = Objects.requireNonNullElseGet(runContext, RunContext::empty);
    }

    public static AgentTask of(String input) {
        return new AgentTask(
                UUID.randomUUID().toString(),
                input,
                List.of(),
                RunContext.empty(),
                null,
                "system",
                Instant.now(),
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    /**
     * Creates a task carrying media alongside (or instead of) text. {@code input} may be
     * blank here — "read this contract" is often the document itself and nothing else.
     */
    public static AgentTask of(String input, List<MediaRef> media) {
        return new AgentTask(
                UUID.randomUUID().toString(),
                input,
                media,
                RunContext.empty(),
                null,
                "system",
                Instant.now(),
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    /** Creates a task whose {@link RunContext} carries {@code promptVars} and no opaque values. */
    public static AgentTask of(String input, Map<String, String> promptVars) {
        return of(input, List.of(), promptVars);
    }

    /**
     * Creates a task carrying media and {@code promptVars} together. {@code input} may be
     * blank when {@code media} is not empty.
     *
     * <p>Media has to go in at construction, not through {@link #withMedia} afterwards: the
     * compact constructor checks "blank input needs media" on every instance, so a factory
     * without media rejects a media-only task before any wither can attach the document.
     * Without this overload a caller with prompt variables had to invent words for the
     * user (a fixed "analyse the attachment" that the model then reads as the request), or
     * create the task with placeholder text and blank it with {@link #withInput}. A builder
     * was considered and discarded: one more API surface for two missing combinations.
     */
    public static AgentTask of(String input, List<MediaRef> media, Map<String, String> promptVars) {
        return new AgentTask(
                UUID.randomUUID().toString(),
                input,
                media,
                new RunContext(promptVars, Map.of(), RunState.noop()),
                null,
                "system",
                Instant.now(),
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    /** Creates a task whose {@link RunContext} carries {@code promptVars} and no opaque values. */
    public static AgentTask of(String input, Map<String, String> promptVars,
                               String correlationId, String requestedBy) {
        return new AgentTask(
                UUID.randomUUID().toString(),
                input,
                List.of(),
                new RunContext(promptVars, Map.of(), RunState.noop()),
                correlationId,
                requestedBy,
                Instant.now(),
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    public static AgentTask ofStreaming(String input, Consumer<String> tokenCallback) {
        return ofStreaming(input, List.of(), tokenCallback);
    }

    /**
     * Creates a streaming task carrying media. {@code input} may be blank when {@code media}
     * is not empty; media is taken here for the same reason as in
     * {@link #of(String, List, Map)}: a media-only task cannot be built first and given its
     * media later.
     */
    public static AgentTask ofStreaming(String input, List<MediaRef> media, Consumer<String> tokenCallback) {
        Objects.requireNonNull(tokenCallback, "tokenCallback must not be null");
        return new AgentTask(
                UUID.randomUUID().toString(),
                input,
                media,
                RunContext.empty(),
                null,
                "system",
                Instant.now(),
                tokenCallback,
                null,
                null,
                null,
                null,
                null
        );
    }

    /** Returns a copy of this task with the given {@link RunContext}. */
    public AgentTask withRunContext(RunContext newRunContext) {
        return new AgentTask(taskId, input, media, newRunContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, userId, speakCallback);
    }

    /** Returns a copy of this task with an additional prompt variable merged into its {@link RunContext}. */
    public AgentTask withContextEntry(String key, String value) {
        return withRunContext(runContext.withPromptVar(key, value));
    }

    /**
     * Returns a copy of this task with {@code media} replaced by {@code newMedia}, which
     * <em>replaces</em> the existing list rather than appending to it.
     *
     * @throws IllegalArgumentException if {@code newMedia} is empty and {@link #input()} is blank
     */
    public AgentTask withMedia(List<MediaRef> newMedia) {
        return new AgentTask(taskId, input, newMedia, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, userId, speakCallback);
    }

    /** Returns a copy of this task with {@code input} replaced by {@code newInput}. */
    public AgentTask withInput(String newInput) {
        Objects.requireNonNull(newInput, "newInput must not be null");
        return new AgentTask(taskId, newInput, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, userId, speakCallback);
    }

    /** Returns a copy with the given execution hints. */
    public AgentTask withHints(LlmExecutionHints h) {
        return new AgentTask(taskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, h, sessionId, userId, speakCallback);
    }

    /** Returns a copy with an output schema hint (convenience for schema-only hints). */
    public AgentTask withOutputSchema(String schema, boolean strict) {
        LlmExecutionHints base = hints != null ? hints : LlmExecutionHints.empty();
        return withHints(base.withOutputSchema(schema, null, strict));
    }

    /**
     * Returns a copy of this task with {@code taskId} replaced by {@code newTaskId} — the
     * only {@code with*} that overrides an identifier normally assigned once by {@link #of}
     * and never touched again. Needed when a caller must correlate this task with external
     * state keyed by an id it chooses itself (e.g. an eval harness arming a per-task
     * transcript capture before the task exists), rather than the random id {@link #of}
     * would otherwise generate.
     */
    public AgentTask withTaskId(String newTaskId) {
        Objects.requireNonNull(newTaskId, "newTaskId must not be null");
        return new AgentTask(newTaskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, userId, speakCallback);
    }

    /** Returns a copy with the given session identifier. */
    public AgentTask withSessionId(SessionId sid) {
        return new AgentTask(taskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sid, userId, speakCallback);
    }

    /** Returns a copy with the given user identifier (ADR-043 rev. 3). */
    public AgentTask withUserId(UserId uid) {
        return new AgentTask(taskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, uid, speakCallback);
    }

    /** Returns a copy with the given tool-call callback. */
    public AgentTask withToolCallCallback(Consumer<ToolCallEvent> callback) {
        return new AgentTask(taskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, callback, hints, sessionId, userId, speakCallback);
    }

    /** Returns a copy with the given ReSpAct speak callback (see {@link #speakCallback}). */
    public AgentTask withSpeakCallback(Consumer<String> callback) {
        return new AgentTask(taskId, input, media, runContext, correlationId, requestedBy, createdAt, tokenCallback, toolCallCallback, hints, sessionId, userId, callback);
    }

    /**
     * Returns a copy of this task with an opaque value added or replaced under {@code key}
     * in its {@link RunContext}. {@code value == null} removes the key instead of
     * inserting a null value (ADR-037/ADR-041).
     */
    public AgentTask withAttachment(String key, Object value) {
        return withRunContext(runContext.withOpaque(key, value));
    }

    /**
     * A task that continues the run saved in {@code checkpoint} instead of starting a new one:
     * same session, same task id (so the run's later checkpoints replace this one), same input.
     * The agent restores the checkpoint's working memory, trace and token counts and carries on
     * from the next iteration; it fails, rather than silently starting over, when the agent's
     * strategy cannot resume.
     *
     * @throws IllegalArgumentException if the checkpoint is waiting for approvals: use {@link
     *         #resuming(RunCheckpoint, Map)} and say what was decided
     */
    public static AgentTask resuming(RunCheckpoint checkpoint) {
        return resuming(checkpoint, Map.of());
    }

    /**
     * As {@link #resuming(RunCheckpoint)}, for a run that stopped before a turn's tool calls:
     * {@code decisions} maps each approval request id to what the human decided, and the resumed
     * run first completes that turn — running, changing or refusing each call as decided — before
     * going on to the next iteration.
     *
     * @throws IllegalArgumentException if a request the checkpoint waits for has no decision: a
     *         call must never run, or be skipped, because an answer was forgotten
     */
    public static AgentTask resuming(RunCheckpoint checkpoint, Map<String, ApprovalDecision> decisions) {
        Objects.requireNonNull(decisions, "decisions must not be null");
        if (checkpoint.pendingApproval() != null) {
            for (ApprovalRequest request : checkpoint.pendingApproval().requests()) {
                if (!decisions.containsKey(request.requestId())) {
                    throw new IllegalArgumentException(
                            "no decision for approval request " + request.requestId() + " of task " + checkpoint.taskId());
                }
            }
        }
        // A task made only of attachments has blank text, which AgentTask rejects; its media
        // already sits in the checkpoint's working memory, so any placeholder will do here.
        String input = checkpoint.input().isBlank() ? "(resumed run)" : checkpoint.input();
        return AgentTask.of(input)
                .withTaskId(checkpoint.taskId())
                .withSessionId(checkpoint.sessionId())
                .withAttachment(RunContext.RESUME_KEY, checkpoint)
                .withAttachment(RunContext.RESUME_DECISIONS_KEY, Map.copyOf(decisions));
    }

    /**
     * The decisions this task resumes with, by approval request id; empty when it resumes
     * nothing or the checkpoint was waiting for none. Like {@link #resumeCheckpoint()}, only the
     * task the checkpoint was saved for sees them.
     */
    @SuppressWarnings("unchecked")
    public Map<String, ApprovalDecision> resumeDecisions() {
        Map<String, ApprovalDecision> decisions = runContext.opaque(RunContext.RESUME_DECISIONS_KEY, Map.class);
        return decisions != null && resumeCheckpoint().isPresent() ? decisions : Map.of();
    }

    /**
     * The checkpoint this task resumes, if any. A checkpoint is honoured only by the task it
     * was saved for: the opaque channel is copied into delegated tasks, and a delegate must
     * start fresh, not replay its caller's run.
     */
    public Optional<RunCheckpoint> resumeCheckpoint() {
        RunCheckpoint checkpoint = runContext.opaque(RunContext.RESUME_KEY, RunCheckpoint.class);
        return checkpoint != null && checkpoint.taskId().equals(taskId)
                ? Optional.of(checkpoint)
                : Optional.empty();
    }

    /**
     * Returns a copy of this task carrying {@code ctx} in its {@link #runContext} under
     * {@link RunContext#EXECUTION_CONTEXT_KEY} (ADR-033 Fase 6) — used by {@code
     * AraRuntime.executeOnBehalfOf}. Not a separate stored field: {@link #executionContext()}
     * reads back from exactly this key, so the two can never drift apart the way a second,
     * independently-copied field could (e.g. across a later {@link #withRunContext} call).
     */
    public AgentTask withExecutionContext(ExecutionContext ctx) {
        return withRunContext(runContext.withOpaque(RunContext.EXECUTION_CONTEXT_KEY, ctx));
    }

    /**
     * The {@link ExecutionContext} this task carries (ADR-033 Fase 6), if any — derived
     * from {@link #runContext}'s opaque channel, not a stored field; see {@link
     * #withExecutionContext}. {@link Optional#empty()} for every task built before Fase 6
     * existed, and for the ordinary (non-OBO) case.
     */
    public Optional<ExecutionContext> executionContext() {
        return Optional.ofNullable(runContext.opaque(RunContext.EXECUTION_CONTEXT_KEY, ExecutionContext.class));
    }

    /**
     * Returns a copy of this task whose run reports {@link AgentEvent}s to {@code listener}
     * (a {@code null} listener removes it). One listener sees the whole run, including the runs of
     * agents it delegates to, each with its own {@code taskId} and {@code seq}.
     *
     * <p><b>Delivery contract.</b> The listener is called synchronously, on the thread that
     * produced the event, so a slow listener slows the agent down: do not block in it, or put your
     * own queue behind it. Events of one {@code taskId} are delivered in {@code seq} order from a
     * single thread; but a delegated agent runs on its own thread, so the listener <b>must be
     * thread-safe</b>. A {@code RuntimeException} thrown by the listener does not stop the run: it
     * is logged once per run and delivery goes on.
     *
     * <p>Stored in the {@link RunContext}'s opaque channel, not in a record component: adding a
     * component to this public record would break every caller that constructs it directly.
     */
    public AgentTask withEventListener(Consumer<AgentEvent> listener) {
        return withAttachment(RunContext.EVENT_LISTENER_KEY, listener);
    }

    /** The listener set with {@link #withEventListener}, or {@code null} if none. */
    @SuppressWarnings("unchecked")
    public Consumer<AgentEvent> eventListener() {
        return runContext.opaque(RunContext.EVENT_LISTENER_KEY, Consumer.class);
    }

    /** Notifies the tool-call callback, if set. No-op when null. */
    public void notifyToolCall(String toolId, String argumentJson) {
        if (toolCallCallback != null) toolCallCallback.accept(new ToolCallEvent(toolId, argumentJson));
    }

    /** Notifies the ReSpAct speak callback, if set. No-op when null. */
    public void notifySpeak(String message) {
        if (speakCallback != null) speakCallback.accept(message);
    }
}
