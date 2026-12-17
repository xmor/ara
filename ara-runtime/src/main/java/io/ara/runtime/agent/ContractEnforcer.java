package io.ara.runtime.agent;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentContract;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentState;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.agent.ContractViolation;
import io.ara.core.agent.ContractViolation.Phase;
import io.ara.core.agent.ExecutionStep;
import io.ara.core.agent.processor.InputProcessor;
import io.ara.core.agent.processor.MediaValidator;
import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.agent.processor.ProcessingResult;
import io.ara.core.agent.processor.PromptShaper;
import io.ara.core.common.Money;
import io.ara.core.llm.LlmExecutionHints;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Applies an {@link AgentContract} around an {@link AraAgent} execution.
 *
 * <p>Extracted from {@link ContractEnforcingAgent} so that the enforcement order
 * (input → shaping → execute → output, then repair while the output is rejected and
 * {@link AgentContract#outputRepairAttempts()} allows) lives in one place. Adding a new
 * contract phase requires changing only this class.
 */
final class ContractEnforcer {

    private static final Logger log = LoggerFactory.getLogger(ContractEnforcer.class);

    /** Cap on the rejected answer quoted back in a repair attempt's input. */
    static final int MAX_REJECTED_ANSWER_CHARS = 4_000;

    private ContractEnforcer() {}

    static AgentResponse apply(AgentContract contract, AraAgent inner,
                               AgentTask task, Instant start) {
        // ── 1. Input processing ───────────────────────────────────────────────
        Processed<String> processedInput = runChain(
                task.input(), contract.inputProcessors(), InputProcessor::process);
        if (processedInput.rejected()) {
            return violation(task, inner, start, Phase.INPUT, processedInput.rejectionReason(), processedInput.issues());
        }

        // ── 1b. Media validation ──────────────────────────────────────────────
        // Separate from the input chain because a processor only sees the input string and
        // cannot look at an attachment. Runs before shaping and before execution, so a task
        // over its media limits never reaches the model and never spends a token.
        for (MediaValidator validator : contract.mediaValidators()) {
            Optional<String> rejection = validator.validate(task.media());
            if (rejection.isPresent()) {
                return violation(task, inner, start, Phase.MEDIA, rejection.get(), List.of());
            }
        }

        // ── 2+3. Prompt shaping + outputSchema (ADR-014) ──────────────────────
        AgentTask transformedTask = shape(contract, inner, task.withInput(processedInput.value()));

        // ── 4. Delegate ───────────────────────────────────────────────────────
        AgentResponse response = inner.execute(transformedTask);
        if (!response.isSuccess()) return response;

        // ── 5. Output processing, with optional repair ────────────────────────
        Processed<String> processedOutput = runChain(
                response.content(), contract.outputProcessors(), OutputProcessor::process);
        AgentResponse total = response;
        // The last rejection that carried a fallback. When the repairs end on a rejection without one — a
        // later processor rejecting the model's drifting prose, say — that fallback is the answer to keep:
        // it is the last form of the answer a processor judged worth keeping (the MRZ check writes its
        // failed outcome into it), and losing it would lose every field the earlier turns had read well.
        String lastFallback = null;
        int lastFallbackAt = -1;
        for (int attempt = 1; processedOutput.rejected() && attempt <= contract.outputRepairAttempts(); attempt++) {
            log.debug("Agent [{}] task [{}]: output rejected ({}), repair attempt {}/{}",
                    inner.agentId().value(), task.taskId(), processedOutput.rejectionReason(),
                    attempt, contract.outputRepairAttempts());
            if (processedOutput.fallback() != null) {
                lastFallback = processedOutput.fallback();
                lastFallbackAt = processedOutput.rejectedAt();
            }
            // The repair turn takes the native output schema off its calls: a response_format
            // that forces the final JSON leaves the model no way to ask for a tool, and a repair
            // that can only re-emit the rejected shape re-emits it verbatim. The schema is kept
            // for the loop's last call, which is made without tools: unconstrained there, a model
            // answers in prose or tries one more tool call, which the server drops and returns
            // as an empty completion. An answer given before the last call is still governed by
            // the output chain, which re-validates the retry.
            AgentTask repairTask = transformedTask
                    .withInput(repairInput(transformedTask.input(), response.content(),
                            processedOutput.rejectionReason()))
                    .withHints(transformedTask.hints() == null ? null
                            : transformedTask.hints().withOutputSchemaOnFinalCallOnly());
            AgentResponse retry = inner.execute(repairTask);
            total = accumulate(total, retry, start);
            if (!retry.isSuccess()) return total;
            if (sameAnswer(response.content(), retry.content())) {
                log.debug("Agent [{}] task [{}]: repair attempt {} returned the answer already rejected, "
                        + "no further attempt", inner.agentId().value(), task.taskId(), attempt);
                return unrepaired(task, inner, contract, total, start, processedOutput, lastFallback, lastFallbackAt,
                        " (repair stopped: attempt " + attempt + " returned the same answer)");
            }
            response = retry;
            processedOutput = runChain(
                    response.content(), contract.outputProcessors(), OutputProcessor::process);
        }
        if (processedOutput.rejected()) {
            return unrepaired(task, inner, contract, total, start, processedOutput, lastFallback, lastFallbackAt, "");
        }

        return total.withContent(processedOutput.value());
    }

    /**
     * The end of a rejection no repair fixed: the rejection's fallback, passed on through the rest of the output
     * chain, when the processor gave one ({@link ProcessingResult.Reject}); a violation otherwise, or when a later
     * processor rejects the fallback in turn.
     */
    private static AgentResponse unrepaired(AgentTask task, AraAgent inner, AgentContract contract,
                                            AgentResponse total, Instant start, Processed<String> rejected,
                                            String lastFallback, int lastFallbackAt, String howTheRepairEnded) {
        // A rejection without a fallback of its own falls back to the last fallback a rejection carried,
        // resumed from the processor that offered it — the fallback is already shaped by everything before
        // that point, so re-running it there would re-reject it (the MRZ check that wrote its failed outcome
        // into the answer would find the same rows and write it again). Without this, one later processor
        // rejecting the model's drifting prose — a repair turn answered in plain text — would discard the
        // fields every earlier turn had read well.
        String fallback = rejected.fallback();
        int from = rejected.rejectedAt();
        if (fallback == null && lastFallback != null && lastFallbackAt > rejected.rejectedAt()) {
            fallback = lastFallback;
            from = lastFallbackAt;
        }
        if (fallback != null) {
            List<OutputProcessor> rest = contract.outputProcessors()
                    .subList(from + 1, contract.outputProcessors().size());
            Processed<String> kept = runChain(fallback, rest, OutputProcessor::process);
            if (!kept.rejected()) {
                log.info("Agent [{}] task [{}]: output still rejected after the repairs ({}); the processor's "
                        + "fallback is kept", inner.agentId().value(), task.taskId(), rejected.rejectionReason());
                return total.withContent(kept.value());
            }
            rejected = kept;
        }
        return outputViolation(task, inner, total, start, rejected.rejectionReason() + howTheRepairEnded,
                rejected.issues());
    }

    /**
     * Whether a repair attempt returned the answer it was asked to repair, surrounding blanks
     * aside. Then the loop stops: the output chain would reject it for the same reason, and the
     * next attempt would see the same request. A model at temperature 0, reading the same input,
     * gives the same answer every time (observed: five identical repairs of a misread document,
     * each one paying for the whole conversation again).
     *
     * <p>The trade-off: a model that samples could still answer differently on a later attempt,
     * and that chance is given up. It was judged small next to the cost it saves, since a model
     * that repeats itself after being told why it was wrong has nothing new to work from. Only
     * an exact repeat stops the loop: an answer that changed in any way gets the attempts left.
     */
    static boolean sameAnswer(String rejected, String retried) {
        return rejected != null && retried != null && rejected.strip().equals(retried.strip());
    }

    /**
     * The input of a repair attempt: the original request, followed by the rejected answer
     * and the reason the output chain gave. The original input comes first and unchanged, so
     * a strategy or shaper that keys on it still sees it; the rejected answer is capped at
     * {@value #MAX_REJECTED_ANSWER_CHARS} characters, since a runaway answer would otherwise
     * be paid for twice. When the task carries a session, the agent records this exchange in
     * the session's history like any other turn.
     */
    static String repairInput(String originalInput, String rejectedAnswer, String reason) {
        String answer = rejectedAnswer.length() > MAX_REJECTED_ANSWER_CHARS
                ? rejectedAnswer.substring(0, MAX_REJECTED_ANSWER_CHARS) + "\n[… truncated]"
                : rejectedAnswer;
        return originalInput
                + "\n\n---\n"
                + "Your previous answer was rejected by the output contract and must be corrected.\n"
                + "Rejection: " + reason + "\n"
                + "Previous answer:\n" + answer + "\n"
                + "---\n"
                + "Answer the original request again, fixing every problem listed in the rejection. "
                + "Reply with the corrected answer only.";
    }

    /**
     * {@code next} — its content, state, failure reason and provider — carrying the usage of
     * every attempt so far: iterations, tokens, cost and steps add up, and the elapsed time
     * runs from the start of the first attempt. A repaired task is billed for all of its
     * attempts, not only for the one that passed.
     */
    private static AgentResponse accumulate(AgentResponse previous, AgentResponse next, Instant start) {
        List<ExecutionStep> steps = new ArrayList<>(previous.steps());
        steps.addAll(next.steps());
        return new AgentResponse(
                next.taskId(), next.agentId(), next.content(), next.finalState(),
                previous.iterationsUsed() + next.iterationsUsed(),
                previous.inputTokens() + next.inputTokens(),
                previous.outputTokens() + next.outputTokens(),
                addCost(previous.estimatedCost(), next.estimatedCost()),
                Duration.between(start, Instant.now()),
                next.failureReason(), next.completedAt(), steps, next.llmProvider(), next.violation(),
                next.artifacts(), next.pendingApprovals());
    }

    /**
     * Sums two costs. A failed response carries {@code Money.ZERO_EUR} whatever the agent's
     * currency, so a zero on either side is skipped rather than allowed to trip
     * {@link Money#plus}'s currency check; two non-zero amounts in different currencies cannot
     * be summed without a rate, and the later one is kept.
     */
    private static Money addCost(Money a, Money b) {
        if (a.amount().signum() == 0) return b;
        if (b.amount().signum() == 0) return a;
        return a.currency().equals(b.currency()) ? a.plus(b) : b;
    }

    /**
     * An output rejection that survived every repair attempt (or had none): the same failure
     * reason {@link #violation} gives, but keeping the usage the attempts consumed, so the
     * rejected work still shows up in token and cost accounting.
     */
    private static AgentResponse outputViolation(AgentTask task, AraAgent inner, AgentResponse usage,
                                                 Instant start, String reason,
                                                 List<ProcessingResult.Issue> issues) {
        return new AgentResponse(
                task.taskId(), inner.agentId(), "", AgentState.FAILED,
                usage.iterationsUsed(), usage.inputTokens(), usage.outputTokens(), usage.estimatedCost(),
                Duration.between(start, Instant.now()),
                "Contract output violation: " + reason, Instant.now(), usage.steps(), usage.llmProvider(),
                new ContractViolation(Phase.OUTPUT, issues));
    }

    /**
     * Applies the {@code PromptShaper} chain and any declared {@code outputSchema},
     * returning the task to delegate. When the contract declares neither, {@code task} is
     * returned untouched — no config read, no context entry, exactly the pre-ADR-014 path.
     */
    private static AgentTask shape(AgentContract contract, AraAgent inner, AgentTask task) {
        if (contract.promptShapers().isEmpty() && contract.outputSchema() == null) {
            return task;
        }

        AgentConfig cfg = inner.config();
        String systemPrompt = (cfg != null && cfg.systemPrompt() != null) ? cfg.systemPrompt() : "";

        for (PromptShaper shaper : contract.promptShapers()) {
            systemPrompt = shaper.shape(systemPrompt, task);
        }

        AgentTask shaped = task;
        if (contract.outputSchema() != null) {
            LlmExecutionHints base = shaped.hints() != null ? shaped.hints() : LlmExecutionHints.empty();
            shaped = shaped.withHints(base.withOutputSchema(
                    contract.outputSchema().jsonSchema(), null, false));

            if (cfg == null || !cfg.nativeJsonSchema()) {
                systemPrompt = OutputFormatEnforcer.apply(systemPrompt, contract.outputSchema());
            }
        }

        return shaped.withContextEntry(AgentInstance.CTX_SYSTEM_PROMPT, systemPrompt);
    }

    /**
     * Threads {@code value} through {@code processors}, stopping at the first rejection.
     * Shared by the input and output chains, which differ only in their processor type —
     * previously two copies of the same {@code for} + {@code switch}, each with its own
     * copy of the early-return construction.
     */
    private static <P> Processed<String> runChain(String value, List<P> processors,
                                                  BiFunction<P, String, ProcessingResult> invoker) {
        String current = value;
        for (int index = 0; index < processors.size(); index++) {
            switch (invoker.apply(processors.get(index), current)) {
                case ProcessingResult.Pass pass     -> current = pass.value();
                case ProcessingResult.Reject reject -> {
                    return Processed.rejected(reject.reason(), reject.issues(), reject.fallback(), index);
                }
            }
        }
        return Processed.passed(current);
    }

    private static AgentResponse violation(AgentTask task, AraAgent inner, Instant start,
                                           Phase phase, String reason, List<ProcessingResult.Issue> issues) {
        return AgentResponse.failure(
                task.taskId(), inner.agentId(),
                "Contract " + phase.name().toLowerCase(Locale.ROOT) + " violation: " + reason,
                Duration.between(start, Instant.now()))
                .withViolation(new ContractViolation(phase, issues));
    }

    /**
     * Outcome of a processor chain: either the threaded value, or the reason it was rejected, the itemised issues
     * behind it (empty when the processor only gave a reason), the processor's fallback ({@code null} when it gave
     * none) and the position in the chain of the processor that rejected, where a kept fallback resumes.
     */
    private record Processed<T>(T value, String rejectionReason, List<ProcessingResult.Issue> issues,
                                String fallback, int rejectedAt) {
        static <T> Processed<T> passed(T value) {
            return new Processed<>(value, null, List.of(), null, -1);
        }
        static <T> Processed<T> rejected(String reason, List<ProcessingResult.Issue> issues, String fallback,
                                         int rejectedAt) {
            return new Processed<>(null, reason, issues, fallback, rejectedAt);
        }
        boolean rejected() { return rejectionReason != null; }
    }
}
