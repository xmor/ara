package io.ara.runtime.strategy;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.ExecutionResult;
import io.ara.core.agent.StrategyConfig;
import io.ara.core.common.Budget;
import io.ara.core.common.Money;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.ToolCallEntry;
import io.ara.core.memory.MemoryManager;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.stubs.InMemoryMemoryManager;
import io.ara.runtime.strategy.PlanPhaseLlmClient.Phase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How {@code plan_execute} counts what it spends and what it does with a tool that fails: the
 * usage of parallel steps is one total that every limit sees, a tool that throws is a failed call
 * the model can react to, every call of a turn runs, and every model call — planning included —
 * is charged to the agent's cost budget.
 */
class PlanExecuteStrategyUsageAndToolErrorsTest {

    private static final String FOUR_INDEPENDENT_STEPS = """
            {"steps":[{"id":"s1","goal":"Step A","dependsOn":[]},
                      {"id":"s2","goal":"Step B","dependsOn":[]},
                      {"id":"s3","goal":"Step C","dependsOn":[]},
                      {"id":"s4","goal":"Step D","dependsOn":[]}]}""";

    private static final String TWO_INDEPENDENT_STEPS = """
            {"steps":[{"id":"s1","goal":"Step A","dependsOn":[]},
                      {"id":"s2","goal":"Step B","dependsOn":[]}]}""";

    /** Counts its runs; thread-safe, since parallel steps may call it at the same time. */
    private static final class CountingTool implements AraTool {
        final AtomicInteger runs = new AtomicInteger();

        @Override public String toolId() { return "echo"; }
        @Override public String description() { return "echoes"; }
        @Override public String argumentSchema() { return "{}"; }
        @Override public ToolResult execute(String argumentJson) {
            runs.incrementAndGet();
            return ToolResult.success(toolId(), "echoed");
        }
    }

    /** A registry whose {@code execute} throws for {@code "explode"} and delegates the rest. */
    private static ToolRegistry registryOf(AraTool... tools) {
        return new ToolRegistry() {
            @Override public List<AraTool> resolveEnabled(List<String> ids) { return List.of(tools); }
            @Override public Optional<AraTool> findById(String id) {
                return List.of(tools).stream().filter(tool -> tool.toolId().equals(id)).findFirst();
            }
            @Override public ToolResult execute(String toolId, String argumentJson) {
                if ("explode".equals(toolId)) {
                    throw new IllegalStateException("caller lacks scope 'files:write'");
                }
                return findById(toolId).map(tool -> tool.execute(argumentJson))
                        .orElseGet(() -> ToolResult.failure(toolId, "unknown tool"));
            }
        };
    }

    private static MemoryManager seededMemory() {
        MemoryManager memory = new InMemoryMemoryManager();
        memory.appendToWorkingMemory("system", "You are a helpful AI agent.");
        memory.appendToWorkingMemory("user", "build the model");
        return memory;
    }

    private static AgentConfig.Builder baseConfig(int maxIterations, Integer maxParallelSteps) {
        return AgentConfig.defaults()
                .primaryLlm(LlmProfile.builder().transportId("stub").build())
                .executionTimeout(Duration.ofSeconds(30))
                .maxIterations(maxIterations)
                .strategyConfig(new StrategyConfig.PlanExecute("never", 8, 3, maxParallelSteps));
    }

    private static ExecutionResult run(PlanPhaseLlmClient llm, AgentConfig config, ToolRegistry tools) {
        return new PlanExecuteStrategy().execute(
                AgentTask.of("build the model"), llm, seededMemory(), tools, config);
    }

    private static LlmCompletion callTo(String toolId) {
        return new LlmCompletion("", 5, 5, "tool_calls",
                "{\"tool_id\":\"" + toolId + "\",\"arguments\":{}}");
    }

    private static LlmCompletion closingDone() {
        return new LlmCompletion("", 5, 5, "tool_calls",
                "{\"tool_id\":\"close_step\",\"arguments\":{\"status\":\"done\",\"notes\":[]}}");
    }

    // ── usage of parallel steps ──────────────────────────────────────────────

    @Test
    void parallelSteps_shareOneIterationLimit() {
        // Every step round calls a tool and never closes, so each step would run its 3 rounds.
        // With maxIterations 5 and one call spent on planning, the four parallel steps together
        // may make at most 4 calls. Each worker used to start from a copy of the parent's count
        // and check only its own, so the batch made up to 4 × 3 = 12.
        CountingTool echo = new CountingTool();
        PlanPhaseLlmClient llm = new PlanPhaseLlmClient()
                .planReplies(FOUR_INDEPENDENT_STEPS)
                .stepCompletions(callTo("echo"));

        run(llm, baseConfig(5, 4).build(), registryOf(echo));

        assertTrue(llm.callsIn(Phase.STEP).size() <= 4,
                "parallel steps must share the run's iteration limit, made "
                        + llm.callsIn(Phase.STEP).size() + " step calls");
    }

    @Test
    void parallelSteps_reportTheSumOfTheirTokens() {
        // Planning, two parallel steps and synthesis: four calls of 5 prompt + 5 output tokens.
        // The merge used to overwrite the totals with the last worker's, losing one step.
        PlanPhaseLlmClient llm = new PlanPhaseLlmClient()
                .planReplies(TWO_INDEPENDENT_STEPS)
                .stepReplies("STEP_DONE", "STEP_DONE");

        ExecutionResult result = run(llm, baseConfig(20, 4).build(), registryOf());

        assertTrue(result.isSuccess(), () -> "expected success, got: " + result.failureReasonOpt());
        assertEquals(4, llm.calls().size());
        assertEquals(20, result.promptTokens());
        assertEquals(20, result.outputTokens());
        assertEquals(4, result.iterationsDone());
    }

    // ── tool errors ──────────────────────────────────────────────────────────

    @Test
    void aToolThatThrows_isReportedToTheModel_andTheRunGoesOn() {
        PlanPhaseLlmClient llm = new PlanPhaseLlmClient()
                .planReplies("1. Only")
                .stepCompletions(callTo("explode"), closingDone());

        ExecutionResult result = run(llm, baseConfig(20, null).build(), registryOf());

        assertTrue(result.isSuccess(), () -> "a failing tool must not fail the run: " + result.failureReasonOpt());
        List<PlanPhaseLlmClient.Call> steps = llm.callsIn(Phase.STEP);
        assertEquals(2, steps.size(), "the model gets a second round to react to the error");
        assertTrue(steps.get(1).messages().stream()
                        .anyMatch(message -> message.content() != null
                                && message.content().contains("caller lacks scope 'files:write'")),
                "the error must reach the model in the next round");
    }

    // ── several calls in one turn ────────────────────────────────────────────

    @Test
    void everyCallOfATurn_runs() {
        CountingTool echo = new CountingTool();
        LlmCompletion twoCalls = new LlmCompletion("", 5, 5, "tool_calls",
                "{\"tool_id\":\"echo\",\"arguments\":{}}", "c1",
                List.of(new ToolCallEntry("c1", "echo", "{}"), new ToolCallEntry("c2", "echo", "{}")));
        PlanPhaseLlmClient llm = new PlanPhaseLlmClient()
                .planReplies("1. Only")
                .stepCompletions(twoCalls, closingDone());

        ExecutionResult result = run(llm, baseConfig(20, null).build(), registryOf(echo));

        assertTrue(result.isSuccess(), () -> "expected success, got: " + result.failureReasonOpt());
        assertEquals(2, echo.runs.get(), "both calls of the turn must run, not only the first");
    }

    // ── cost budget ──────────────────────────────────────────────────────────

    @Test
    void planning_isChargedToTheAgentsCostBudget() {
        // 5 + 5 tokens at 1000 EUR per 1k tokens = 10 EUR for the planning call alone, against a
        // budget of 1 EUR: the run must stop right after planning, before any step runs. Planning
        // used to be charged only to the RunBudget, so the run went on to the first step.
        AgentConfig config = baseConfig(20, null)
                .primaryLlm(LlmProfile.builder()
                        .transportId("stub")
                        .costInputPer1kTokens(Money.of("1000.0", "EUR"))
                        .costOutputPer1kTokens(Money.of("1000.0", "EUR"))
                        .costBudget(Budget.limited(Money.of("1.0", "EUR")))
                        .build())
                .build();
        PlanPhaseLlmClient llm = new PlanPhaseLlmClient().planReplies("1. Only");

        ExecutionResult result = run(llm, config, registryOf());

        assertFalse(result.isSuccess());
        assertTrue(llm.callsIn(Phase.STEP).isEmpty(),
                "no step may run once planning alone exceeded the budget");
    }
}
