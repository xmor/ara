package io.ara.runtime.strategy;

import io.ara.core.agent.AgentTask;
import io.ara.core.agent.ExecutionResult;
import io.ara.core.agent.ExecutionStep;
import io.ara.core.llm.LlmCompletion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mutable per-run accumulators: iteration/token tallies, the execution trace and the notes the
 * steps leave for each other. Replaces the previous {@code int[] iters = {0}}
 * single-element-array idiom — a named object mutated in place says what it is; a one-slot array
 * only says how it was smuggled past Java's by-value parameters.
 *
 * <p>Two kinds of state, with two thread-safety contracts:
 * <ul>
 *   <li><b>Usage counters</b> (iterations, prompt and output tokens) are one {@link Usage} shared
 *       by the parent tally and every worker copy of a parallel step batch, and are thread-safe.
 *       They are what {@code maxIterations} and the agent's cost budget are checked against, so
 *       they must be the run's real total at every moment, not only after the batch: a worker
 *       that saw only its own spend plus the parent's starting total let N parallel steps spend
 *       N times the limit, and merging the copies back afterwards overwrote the totals with the
 *       last worker's instead of summing them.</li>
 *   <li><b>Steps and notes</b> are not thread-safe; each worker accumulates its own, and the
 *       parent folds them in via {@link #mergeFrom} — in batch (plan) order, never completion
 *       order — once the whole batch has finished. This mirrors {@code RunEvents}'s own
 *       documented invariant for parallel tool dispatch ("results are collected and recorded
 *       after all of them finish"): a worker tally never announces an {@code ExecutionStep} to
 *       the run's event listener from its own thread, out of plan order, or out of turn with a
 *       sibling's steps. {@link #mergeFrom} is what actually calls {@code RunEvents.record} for
 *       each of them, on the thread driving the plan, in the order the worker produced them.</li>
 * </ul>
 *
 * <p>Considered and discarded: keeping per-worker counters and summing each worker's delta at
 * merge time. The totals would come out right, but only after the batch — the limits would still
 * be checked against a partial count while the steps run, which is exactly when they must hold.
 */
final class PlanTally {

    /** The run's usage, shared by a tally and its worker copies. Thread-safe. */
    private static final class Usage {
        final AtomicInteger iterations   = new AtomicInteger();
        final AtomicInteger promptTokens = new AtomicInteger();
        final AtomicInteger outputTokens = new AtomicInteger();
    }

    private final Usage usage;
    final List<ExecutionStep> steps = new ArrayList<>();
    /**
     * Facts the steps left for the steps after them, in the order they were left. Never
     * truncated: a fact cut in half is worse than none.
     */
    final List<String> notes = new ArrayList<>();
    private final AgentTask task;
    /**
     * {@code false} on the tally that drives the plan; {@code true} on a worker's own copy, which
     * accumulates steps locally instead of announcing them — see the class javadoc.
     */
    private final boolean isWorkerCopy;

    PlanTally(AgentTask task) {
        this(task, new Usage(), false);
    }

    private PlanTally(AgentTask task, Usage usage, boolean isWorkerCopy) {
        this.task = task;
        this.usage = usage;
        this.isWorkerCopy = isWorkerCopy;
    }

    /**
     * A tally for one worker of a parallel step batch: it shares this tally's usage counters, so
     * every limit sees the whole run's spend, and starts with no steps or notes of its own —
     * those are merged back by {@link #mergeFrom} once the batch is done.
     */
    PlanTally copyForWorker() {
        return new PlanTally(task, usage, true);
    }

    /**
     * Folds a worker's steps, notes and budget failure into this (parent) tally, announcing each
     * step to the run's listener in the order the worker recorded them — the one place a
     * worker's {@code ExecutionStep}s are actually emitted, from the thread driving the plan,
     * not the worker's own. Usage needs no merging: it was shared all along. Call once per
     * worker, in batch order, after the whole batch (every worker) has finished — folding one
     * worker while a sibling is still running would race on the sibling's lists.
     */
    void mergeFrom(PlanTally worker) {
        budgetFailure = worker.budgetFailure != null ? worker.budgetFailure : budgetFailure;
        notes.addAll(worker.notes);
        worker.steps.forEach(this::record);
    }

    /** The one place a step is recorded: adds it to {@link #steps} and announces it to the run's listener. */
    void record(ExecutionStep step) {
        if (isWorkerCopy) {
            // A worker's own thread must never announce a step directly: see the class javadoc.
            // mergeFrom replays this same list through the parent's record(...) once the batch
            // is done, which is where the announcement actually happens.
            steps.add(step);
        } else {
            RunEvents.record(task, steps, step);
        }
    }

    // replan() returns a step list, not an ExecutionResult, so a budget breach detected
    // there is parked here for the caller to return — keeps the failure reason honest
    // ("budget exceeded") instead of masquerading as "produced no result".
    ExecutionResult budgetFailure;

    int iterations()   { return usage.iterations.get(); }
    int promptTokens() { return usage.promptTokens.get(); }
    int outputTokens() { return usage.outputTokens.get(); }

    /**
     * Claims one model call against {@code maxIterations}: counts it and returns {@code true}, or
     * returns {@code false} without counting when the limit is already reached. Check and count
     * are one atomic step because parallel workers share the counter — a separate
     * "{@code if (iterations >= max)}" followed by "{@code iterations++}" would let every worker
     * pass the check at {@code max - 1} and overshoot together.
     */
    boolean tryStartIteration(int maxIterations) {
        while (true) {
            int current = usage.iterations.get();
            if (current >= maxIterations) {
                return false;
            }
            if (usage.iterations.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Counts one model call that the caller has already decided to make (re-planning, whose
     * caller checks the limit through {@code mayReplan} on the thread driving the plan, where no
     * worker is running).
     */
    void startIteration() {
        usage.iterations.incrementAndGet();
    }

    /**
     * Adds one model call's tokens to the run's usage and charges it to both budgets: the
     * agent's own cost budget first, then the run's {@code RunBudget} when one is attached. Every
     * model call of a plan — planning, step rounds, re-planning, synthesis — goes through here,
     * so none of them can spend outside a limit; planning and synthesis used to charge only the
     * {@code RunBudget}, leaving a long plan or an expensive synthesis outside the agent's own
     * cost budget.
     *
     * @return the failure to return when a budget is exceeded, or {@code null} when both allow it
     */
    ExecutionResult charge(PlanRun run, LlmCompletion completion) {
        usage.promptTokens.addAndGet(completion.promptTokens());
        usage.outputTokens.addAndGet(completion.outputTokens());
        ExecutionResult exceeded = ReactExecutionSupport.checkBudget(
                run.config(), run.task().taskId(), promptTokens(), outputTokens(), iterations(), steps);
        if (exceeded != null) {
            return exceeded;
        }
        return ReactExecutionSupport.chargeRunBudget(
                run.config(), run.task(), completion.promptTokens(), completion.outputTokens(),
                iterations(), promptTokens(), outputTokens(), steps);
    }

    /** A failed result carrying everything tallied so far. */
    ExecutionResult fail(String reason) {
        return ExecutionResult.failure(reason, iterations(), promptTokens(), outputTokens(), steps);
    }

    /** A successful result carrying everything tallied so far. */
    ExecutionResult succeed(String answer) {
        return ExecutionResult.success(answer, iterations(), promptTokens(), outputTokens(), steps);
    }
}
