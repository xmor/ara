package io.ara.runtime.strategy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.ExecutionResult;
import io.ara.core.agent.ExecutionStep;
import io.ara.core.agent.ExecutionTimeoutException;
import io.ara.core.budget.RunBudget;
import io.ara.core.budget.Spend;
import io.ara.core.common.Budget;
import io.ara.core.common.Money;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmConfig;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmRouter;
import io.ara.core.memory.MemoryEntry;
import io.ara.core.memory.MemoryManager;
import io.ara.core.memory.ToolCallMetadata;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.telemetry.TelemetryToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Reasoning-loop machinery shared by every ReAct-shaped strategy — tool dispatch and
 * streaming (used by {@link ReactStrategy}, {@link ReSpActStrategy}, and {@link
 * ReflActStrategy} alike), plus the plain two-branch (final-answer / tool-call) decision
 * logic, message building, and synthesis nudge that {@link ReactStrategy} and {@link
 * ReflActStrategy} share verbatim — {@link ReSpActStrategy} does not use the decision
 * pieces since its three-branch (final-answer / speak / tool-call) decision genuinely
 * differs.
 *
 * <p>Extracted rather than duplicated for the same reason {@link ToolCallParser} and
 * {@link ToolCatalogFormatter} already live here instead of inside a single strategy:
 * this is exactly the machinery where a subtle bug is easiest to introduce and easiest
 * to silently miss in a second copy — the parallel-dispatch interrupt propagation and
 * the streaming-subscription-leak-on-timeout fix (see {@link #dispatchParallel} / {@link
 * #streamAndCollect}) were both real bugs, and {@link ReflActStrategy} choosing to reuse
 * {@link #decideNormal} rather than re-implement it is what keeps a future ReAct
 * protocol tweak (e.g. a new sentinel format) from silently applying to one strategy and
 * not the other.
 */
final class ReactExecutionSupport {

    private static final Logger log = LoggerFactory.getLogger(ReactExecutionSupport.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Appended to the system prompt to instruct the LLM on ReAct output format.
     * Injected at the end of the system prompt section so it never overrides
     * agent-specific instructions.
     *
     * <p><b>It must not name a model's control tokens.</b> It used to say "NEVER output special
     * tokens like {@code <|channel|>} or {@code <|constrain|>}". gpt-oss needs exactly those tokens
     * to open its final answer (and {@code <|constrain|>} to answer in JSON): forbidden them, it
     * produced output the server's parser rejects. Measured on LM Studio with gpt-oss-20b, a
     * tool-less agent asked for a JSON answer: 0/5 replies with the line, 5/5 without; LM Studio
     * reports the failure as HTTP 400 "does not match the expected peg-native format". Tokens that
     * do leak into the text are already handled downstream ({@code ToolCallParser},
     * {@code ReasoningSplitter}), so the line protected nothing. {@code ReactSuffixTest} keeps it out.
     */
    static final String REACT_SYSTEM_SUFFIX = """

    You operate in a Reason+Act loop. At each step, reason about what to do next.
    - To invoke a tool, output ONLY a JSON object on a single line: {"tool_id":"<id>","arguments":{...}}
    - For tools with no arguments use an empty object: {"tool_id":"get_current_time","arguments":{}}
    - When you have the final answer, output: Action: FINAL_ANSWER\\nAnswer: <your answer>
    Never mix tool calls and final answers in the same response.""";

    /** Marks framework-generated turns sent with the {@code "user"} role, as {@code ReActLoop} does. */
    static final String AUTOMATED_PREFIX = "[automated] ";

    /**
     * Always-present core of the synthesis nudge injected into working memory a few
     * iterations before {@code maxIterations} is reached — nudges models that never
     * self-terminate towards a conclusion. See {@link #buildSynthesisPrompt} for the
     * optional clauses appended on top of this.
     */
    static final String SYNTHESIS_CORE =
            "You are in your final iterations. Stop gathering new information and produce "
            + "your final answer now.";

    /**
     * Appended after {@link #SYNTHESIS_CORE} only when the agent actually has a {@code
     * file_write} tool enabled — telling every agent to "call file_write" regardless of
     * whether it has that tool wastes an iteration on a call that cannot succeed, right
     * when few iterations remain.
     */
    private static final String SYNTHESIS_PERSIST_CLAUSE =
            " Before finalising: if you have unsaved research or incomplete documents, call "
            + "file_write NOW to persist all remaining content (use mode=\"append\" to add to "
            + "existing files).";

    /**
     * Appended after the core (and the persist clause, if present) only for clients that
     * don't speak native function-calling — same condition {@link #buildMessages} uses for
     * {@link #REACT_SYSTEM_SUFFIX}. A native-tools client already has a structured signal
     * for "done" and never learned this text sentinel in the first place.
     */
    private static final String SYNTHESIS_SENTINEL_CLAUSE =
            "\nOutput:\n   Action: FINAL_ANSWER\n   Answer: <your final answer>";

    /**
     * Assembles the synthesis nudge from its always-present core plus the clauses that
     * apply to this agent/client — see {@link #SYNTHESIS_PERSIST_CLAUSE} and {@link
     * #SYNTHESIS_SENTINEL_CLAUSE} for when each is included.
     */
    static String buildSynthesisPrompt(boolean includePersistClause, boolean includeSentinelClause) {
        StringBuilder sb = new StringBuilder(SYNTHESIS_CORE);
        if (includePersistClause) {
            sb.append(SYNTHESIS_PERSIST_CLAUSE);
        }
        if (includeSentinelClause) {
            sb.append(SYNTHESIS_SENTINEL_CLAUSE);
        }
        return sb.toString();
    }

    /**
     * Synthesis nudge tuning. The nudge fires once, {@code tail} iterations before the
     * end, where {@code tail = max(SYNTHESIS_MIN_TAIL, maxIterations / SYNTHESIS_TAIL_DIVISOR)}
     * — i.e. proportional to loop length (last ~25%), never fewer than the last 2. Loops
     * shorter than {@link #SYNTHESIS_MIN_ITERATIONS} skip it entirely: there is too little
     * room for a "wrap up now" message to help, and firing it at, say, iteration 2 of 5
     * would just confuse the model.
     */
    private static final int SYNTHESIS_MIN_ITERATIONS = 5;
    private static final int SYNTHESIS_TAIL_DIVISOR   = 4;
    private static final int SYNTHESIS_MIN_TAIL       = 2;

    /** Marker preceding the answer text in a {@code Action: FINAL_ANSWER\nAnswer: <text>} response. */
    private static final String ANSWER_MARKER = "Answer:";

    private ReactExecutionSupport() {}

    /**
     * The agent's own system prompt — the first working-memory entry when it is a system
     * turn, else the empty string. Shared by the strategies that snapshot memory to
     * re-seed it after a reset ({@link ReflexionStrategy}) or to rebuild an isolated
     * per-step prompt ({@link PlanExecuteStrategy}) — both previously carried their own
     * identical copy.
     */
    static String extractSystemPrompt(MemoryManager memory) {
        List<MemoryEntry> entries = memory.workingMemory();
        if (!entries.isEmpty() && "system".equals(entries.get(0).role())) {
            return entries.get(0).content();
        }
        return "";
    }

    /**
     * Resolves the {@link LlmClient} for a reflection call: {@code reflectionProvider}
     * routed through {@code router} when both are available, otherwise {@code fallback}
     * (the agent's own model). A routing failure degrades to {@code fallback} rather than
     * aborting the task — a broken optional provider must not take down a run that could
     * still succeed.
     *
     * <p>{@code logPrefix} names the caller in the warning ({@code "Reflexion"} /
     * {@code "ReflAct"}), so one shared implementation still produces a log line that
     * points at the strategy that actually tried to route.
     *
     * @param router             the reflection router; {@code null} disables routing
     * @param fallback           the client to use when no provider is set or routing fails
     * @param provider           the provider id to resolve; {@code null}/blank disables routing
     * @param taskId             for the warning message
     * @param logPrefix          the strategy name prefixed to the warning
     */
    static LlmClient resolveReflectionLlm(LlmRouter router, LlmClient fallback, LlmCallContext ctx,
                                          String provider, String taskId, String logPrefix) {
        if (router == null || provider == null || provider.isBlank()) {
            return fallback;
        }
        try {
            return router.select(LlmConfig.of(provider), ctx);
        } catch (Exception e) {
            log.warn("{}: failed to resolve reflectionProvider '{}' for task [{}] — "
                    + "falling back to the agent's own model: {}", logPrefix, provider, taskId, e.getMessage());
            return fallback;
        }
    }

    // ── Plain ReAct decision logic (shared by ReactStrategy and ReflActStrategy) ───

    /**
     * What to do with the current completion on a <strong>normal</strong> (non-forced)
     * iteration, in priority order:
     * <ol>
     *   <li>{@link FinalAnswer} — the LLM signalled it is done (explicit sentinel or
     *       a natural stop with no tool call).</li>
     *   <li>{@link DispatchTools} — one or more tool calls to run, from either the
     *       LLM adapter's structured tool-call channel (OpenAI function-calling) or
     *       an inline {@code {"tool_id":...}} / {@code <|channel|>} call extracted
     *       from the raw text (for models that don't use native function-calling).</li>
     *   <li>{@link Continue} — intermediate reasoning step; loop again.</li>
     * </ol>
     *
     * <p>See {@link ForcedFinalDecision} for the forced-final-iteration counterpart.
     * Splitting the two iteration shapes into separate sealed types — rather than one
     * type plus a {@code forceFinal} boolean the caller has to remember to check — means
     * a forced-final iteration dispatching a tool is a compile error, not a rule enforced
     * by a runtime {@code if}.
     */
    sealed interface StepDecision {
        record FinalAnswer(String answer) implements StepDecision {}
        record DispatchTools(List<ToolCallParser.ToolCallRequest> calls) implements StepDecision {}
        record Continue() implements StepDecision {}
    }

    /**
     * What to do with the current completion on the <strong>forced-final</strong>
     * iteration — tools were withheld from the LLM for this call (see {@code forceFinal}
     * in {@link ReactStrategy}/{@link ReflActStrategy}), so there is nothing to dispatch:
     * either the output is a final answer, or the caller loops again.
     */
    sealed interface ForcedFinalDecision {
        record FinalAnswer(String answer) implements ForcedFinalDecision {}
        record Continue() implements ForcedFinalDecision {}
    }

    /**
     * Decides the next step on a normal iteration — see {@link StepDecision} for the
     * priority order. Use {@link #decideForcedFinal} once tools have been withheld for
     * the forced-final iteration(s) instead.
     */
    static StepDecision decideNormal(
            String output, LlmCompletion completion, AgentTask task, boolean noToolsAvailable) {

        // When the agent has no enabled tools at all, skip the inline-JSON parse:
        // extractInline() matches any {"name": ...} JSON object in the text as a
        // fallback heuristic, which collides with tool-less agents (e.g. an AgentBased
        // grader) that legitimately emit JSON containing a "name" field of their own —
        // there is nothing to dispatch either way, so skipping the parse costs nothing
        // and avoids false-positive tool calls.
        Optional<ToolCallParser.ToolCallRequest> inlineCall = (completion.hasToolCall() || noToolsAvailable)
                ? Optional.empty()
                : ToolCallParser.extractInline(output);

        if (!completion.hasToolCall() && inlineCall.isEmpty() && isFinalAnswer(output, completion)) {
            return new StepDecision.FinalAnswer(extractFinalAnswer(output));
        }

        List<ToolCallParser.ToolCallRequest> allCalls = new ArrayList<>();
        if (completion.hasToolCall()) {
            allCalls.addAll(ToolCallParser.extractAll(completion));
        } else if (inlineCall.isPresent()) {
            allCalls.add(inlineCall.get());
            log.debug("Inline tool call detected for task [{}]: tool={}", task.taskId(), allCalls.get(0).toolId());
        }

        return allCalls.isEmpty() ? new StepDecision.Continue() : new StepDecision.DispatchTools(allCalls);
    }

    /**
     * Decides the next step on the forced-final iteration. Tools were withheld from the
     * LLM for this call, so any tool-call signal it emits anyway is ignored outright —
     * unlike {@link #decideNormal}, there is no inline-JSON parse to run (nothing would
     * be done with the result) and no {@code DispatchTools} case to return it as.
     */
    static ForcedFinalDecision decideForcedFinal(String output, LlmCompletion completion) {
        if (!completion.hasToolCall() && isFinalAnswer(output, completion)) {
            return new ForcedFinalDecision.FinalAnswer(extractFinalAnswer(output));
        }
        return new ForcedFinalDecision.Continue();
    }

    /**
     * Returns {@code true} when the LLM has indicated that it has a final answer.
     *
     * <p>Two signals are checked:
     * <ol>
     *   <li>The output text contains the sentinel token {@code FINAL_ANSWER}.</li>
     *   <li>The LLM stopped naturally ({@code finishReason == "stop"}) without
     *       requesting a tool call — interpreted as an implicit final answer.</li>
     * </ol>
     */
    static boolean isFinalAnswer(String output, LlmCompletion completion) {
        if (output.contains("FINAL_ANSWER")) {
            return true;
        }
        return "stop".equalsIgnoreCase(completion.finishReason()) && !completion.hasToolCall();
    }

    /**
     * Extracts the answer text from a {@code FINAL_ANSWER} response.
     *
     * <p>Handles two common formats:
     * <ul>
     *   <li>{@code Action: FINAL_ANSWER\nAnswer: <text>}</li>
     *   <li>{@code FINAL_ANSWER <text>} (inline)</li>
     * </ul>
     */
    static String extractFinalAnswer(String output) {
        int answerIdx = output.indexOf(ANSWER_MARKER);
        if (answerIdx >= 0) {
            return output.substring(answerIdx + ANSWER_MARKER.length()).strip();
        }
        int finalIdx = output.indexOf("FINAL_ANSWER");
        if (finalIdx >= 0) {
            return output.substring(finalIdx + "FINAL_ANSWER".length()).strip();
        }
        return output.strip();
    }

    /**
     * Injects the "wrap up now" nudge once, a few iterations before {@code
     * maxIterations} — see the {@code SYNTHESIS_*} constants for how the trigger point
     * scales with loop length. Tools remain available for the iterations that follow
     * this nudge: when {@code resolvedTools} includes {@code file_write}, the persist
     * clause asks the model to save unsaved work before finalising, which would be
     * impossible to honour if tools were withheld at the same time the nudge fires.
     *
     * <p>Injected as an {@value #AUTOMATED_PREFIX} {@code "user"} turn, the same convention as
     * the background-task results in {@code ReActLoop}: providers that require the system
     * message first (qwen via LiteLLM) reject a mid-conversation {@code "system"} turn with
     * INVALID_REQUEST, and the prefix still marks it as framework-generated, not end-user text.
     *
     * @param resolvedTools the agent's enabled tools, used to decide whether the
     *                       file-write persist clause applies to this agent
     * @param nativeTools    whether the LLM client speaks native function-calling —
     *                       gates the text {@code FINAL_ANSWER} sentinel, same condition
     *                       {@link #toolCatalog} uses for {@link #REACT_SYSTEM_SUFFIX}
     * @return whether the nudge is now active — either it just fired, or {@code
     *         wasActive} already was; the caller uses this to update its own flag
     */
    static boolean maybeInjectSynthesis(
            MemoryManager memory, AgentConfig config, AgentTask task, int iterations, boolean wasActive,
            List<AraTool> resolvedTools, boolean nativeTools) {

        if (wasActive) {
            return true;
        }
        if (!synthesisDue(config, iterations)) {
            return false;
        }
        boolean hasFileWrite = resolvedTools.stream().anyMatch(t -> "file_write".equals(t.toolId()));
        memory.appendToWorkingMemory("user", AUTOMATED_PREFIX + buildSynthesisPrompt(hasFileWrite, !nativeTools));
        log.debug("Synthesis trigger injected at iteration {}/{} for task [{}] (persistClause={}, sentinelClause={})",
                iterations, config.maxIterations(), task.taskId(), hasFileWrite, !nativeTools);
        return true;
    }

    /** Whether {@code iterations} is at or past the point where the synthesis nudge fires. */
    static boolean synthesisDue(AgentConfig config, int iterations) {
        int synthesisTail = Math.max(SYNTHESIS_MIN_TAIL, config.maxIterations() / SYNTHESIS_TAIL_DIVISOR);
        return config.maxIterations() >= SYNTHESIS_MIN_ITERATIONS
                && iterations >= config.maxIterations() - synthesisTail;
    }

    /**
     * The plain messages of a working-memory snapshot — what a {@code RunCheckpoint} stores.
     * Unlike {@link MessageBuffer#build} it leaves the system prompt un-enhanced: the tool
     * catalog is rebuilt from the agent's configuration on resume, not frozen into the snapshot.
     */
    static List<LlmMessage> toMessages(List<MemoryEntry> entries) {
        List<LlmMessage> messages = new ArrayList<>(entries.size());
        for (MemoryEntry entry : entries) {
            messages.add(MessageBuffer.materialize(entry));
        }
        return messages;
    }

    /**
     * Incremental materialisation of the LLM message list for one execution.
     *
     * <p>Rebuilding the whole list from working memory on every iteration was O(context
     * size) of object + string allocation per loop turn, even though each iteration only
     * appends a couple of entries to the tail (the assistant turn and the tool
     * observation) — and a single execution can run many iterations over a growing
     * conversation. This buffer keeps the messages already built and reuses them whenever
     * the working-memory prefix they were built from is untouched, appending only the
     * entries that are new.
     *
         * <p>Reuse is allowed only when two conditions hold:
         * <ul>
         *   <li><b>the tool-catalog variant is unchanged</b> — the first-system-message
         *       enhancement differs between normal iterations and forced-final ones (empty
         *       catalog), so a switch between them rebuilds everything once;</li>
         *   <li><b>the working-memory prefix is identity-equal to what was materialised</b> —
         *       eviction or recall replace/remove entries mid-list, which would silently
         *       shift content under the cached messages; an eviction always shrinks the list
         *       at the moment it fires, but later appends can grow it back past the cached
         *       size, so the prefix is verified rather than inferred from a size check.</li>
         * </ul>
         *
         * <p>The enhancement goes on the <em>first system entry wherever it sits</em>, not
         * unconditionally at index 0: episodic recall (ADR-0078 D4) inserts entries at the
         * head of the window, so a recalled entry — not the agent's system prompt — can be
         * the first element. Index-0 enhancement would silently skip the real system prompt
         * and run the iteration without the tool catalog and format instructions.
         *
         * <p>Identity rather than value comparison is what keeps the scan cheap: entries are
         * immutable records that the strategy never re-creates, and tail appends don't disturb
         * the materialised prefix at all.
         */
    static final class MessageBuffer {

        private List<LlmMessage>          messages = List.of();
        private List<MemoryEntry>         pinned   = List.of();
        private String                    variant  = null;   // "toolCatalog + suffix" currently held

        /**
         * Returns the message list for the current working memory, reusing the cached
         * prefix when safe and appending only the newly added entries.
         *
         * @param toolCatalog the text catalog for this iteration — empty on forced-final
         *                    iterations, which also silences {@code suffix}
         * @param suffix      the format-instruction suffix appended after the catalog on
         *                    the first system message; ignored when {@code toolCatalog}
         *                    is empty
         */
        List<LlmMessage> build(MemoryManager memory, String toolCatalog, String suffix) {
            // The cache below holds the full list; the window is applied to what is handed out,
            // so a media dropped from one call is still there for the next incremental build.
            return ToolMediaWindow.apply(buildFull(memory, toolCatalog, suffix));
        }

        private List<LlmMessage> buildFull(MemoryManager memory, String toolCatalog, String suffix) {
            List<MemoryEntry> entries     = memory.workingMemory();
            String            effectiveSuffix = toolCatalog.isEmpty() ? "" : suffix;
            String            desired     = toolCatalog + '\u0001' + effectiveSuffix;
            int               cached      = pinned.size();

            if (cached <= entries.size() && desired.equals(variant) && prefixIntact(entries)) {
                List<LlmMessage> result = new ArrayList<>(entries.size());
                result.addAll(messages);
                for (int i = cached; i < entries.size(); i++) {
                    result.add(materializeTail(entries.get(i)));
                }
                messages = result;
                pinned   = List.copyOf(entries);
                return result;
            }

            List<LlmMessage> result = new ArrayList<>(entries.size());
            int enhanced = -1;
            for (int i = 0; i < entries.size(); i++) {
                if ("system".equals(entries.get(i).role())) {
                    enhanced = i;
                    break;
                }
            }
            for (int i = 0; i < entries.size(); i++) {
                MemoryEntry e = entries.get(i);
                if (i == enhanced) {
                    result.add(new LlmMessage("system", e.content() + toolCatalog + effectiveSuffix));
                } else if (enhanced >= 0 && i > enhanced) {
                    result.add(materializeTail(e));
                } else {
                    result.add(materialize(e));
                }
            }
            messages = result;
            pinned   = List.copyOf(entries);
            variant  = desired;
            return result;
        }

        /** True when every previously materialised entry is still the same object at the same slot. */
        private boolean prefixIntact(List<MemoryEntry> entries) {
            for (int i = 0; i < pinned.size(); i++) {
                if (entries.get(i) != pinned.get(i)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * An entry after the first system message. A {@code "system"} entry there — the
         * SUMMARIZE context summary, recalled episodes, Reflexion's injected blocks — is sent
         * as an {@value #AUTOMATED_PREFIX} {@code "user"} turn: providers that require the
         * system message first (qwen via LiteLLM) reject it with INVALID_REQUEST. Memory keeps
         * the original role; only the outgoing request changes.
         */
        static LlmMessage materializeTail(MemoryEntry e) {
            LlmMessage m = materialize(e);
            if (!"system".equals(m.role())) return m;
            return new LlmMessage("user", AUTOMATED_PREFIX + m.content(), null, null, m.media());
        }

        /**
         * The plain, un-enhanced form of a memory entry: what the adapter turns into provider
         * messages. It is {@link LlmMessage#of(MemoryEntry)} and nothing else, on purpose: this
         * used to copy the fields by hand and dropped the media of any entry that carried
         * tool-call metadata, which no entry did until a tool could return an image. The
         * conversion, and the test that pins every field of an entry to it, live in one place
         * so a field added later cannot be dropped here by omission.
         */
        static LlmMessage materialize(MemoryEntry e) {
            return LlmMessage.of(e);
        }
    }

    /**
     * The text tool catalog for one execution pass, computed once before the loop and
     * reused on every iteration. Empty when tools are withheld entirely (native
     * function-calling, or no tools resolved) — the same condition that omits the
     * catalog and format instructions from {@link MessageBuffer}. The system message
     * it is appended to must stay uncached (see {@link #maybeInjectSynthesis}), but the
     * catalog string itself depends only on {@code resolvedTools}/{@code nativeTools},
     * both stable for the whole pass, so rebuilding it per iteration would re-serialize
     * every tool's argument schema for a string that never changes.
     */
    static String toolCatalog(List<io.ara.core.tool.AraTool> resolvedTools, boolean nativeTools) {
        return (nativeTools || resolvedTools.isEmpty()) ? "" : ToolCatalogFormatter.format(resolvedTools);
    }

    /** Logs the outcome of one iteration at DEBUG — tool call requested, or not. */
    static void logIterationResult(LlmCompletion completion, int iterations, int maxIterations, String taskId) {
        // SLF4J evaluates the log arguments eagerly, so the extractToolName() JSON parse
        // below would run on every tool-call iteration even with DEBUG off — a full Jackson
        // readTree per reasoning step for a message nobody reads. Guard the whole body.
        if (!log.isDebugEnabled()) return;
        if (completion.hasToolCall()) {
            String toolName = ToolCallParser.extractToolName(completion.toolCallJson());
            log.debug("Iteration {}/{} — finishReason={} hasToolCall=true tool={} tokens={}",
                    iterations, maxIterations, completion.finishReason(), toolName, completion.totalTokens());
        } else {
            log.debug("Iteration {}/{} — finishReason={} hasToolCall=false tokens={}",
                    iterations, maxIterations, completion.finishReason(), completion.totalTokens());
        }
    }

    // ── LLM call: deadline enforcement and retry ────────────────────────────────

    /**
     * Fires the deadline interrupts raised by {@link #completeWithin}. One shared,
     * daemon-ish virtual-thread scheduler for the whole process rather than one per
     * agent or per call: a watchdog only ever sleeps and then interrupts, so a single
     * timer serves any number of concurrent executions.
     */
    private static final ScheduledExecutorService DEADLINE_WATCHDOG = deadlineWatchdog();

    /**
     * Builds the watchdog scheduler with {@code removeOnCancelPolicy(true)}.
     *
     * <p>{@link java.util.concurrent.Executors#newSingleThreadScheduledExecutor} returns a delegating wrapper
     * with no way to set that policy, and the JDK default is {@code false}: every watchdog
     * cancelled by {@link #completeWithin} would then stay in the singleton's
     * {@code DelayedWorkQueue} until its original deadline elapsed — holding the caller
     * thread and gate arrays for up to the full execution timeout, and making every LLM
     * call in the process contend on that one queue to offer and remove it. The policy is
     * why this constructs the {@link ScheduledThreadPoolExecutor} directly.
     */
    private static ScheduledExecutorService deadlineWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                1, Thread.ofVirtual().name("ara-llm-deadline").factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Attempts for one LLM call: the initial call plus {@value #LLM_MAX_ATTEMPTS} - 1
     * retries. Only {@link LlmException#isRetryable()} failures are retried — see
     * {@link #completeWithRetry}.
     */
    private static final int LLM_MAX_ATTEMPTS = 4;
    /** First backoff delay; doubles per attempt up to {@link #LLM_RETRY_MAX_DELAY}. */
    private static final Duration LLM_RETRY_BASE_DELAY = Duration.ofMillis(500);
    /** Ceiling for a single backoff delay, so a long loop cannot stall on one slow provider. */
    private static final Duration LLM_RETRY_MAX_DELAY = Duration.ofSeconds(8);

    /**
     * Performs one reasoning step's LLM call: streaming when the agent asked for it and
     * the caller supplied a token sink, blocking otherwise. Both paths are bounded by
     * {@code deadline}; the blocking path additionally retries retryable failures.
     *
     * <p><strong>Streaming is never retried.</strong> Tokens already handed to {@link
     * AgentTask#tokenCallback()} cannot be un-sent, so a second attempt would duplicate
     * them in the caller's stream — a worse failure than surfacing the error.
     *
     * @throws ExecutionTimeoutException if {@code deadline} passes before the call returns
     * @throws InterruptedException      if the calling thread is cancelled while waiting
     */
    static LlmCompletion callLlm(
            LlmClient llm, List<LlmMessage> messages, LlmCallContext stepCtx,
            AgentTask task, Instant deadline, AgentConfig config) throws InterruptedException {

        if (config.streamingEnabled() && task.tokenCallback() != null) {
            return streamAndCollect(llm, messages, stepCtx, task, deadline, config);
        }
        return completeWithRetry(llm, messages, stepCtx, deadline, config, task.taskId());
    }

    /**
     * Calls {@link LlmClient#complete} with bounded retries on transient provider failures.
     *
     * <p>Only {@link LlmException}s reporting {@link LlmException#isRetryable()} are retried
     * — rate limits, network blips and 5xx. Everything else propagates on the first attempt:
     * a non-retryable {@code LlmException} (auth, invalid request, context length) will fail
     * identically however many times it is repeated, and a plain {@code RuntimeException}
     * from a client carries no retry semantics at all, so re-issuing it would risk
     * duplicating a side effect the framework knows nothing about.
     *
     * <p>Backoff never borrows time the task does not have: if the next delay would run past
     * {@code deadline}, the last failure is rethrown instead of sleeping into a timeout.
     */
    static LlmCompletion completeWithRetry(
            LlmClient llm, List<LlmMessage> messages, LlmCallContext ctx,
            Instant deadline, AgentConfig config, String taskId) throws InterruptedException {

        List<LlmMessage> request = messages;
        for (int attempt = 1; ; attempt++) {
            try {
                return completeWithin(llm, request, ctx, deadline, config);
            } catch (LlmException e) {
                Duration backoff = backoffFor(attempt);
                if (!e.isRetryable()
                        || attempt >= LLM_MAX_ATTEMPTS
                        || Instant.now().plus(backoff).isAfter(deadline)) {
                    throw e;
                }
                if (e.isEmptyResponse()) {
                    // The same request to the same model yields the same empty answer — a tool call the
                    // server could not parse is reproduced, not shaken off by waiting. So the retry is not
                    // identical: it tells the model what went wrong and what to do instead. Built from the
                    // original messages each time, so the correction is never stacked.
                    request = withEmptyResponseCorrection(messages);
                }
                log.warn("LLM call failed for task [{}] (attempt {}/{}, {}): retrying in {} ms{} — {}",
                        taskId, attempt, LLM_MAX_ATTEMPTS, e.errorType(), backoff.toMillis(),
                        e.isEmptyResponse() ? " with a correction appended" : "", e.getMessage());
                Thread.sleep(backoff);
            }
        }
    }

    /** What the retry after an empty completion says to the model; public text because a tester reads it in the request. */
    static final String EMPTY_RESPONSE_CORRECTION =
            "Your previous reply was empty: nothing reached me, or a tool call in it could not be read. "
                    + "Reply again, in one of two ways: call exactly one of the available tools, using its exact name "
                    + "and valid JSON arguments; or, if no tool is needed, answer in plain text.";

    private static List<LlmMessage> withEmptyResponseCorrection(List<LlmMessage> messages) {
        List<LlmMessage> corrected = new java.util.ArrayList<>(messages);
        corrected.add(LlmMessage.user(EMPTY_RESPONSE_CORRECTION));
        return List.copyOf(corrected);
    }

    /** Exponential backoff for {@code attempt} (1-based), capped at {@link #LLM_RETRY_MAX_DELAY}. */
    private static Duration backoffFor(int attempt) {
        Duration delay = LLM_RETRY_BASE_DELAY.multipliedBy(1L << (attempt - 1));
        return delay.compareTo(LLM_RETRY_MAX_DELAY) > 0 ? LLM_RETRY_MAX_DELAY : delay;
    }

    /**
     * Runs one blocking {@link LlmClient#complete} bounded by {@code deadline}.
     *
     * <p>The call stays on the calling thread — a watchdog interrupts that thread when the
     * deadline passes, rather than the call being handed to a worker. Moving it off-thread
     * would strand the ambient tracing context ({@code Span.makeCurrent()} is thread-local),
     * so the {@code llm.complete} span emitted by {@code InstrumentedLlmClient} would surface
     * as an unrelated root span instead of a child of {@code agent.execute} — and it would
     * leave the abandoned call holding its provider connection with nothing left to cancel it.
     *
     * <p>The {@code done}/{@code expired} handshake, both guarded by {@code gate}, makes the
     * outcome race-free instead of depending on a wall-clock comparison after the fact:
     * whichever side claims {@code gate} first decides. If the calling thread gets there
     * first (call returned or threw before the deadline), it marks {@code done} and the
     * watchdog — finding {@code done} already set — never interrupts at all. If the watchdog
     * gets there first, it marks {@code expired} and interrupts; the calling thread then
     * finds {@code expired} already set once it reclaims {@code gate}, and this method throws
     * {@link ExecutionTimeoutException} unconditionally — <strong>even if {@code llm.complete}
     * had, by then, already returned a normal result or thrown some other exception.</strong>
     * That last part matters: a client that catches the interrupt internally and hands back
     * a completion anyway (some do, treating {@code InterruptedException} as just another
     * error to recover from) must not have that completion mistaken for a real answer to a
     * call this method already gave up on — silently returning it would let a call that
     * timed out one millisecond before the boundary check masquerade as timely, purely
     * depending on how the race landed. Discarding it deterministically here removes that
     * timing dependency instead of leaving it to whichever check happens to run next.
     */
    private static LlmCompletion completeWithin(
            LlmClient llm, List<LlmMessage> messages, LlmCallContext ctx,
            Instant deadline, AgentConfig config) {

        long remainingMs = Duration.between(Instant.now(), deadline).toMillis();
        if (remainingMs <= 0) {
            throw new ExecutionTimeoutException(config.executionTimeout());
        }

        Thread    caller  = Thread.currentThread();
        Object    gate    = new Object();
        boolean[] done    = {false};      // guarded by gate
        boolean[] expired = {false};      // guarded by gate

        ScheduledFuture<?> watchdog = DEADLINE_WATCHDOG.schedule(() -> {
            synchronized (gate) {
                if (done[0]) return;      // call already returned — never interrupt
                expired[0] = true;
                caller.interrupt();
            }
        }, remainingMs, TimeUnit.MILLISECONDS);

        LlmCompletion     result  = null;
        RuntimeException  failure = null;
        try {
            result = llm.complete(messages, ctx);
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            watchdog.cancel(false);
        }

        boolean timedOut;
        synchronized (gate) {
            done[0]  = true;
            timedOut = expired[0];
        }
        if (timedOut) {
            // Absorb any interrupt still pending (from this method's own watchdog, or one
            // the client set again after catching it) so the caller's cancellation check
            // does not misread a deadline as a user-requested terminate().
            Thread.interrupted();
            throw new ExecutionTimeoutException(config.executionTimeout());
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /**
     * Renders an LLM failure as a task failure reason, keeping the typed detail {@link
     * LlmException} carries. Without this the strategy reports only {@code getMessage()},
     * and the {@code errorType}/{@code provider} that told the runtime whether the failure
     * was even worth retrying never reach the caller — who receives an {@link
     * io.ara.core.agent.AgentResponse}, not the exception.
     */
    static String describeLlmFailure(Throwable e) {
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        if (!(e instanceof LlmException le)) {
            return message;
        }
        String provider = le.provider() != null ? "/" + le.provider() : "";
        return "LLM call failed [" + le.errorType() + provider + "]: " + message;
    }

    // ── Tool dispatch and streaming ─────────────────────────────────────────────

    // Tool-dispatch state is the public {@link ReActSupport.DispatchContext} record rather
    // than a second, internal copy: {@link ReActSupport} re-publishes it for external
    // strategy authors, and keeping one record instead of two plus a converter removes a
    // place where the two shapes could silently drift apart.

    /**
     * Dispatches a single tool call and appends the observation to memory.
     *
     * @return {@code true} if the tool call failed — callers that need to react to
     *         failure (e.g. {@link ReflActStrategy}'s reflect-on-tool-failure trigger)
     *         get an explicit signal instead of having to parse the formatted
     *         observation text {@link #recordObservation} writes to memory, which would
     *         couple them to wording that is free to change here.
     */
    static boolean dispatchSingle(ToolCallParser.ToolCallRequest tcr, String legacyToolCallId, ReActSupport.DispatchContext ctx) {
        log.debug("Dispatching tool [{}] for task [{}]", tcr.toolId(), ctx.task().taskId());
        // Prefer the per-call toolCallId from ToolCallRequest; fall back to the legacy
        // top-level field on LlmCompletion for single-call adapters. Resolved into the
        // request itself so the shared dispatch below needs no single-call special case —
        // it is also what reaches TelemetryToolRegistry's tool.call_id attribute.
        String callId = tcr.toolCallId() != null ? tcr.toolCallId() : legacyToolCallId;
        ToolCallParser.ToolCallRequest resolved = callId != null && !callId.equals(tcr.toolCallId())
                ? new ToolCallParser.ToolCallRequest(tcr.toolId(), tcr.argumentJson(), callId)
                : tcr;
        return dispatchBounded(List.of(resolved), ctx);
    }

    /**
     * Turns a {@link ToolResult} into an observation and appends it to working memory
     * and {@code steps} — the shared tail of both {@link #dispatchSingle} and {@link
     * #dispatchParallel}, which differ only in how the result was obtained (direct
     * call vs. collected from a virtual thread).
     *
     * @return {@code !result.success()}
     */
    private static boolean recordObservation(
            ToolCallParser.ToolCallRequest tcr, String callId, ToolResult result, ReActSupport.DispatchContext ctx) {

        Observation observation = Observation.of(tcr.toolId(), result);

        // Guarded because the truncation below allocates a substring on every tool result
        // even when DEBUG is off — the same eager-argument-evaluation trap warned about in
        // logIterationResult. The debug line is the only reader of that substring.
        if (log.isDebugEnabled()) {
            log.debug("Tool [{}] result — success={} output={}",
                    tcr.toolId(), result.success(),
                    observation.text().length() > 300 ? observation.text().substring(0, 300) + "…" : observation.text());
        }
        if (ctx.logIo()) {
            log.info("TOOL RESULT [{}] success={} output={}",
                    tcr.toolId(), result.success(), truncate(observation.text(), ctx.logIoMaxChars()));
        }

        // The media stay on the entry of the result they belong to, so eviction removes the two
        // together and the adapter decides how the provider receives them.
        if (callId != null && !callId.isBlank()) {
            ctx.memory().appendToWorkingMemory(MemoryEntry.of("tool", observation.text(),
                    new ToolCallMetadata(callId, tcr.toolId()), observation.media()));
        } else {
            ctx.memory().appendToWorkingMemory(
                    MemoryEntry.of("user", observation.asTextProtocolTurn(), observation.media()));
        }
        RunEvents.record(ctx.task(), ctx.steps(), ExecutionStep.observation(result, ctx.iteration()));
        return !result.success();
    }

    /**
     * Dispatches multiple tool calls in parallel using virtual threads (Java 21).
     *
     * <p>All tools run concurrently; results are collected in submission order and
     * appended to working memory once all threads complete. This avoids blocking
     * the loop while waiting for slow tools (e.g. web search + file write).
     *
     * @return {@code true} if any of the dispatched calls failed
     */
    static boolean dispatchParallel(List<ToolCallParser.ToolCallRequest> calls, ReActSupport.DispatchContext ctx) {
        return dispatchBounded(calls, ctx);
    }

    /**
     * Runs {@code calls} on virtual threads and collects their results, giving up on any
     * that has not finished by {@code ctx.deadline()}.
     *
     * <p>Used for a lone tool call as much as for a batch. A single call used to run inline
     * on the reasoning thread to save one virtual thread — but that put the most common
     * dispatch shape on the one path with no deadline at all, so a tool that never returned
     * (a hung MCP server joining an unresponsive future, a shell command still streaming
     * output) blocked the whole agent indefinitely, ignoring {@code executionTimeout}.
     * Starting a virtual thread costs microseconds; an unbounded wait costs the session.
     */
    /**
     * Runs one tool call and turns an exception it throws into a failed {@link ToolResult}, so
     * the model reads "this call failed, because …" and can react — retry with other arguments,
     * pick another tool, or answer without it. A tool that throws is a failed action, not a
     * failed run: the scope filter, for one, refuses an unauthorised call by throwing, and that
     * refusal must reach the model, not abort the task.
     *
     * <p>The one place this decision lives for every strategy that dispatches tools (the ReAct
     * family and plan_execute): plan_execute used to let the exception escape and fail the whole
     * run, losing every step already done, while ReAct reported it — the same tool error ended
     * two runs in two different ways. The run's own deadline and cancellation are not affected:
     * they are enforced around this call, by whoever waits for it.
     */
    static ToolResult executeTool(ToolRegistry tools, String toolId, String argumentJson, AgentTask task) {
        try {
            return tools.execute(toolId, argumentJson, task);
        } catch (RuntimeException e) {
            log.warn("Tool [{}] threw an exception; reported to the model as a failed call", toolId, e);
            return ToolResult.failure(toolId, "Unexpected error: " + e.getMessage());
        }
    }

    private static boolean dispatchBounded(List<ToolCallParser.ToolCallRequest> calls, ReActSupport.DispatchContext ctx) {
        int n = calls.size();
        Map<Integer, ToolResult> results = new ConcurrentHashMap<>(n);
        CountDownLatch latch = new CountDownLatch(n);
        // Retained so the abandonment paths below can interrupt stragglers — without a
        // reference there is no way to signal a tool blocked on I/O, and it would sit on
        // its connection (and any lease-backed transport) until the I/O itself gave up.
        List<Thread> workers = new ArrayList<>(n);
        ToolRegistry tools = ctx.tools();

        for (int i = 0; i < n; i++) {
            final int idx = i;
            final ToolCallParser.ToolCallRequest tcr = calls.get(idx);
            if (ctx.logIo()) {
                log.info("TOOL CALL [{}] args={}", tcr.toolId(), truncate(tcr.argumentJson(), ctx.logIoMaxChars()));
            }
            ctx.task().notifyToolCall(tcr.toolId(), tcr.argumentJson());
            RunEvents.record(ctx.task(), ctx.steps(), ExecutionStep.toolCall(tcr.toolId(), tcr.argumentJson(), ctx.iteration()));
            // A derived, per-call task carrying only this call's toolCallId (for
            // TelemetryToolRegistry's tool.call_id attribute) — created here, on the
            // dispatching thread, and handed to the virtual thread below. AgentTask is
            // immutable, so this is just a local value each call gets its own copy of;
            // it does not mutate the shared task the other concurrent calls still see.
            AgentTask dispatchTask = (tcr.toolCallId() != null && !tcr.toolCallId().isBlank())
                    ? ctx.task().withAttachment(TelemetryToolRegistry.TOOL_CALL_ID_ATTACHMENT_KEY, tcr.toolCallId())
                    : ctx.task();
            // wrapForPropagation captures the ambient tracing context (e.g. the current
            // agent.execute span) on THIS thread, before the virtual thread starts — tracing
            // context is thread-local and does not otherwise survive the hop, which would
            // make the tool.execute span below appear as an unrelated root span.
            workers.add(Thread.ofVirtual().start(tools.wrapForPropagation(() -> {
                try {
                    results.put(idx, executeTool(tools, tcr.toolId(), tcr.argumentJson(), dispatchTask));
                } finally {
                    latch.countDown();
                }
            })));
        }

        // Bounded wait: tools that hang must not block the loop past the deadline.
        // Unfinished calls fall back to the "result missing" placeholder below; the
        // hung workers themselves are interrupted so a tool blocked on I/O gets the
        // same cooperative unblock signal AgentSession.requestCancel() uses, instead
        // of holding its connection open until the I/O times out on its own.
        try {
            long remainingMs = Math.max(0, Duration.between(Instant.now(), ctx.deadline()).toMillis());
            if (!latch.await(remainingMs, TimeUnit.MILLISECONDS)) {
                log.warn("Tool dispatch did not finish before deadline for task [{}] ({} call(s))",
                        ctx.task().taskId(), n);
                workers.forEach(Thread::interrupt);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // preserve the cancel signal for the loop's next check
            workers.forEach(Thread::interrupt);   // propagate it to the in-flight tools too
            log.warn("Tool dispatch interrupted for task [{}]", ctx.task().taskId());
        }

        // Append observations in submission order for deterministic memory layout
        boolean anyFailed = false;
        for (int i = 0; i < n; i++) {
            ToolCallParser.ToolCallRequest tcr = calls.get(i);
            ToolResult result = results.getOrDefault(i,
                    ToolResult.failure(tcr.toolId(), "result missing — thread may have been lost"));
            anyFailed |= recordObservation(tcr, tcr.toolCallId(), result, ctx);
        }
        return anyFailed;
    }

    /**
     * Runs {@code work} on a dedicated virtual thread, with {@code tools}'s ambient tracing
     * context propagated across the hop (see {@link ToolRegistry#wrapForPropagation}), bounded
     * by {@code deadline}. If {@code work} has not produced a result by then, the worker is
     * interrupted and abandoned — never joined, so a worker blocked on I/O that ignores the
     * interrupt cannot strand this call too — and {@link ExecutionTimeoutException} is thrown.
     *
     * <p>docs/analysis/concurrency-hardening.md P0/U1, 2026-09-22 — introduced for {@link
     * PlanExecuteStrategy#dispatchTool}, U2's target: unlike {@link #dispatchBounded}'s batch of
     * (possibly zero) parallel calls, which already has a bound and deliberately falls back to a
     * per-call "result missing" placeholder rather than aborting the whole dispatch, {@code
     * dispatchTool} handles exactly one call with no deadline at all before this — a hung tool
     * (a stuck MCP server, a shell command still streaming) blocked the whole step, and the step
     * loop's own {@code checkTimeout} boundary check was never reached because the call never
     * returned. Deliberately <strong>not</strong> used for an {@code LlmClient} call: see {@link
     * #completeWithin}'s own javadoc for why an LLM call stays on the calling thread instead
     * (stranded tracing context, an abandoned provider connection nothing would close) — a tool
     * call has neither problem, since {@code wrapForPropagation} carries the tracing context
     * across the hop and {@code AraTool}/{@code ToolRegistry} implementations own their own
     * connection lifecycle rather than this method holding one open.
     *
     * @throws ExecutionTimeoutException if {@code deadline} passes before {@code work} completes
     * @throws InterruptedException      if the calling thread is cancelled while waiting
     */
    static <T> T runBounded(ToolRegistry tools, Supplier<T> work, Instant deadline, Duration executionTimeout)
            throws InterruptedException {

        long remainingMs = Math.max(0, Duration.between(Instant.now(), deadline).toMillis());
        if (remainingMs <= 0) {
            throw new ExecutionTimeoutException(executionTimeout);
        }

        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        Thread worker = Thread.ofVirtual().start(tools.wrapForPropagation(() -> {
            try {
                result.set(work.get());
            } catch (RuntimeException e) {
                failure.set(e);
            } finally {
                done.countDown();
            }
        }));

        boolean finished;
        try {
            finished = done.await(remainingMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            worker.interrupt();   // propagate the calling thread's own cancellation to the worker
            throw e;
        }
        if (!finished) {
            worker.interrupt();   // best-effort — abandoned either way, never joined
            throw new ExecutionTimeoutException(executionTimeout);
        }

        RuntimeException f = failure.get();
        if (f != null) {
            throw f;
        }
        return result.get();
    }

    /**
     * Appends the LLM's output to working memory in the form the next reasoning step
     * (and, for native tool calls, the adapter reconstructing the assistant turn)
     * expects, then records the {@code thought} step. Three shapes, in priority order:
     * multiple native tool calls (serialized so the adapter can reconstruct one AiMessage
     * carrying all of them), a single native tool call (kept as structured metadata for
     * reconstruction), or plain text.
     */
    /**
     * Whether {@code completion}'s reasoning should become a {@code REASONING} step: only when the
     * provider returned some <em>and</em> the agent's profile asked for it. The second condition is a
     * privacy gate that lives here and not in the clients: a client returns whatever the provider gave,
     * and what a run records and shows is the agent's decision.
     */
    static boolean shouldRecordReasoning(AgentConfig config, LlmCompletion completion) {
        return Boolean.TRUE.equals(config.returnReasoning()) && completion.hasReasoning();
    }

    static void recordAssistantOutput(
            MemoryManager memory, List<ExecutionStep> steps, LlmCompletion completion,
            String output, int iterations, AgentTask task, AgentConfig config) {
        String taskId = task.taskId();

        if (!completion.toolCalls().isEmpty()) {
            try {
                String callsJson = MAPPER.writeValueAsString(completion.toolCalls().stream()
                        .map(e -> Map.of(
                                "id",   e.toolCallId() != null ? e.toolCallId() : "",
                                "name", e.toolId(),
                                "args", e.argumentJson()))
                        .toList());
                memory.appendToWorkingMemory("assistant_tool_calls", callsJson);
            } catch (Exception ex) {
                log.warn("Failed to serialise parallel tool calls for task [{}]: {}", taskId, ex.getMessage());
                memory.appendToWorkingMemory("assistant", output);
            }
        } else if (completion.hasToolCall() && completion.toolCallId() != null) {
            // Legacy single-call shape: grab name and args together — the two separate
            // accessors above would readTree the same JSON twice to produce one metadata.
            ToolCallParser.ToolCallRequest parsed =
                    ToolCallParser.extractNameAndArgs(completion.toolCallJson());
            ToolCallMetadata meta = new ToolCallMetadata(completion.toolCallId(), parsed.toolId());
            memory.appendToWorkingMemory("assistant_tool_call", parsed.argumentJson(), meta);
        } else {
            memory.appendToWorkingMemory("assistant", output);
        }
        // The model's own reasoning, when the provider returned it and the agent asked for it, comes
        // first: it precedes the text it led to. It is a step of its own kind, not a thought.
        if (shouldRecordReasoning(config, completion)) {
            RunEvents.record(task, steps, ExecutionStep.reasoning(completion.reasoning(), iterations));
        }
        // A thought is what the model wrote as this step. A native tool call with no accompanying text
        // wrote nothing, and recording an empty thought for it put a blank step in the response, the
        // trace and the event stream on every such call (the call itself is still recorded, as its own
        // TOOL_CALL step). The memory entry above is unaffected.
        if (output != null && !output.isBlank()) {
            RunEvents.record(task, steps, ExecutionStep.thought(output, iterations));
        }
    }

    /**
     * Returns a failure result if the next LLM call would exceed the configured cost
     * budget, else {@code null} (meaning: proceed as normal). A plain nullable return
     * rather than a richer type: there are exactly two outcomes here (fail now, or
     * nothing to report), not three branches worth naming.
     */
    static ExecutionResult checkBudget(
            AgentConfig config, String taskId, int totalPromptTokens, int totalOutputTokens,
            int iterations, List<ExecutionStep> steps) {

        Budget budget = config.costBudget();
        Money inputRate  = config.costInputPer1kTokens();
        Money outputRate = config.costOutputPer1kTokens();
        if (inputRate.amount().signum() == 0 && outputRate.amount().signum() == 0) {
            return null;
        }
        Money spent = inputRate.multiply(fraction(totalPromptTokens))
                .plus(outputRate.multiply(fraction(totalOutputTokens)));
        Money nextEst = outputRate.multiply(fraction(config.maxTokensPerStep()));
        if (budget.permits(spent.plus(nextEst))) {
            return null;
        }
        log.warn("Task [{}] cost budget exceeded: spent={} nextEst={} limit={}",
                taskId, spent, nextEst, budget);
        return ExecutionResult.failure(
                "Cost budget %s exceeded (spent %s + next est. %s)".formatted(budget, spent, nextEst),
                iterations, totalPromptTokens, totalOutputTokens, steps);
    }

    /** Divisor for the per-1k token rate, hoisted so the hot budget path allocates only the result. */
    private static final java.math.BigDecimal ONE_THOUSAND = java.math.BigDecimal.valueOf(1_000);

    private static java.math.BigDecimal fraction(int tokens) {
        return java.math.BigDecimal.valueOf(tokens).divide(ONE_THOUSAND);
    }

    /**
     * Charges the run's {@link RunBudget} — if the task's {@link io.ara.core.agent.RunContext}
     * carries one (ADR-0069 D2/D3 propagation) — for the tokens spent on one LLM call, and
     * fails the step if any axis (or an ancestor {@code HierarchicalBudget}) is now over its
     * cap. This is the enforcement path ADR-0069's structural wiring left as a follow-up once
     * {@link RunBudget} (ADR-054 D6) existed: {@link io.ara.runtime.workflow.DataflowScheduler}
     * already charges it per node occurrence, but a leaf agent running the React loop outside
     * a workflow never did.
     *
     * <p>One charge per LLM call — the reasoning call every iteration makes, and each
     * reflection call {@link ReflActStrategy} adds on top of it — mirrors {@link RunBudget}'s
     * own rule for the workflow engine ("one journal entry = one activation") applied to the
     * unit of activation a ReAct-shaped loop actually has: a model call, not a tool dispatch.
     *
     * <p>Post-hoc by design, like {@link RunBudget#charge} itself: the call has already
     * happened and its tokens are already spent by the time this runs, so a breach stops the
     * run before its <em>next</em> call, not mid-call. When no {@link RunBudget} is attached
     * to this run — the common case, most agents execute outside a governed workflow — this
     * is a no-op; {@link #checkBudget}'s local {@code costBudget} check is unaffected either
     * way, the two are independent governors.
     *
     * @return a failure result naming the exceeded axis, or {@code null} to continue as normal
     */
    static ExecutionResult chargeRunBudget(
            AgentConfig config, AgentTask task, int promptTokens, int outputTokens,
            int iterations, int totalPromptTokens, int totalOutputTokens, List<ExecutionStep> steps) {

        Optional<RunBudget> maybeBudget = RunBudget.from(task.runContext());
        if (maybeBudget.isEmpty()) {
            return null;
        }
        RunBudget budget = maybeBudget.get();
        Money cost = costInCurrency(config, promptTokens, outputTokens, budget.currency());
        RunBudget.Charge charge = budget.charge(Spend.of(cost, promptTokens + outputTokens, 1));
        if (charge instanceof RunBudget.Charge.Exceeded ex) {
            log.warn("Task [{}] run budget exceeded on {}: {}", task.taskId(), ex.axis(), ex.detail());
            return ExecutionResult.failure(
                    "Run budget exceeded on %s: %s".formatted(ex.axis(), ex.detail()),
                    iterations, totalPromptTokens, totalOutputTokens, steps);
        }
        return null;
    }

    /**
     * The cost of one LLM call in {@code currency}, from the agent's configured per-1k-token
     * rates — {@link Money#zero} when those rates are priced in a different currency than the
     * run budget's, rather than let {@link Money#plus} throw on a mismatch this call site did
     * not cause: an operator who wires a run budget in one currency against agents priced in
     * another gets an under-counted cost axis instead of a crashed run.
     */
    private static Money costInCurrency(AgentConfig config, int promptTokens, int outputTokens, String currency) {
        Money inputRate = config.costInputPer1kTokens();
        Money outputRate = config.costOutputPer1kTokens();
        if (!inputRate.currency().equals(currency) || !outputRate.currency().equals(currency)) {
            return Money.zero(currency);
        }
        return inputRate.multiply(fraction(promptTokens)).plus(outputRate.multiply(fraction(outputTokens)));
    }

    /** Truncates a string for INFO-level I/O logging; {@code maxChars <= 0} disables truncation. */
    static String truncate(String s, int maxChars) {
        if (s == null) return "<null>";
        if (maxChars <= 0 || s.length() <= maxChars) return s;
        return s.substring(0, maxChars) + "…[+" + (s.length() - maxChars) + "]";
    }

    /** Rough characters-per-token ratio used only to estimate streaming usage (see {@link #streamAndCollect}). */
    private static final int APPROX_CHARS_PER_TOKEN = 4;

    /** Rough token estimate from a character count (~{@value #APPROX_CHARS_PER_TOKEN} chars/token). */
    static int estimateTokensFromChars(int chars) {
        return chars <= 0 ? 0 : Math.max(1, chars / APPROX_CHARS_PER_TOKEN);
    }

    /**
     * Calls {@link LlmClient#stream} and blocks until all tokens have been emitted,
     * forwarding each token to {@link AgentTask#tokenCallback()} for SSE delivery.
     * Returns a synthetic {@link LlmCompletion} built from the accumulated text.
     */
    static LlmCompletion streamAndCollect(
            LlmClient llm,
            List<LlmMessage> messages,
            LlmCallContext ctx,
            AgentTask task,
            Instant deadline,
            AgentConfig config) throws InterruptedException {

        StringBuilder          buf   = new StringBuilder();
        CountDownLatch         latch = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        // Filled by the adapter's terminal callback when the client supports the
        // completion sink (LlmCallContext.withCompletionSink): lets a stream that
        // produced only tool calls (no text tokens) be reused below instead of
        // re-issuing the whole call in blocking mode. Attached via a context copy so
        // the caller's context object stays untouched.
        AtomicReference<LlmCompletion> streamedCompletion = new AtomicReference<>();
        LlmCallContext streamCtx = ctx.hasCompletionSink()
                ? ctx
                : ctx.withCompletionSink(streamedCompletion::set);

        llm.stream(messages, streamCtx).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String token) {
                buf.append(token);
                try {
                    task.tokenCallback().accept(token);
                } catch (Exception e) {
                    log.warn("Token callback threw for task [{}]: {}", task.taskId(), e.getMessage());
                }
            }

            @Override public void onError(Throwable t)  { err.set(t); latch.countDown(); }
            @Override public void onComplete()           { latch.countDown(); }
        });

        // Bounded wait: a stream that never completes must not block past the deadline.
        // On timeout (or interrupt) the subscription is cancelled before giving up —
        // without that, the publisher keeps streaming into this dead task: the buffer
        // above keeps growing and the SSE tokenCallback keeps firing for a task the
        // caller has already been told failed. Cancelling stops the delivery, not the
        // provider connection — langchain4j's streaming call hands back no handle to
        // close, so the connection drains on its own and its tokens are discarded.
        long remainingMs = Math.max(0, Duration.between(Instant.now(), deadline).toMillis());
        try {
            if (!latch.await(remainingMs, TimeUnit.MILLISECONDS)) {
                cancelQuietly(subscription.get());
                throw new ExecutionTimeoutException(config.executionTimeout());
            }
        } catch (InterruptedException e) {
            cancelQuietly(subscription.get());
            throw e;
        }

        if (err.get() != null) {
            throw new io.ara.core.llm.LlmException("Streaming LLM call failed: " + err.get().getMessage(), err.get());
        }

        String text = buf.toString();

        // When the stream emits blank text there are two possibilities: an adapter without
        // sink support used the blocking complete() fallback (LlmClient.super.stream) and
        // only forwarded .text() — dropping a native tool-call response — or an adapter WITH
        // sink support streamed a response that carried only tool calls (GLM-style native
        // tool-call deltas, no text), whose terminal completion is now in the sink.
        // In the second case the result is already in hand: reuse it instead of re-issuing
        // the whole call in blocking mode (a full duplicate generation in tokens and
        // latency, observed with glm-5.3-flash). Only when the sink stayed empty does the
        // blocking retry of completeWithRetry run, exactly as before.
        //
        // P0/U4, 2026-09-22: the retry is routed through completeWithRetry — bounded by the
        // same `deadline` the stream itself was bounded by (whatever is left of it, not a
        // fresh window) and with the same interrupt-watchdog and retryable-failure handling
        // every other blocking LLM call in this class gets.
        if (text.isBlank()) {
            LlmCompletion streamed = streamedCompletion.get();
            if (streamed != null && streamed.hasToolCall()) {
                log.debug("Stream carried no text but a tool-call completion was captured — reusing it, no blocking retry");
                return streamed;
            }
            log.debug("Stream returned blank text — retrying with blocking complete() to recover tool-call metadata");
            return completeWithRetry(llm, messages, ctx, deadline, config, task.taskId());
        }

        // Streaming responses carry no token usage. Returning 0/0 would silently disable
        // the cost-budget check for every streaming call (budget is derived from token
        // counts), so an agent with streamingEnabled + a tight budget would run to
        // maxIterations/timeout ignoring the budget entirely. Estimate instead: ~4 chars
        // per token over the prompt and the generated text. This is approximate — a
        // provider that returns usage in its final chunk should override this — but it
        // keeps budget enforcement and totalTokens reporting meaningfully non-zero.
        int promptChars = 0;
        for (LlmMessage m : messages) {
            if (m.content() != null) promptChars += m.content().length();
        }
        int estPromptTokens = estimateTokensFromChars(promptChars);
        int estOutputTokens = estimateTokensFromChars(text.length());
        // The tokens above are text only; whatever reasoning the provider returned alongside them
        // travels in the sink's terminal completion, which this path used to ignore.
        LlmCompletion streamed = streamedCompletion.get();
        String reasoning = streamed != null ? streamed.reasoning() : null;
        // A model may write a sentence and then call a tool in the same response. The text came as tokens, the
        // calls only in the terminal completion: without them the sentence would be taken for the final answer
        // and the run would end with the tool never called.
        if (streamed != null && streamed.hasToolCall()) {
            return new LlmCompletion(text, estPromptTokens, estOutputTokens, streamed.finishReason(),
                    streamed.toolCallJson(), streamed.toolCallId(), streamed.toolCalls(), true, reasoning);
        }
        return new LlmCompletion(text, estPromptTokens, estOutputTokens, "stop", null, null, List.of(), true, reasoning);
    }

    /**
     * Cancels a stream subscription, swallowing any publisher-side failure: this only
     * runs on paths that are already aborting (timeout/interrupt), where a broken
     * {@code cancel()} must not mask the original reason for stopping.
     */
    private static void cancelQuietly(Flow.Subscription subscription) {
        if (subscription == null) return;
        try {
            subscription.cancel();
        } catch (RuntimeException e) {
            log.debug("Stream subscription cancel() threw while aborting", e);
        }
    }
}
