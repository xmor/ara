package io.ara.runtime.strategy;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentTask;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmExecutionHints;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.memory.MemoryManager;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.stubs.InMemoryMemoryManager;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which calls of a ReAct run carry the native output schema. A repair turn reserves the schema
 * for its last call, the one made without tools; every other combination must send what it sent
 * before that existed.
 */
class FinalCallSchemaTest {

    private static final String SCHEMA = """
            {"type":"object","required":["total"],"properties":{"total":{"type":"number"}}}""";

    private static final LlmExecutionHints FIRST_TURN = LlmExecutionHints.forSchema(SCHEMA);
    private static final LlmExecutionHints REPAIR_TURN = FIRST_TURN.withOutputSchemaOnFinalCallOnly();

    @Test
    void nativeRepair_thatUsesToolsToTheEnd_getsTheSchemaOnTheLastCallOnly() {
        assertEquals(List.of("tools", "tools", "schema"), run(true, REPAIR_TURN, 2));
    }

    @Test
    void nativeRepair_thatAnswersBeforeTheLastCall_neverGetsTheSchema() {
        assertEquals(List.of("tools", "tools"), run(true, REPAIR_TURN, 1));
    }

    @Test
    void nativeFirstTurn_hasTheSchemaOnEveryCall_asBefore() {
        assertEquals(List.of("tools+schema", "tools+schema", "schema"), run(true, FIRST_TURN, 2));
    }

    @Test
    void nativeFirstTurn_acceptedAtOnce_isOneCallWithTheSchema() {
        assertEquals(List.of("tools+schema"), run(true, FIRST_TURN, 0));
    }

    @Test
    void promptRouteRepair_isUntouched() {
        assertEquals(List.of("tools", "tools", "bare"), run(false, REPAIR_TURN, 2));
    }

    @Test
    void agentWithoutASchema_isUntouched() {
        assertEquals(List.of("tools", "tools", "bare"), run(true, null, 2));
    }

    @Test
    void otherHintsSurviveTheMove() {
        LlmExecutionHints moved = FIRST_TURN.withSeed(7).withOutputSchemaOnFinalCallOnly();
        assertEquals(7, moved.seed());
        assertEquals(SCHEMA, moved.withTemperature(0.5).withStopSequences(List.of("x"))
                .withProvider("p").finalCallOutputJsonSchema());
    }

    @Test
    void theLastCallIsHeldToTheSchemaAsTheFirstWouldHaveBeen_nameAndStrictnessIncluded() {
        LlmExecutionHints strict = LlmExecutionHints.forSchema(SCHEMA, "invoice", true);

        Run first = execute(true, strict, 2);
        Run repair = execute(true, strict.withOutputSchemaOnFinalCallOnly(), 2);

        LlmCallContext last = repair.contexts().get(repair.contexts().size() - 1);
        assertEquals("invoice", last.outputSchemaName());
        assertEquals(true, last.strictSchema());
        LlmCallContext firstTurnLast = first.contexts().get(first.contexts().size() - 1);
        assertEquals(firstTurnLast.outputSchemaName(), last.outputSchemaName());
        assertEquals(firstTurnLast.strictSchema(), last.strictSchema());
    }

    @Test
    void aFinalCallSchemaWithoutANameIsCalledOutput_andIsNotStrict() {
        Run run = execute(true, LlmExecutionHints.forSchema(SCHEMA).withOutputSchemaOnFinalCallOnly(), 1);

        LlmCallContext last = run.contexts().get(run.contexts().size() - 1);
        assertEquals("output", last.outputSchemaName());
        assertEquals(false, last.strictSchema());
    }

    /**
     * Runs ReAct with a model that calls a tool {@code toolTurns} times and then answers, and
     * describes what each request carried.
     */
    private static List<String> run(boolean nativeSchema, LlmExecutionHints hints, int toolTurns) {
        return execute(nativeSchema, hints, toolTurns).calls();
    }

    private record Run(List<String> calls, List<LlmCallContext> contexts) { }

    private static Run execute(boolean nativeSchema, LlmExecutionHints hints, int toolTurns) {
        List<String> calls = new ArrayList<>();
        List<LlmCallContext> contexts = new ArrayList<>();
        LlmClient llm = new LlmClient() {
            @Override
            public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
                String tools = context.resolvedTools().isEmpty() ? "" : "tools";
                String schema = context.hasOutputSchema() ? "schema" : "";
                String both = tools.isEmpty() || schema.isEmpty() ? tools + schema : tools + "+" + schema;
                calls.add(both.isEmpty() ? "bare" : both);
                contexts.add(context);
                return calls.size() <= toolTurns
                        ? new LlmCompletion("{\"tool_id\":\"look\",\"arguments\":{}}", 5, 5, "tool_calls", null)
                        : new LlmCompletion("{\"total\":1}", 5, 5, "stop", null);
            }
            @Override public String providerId() { return "recording-stub"; }
        };
        AgentConfig config = AgentConfig.defaults()
                .primaryLlm(LlmProfile.of("stub").toBuilder().nativeJsonSchema(nativeSchema).build())
                .maxIterations(4)
                .enabledTools(List.of("look"))
                .build();
        AgentTask task = AgentTask.of("sum");
        if (hints != null) {
            task = task.withHints(hints);
        }
        MemoryManager memory = new InMemoryMemoryManager();
        memory.appendToWorkingMemory("user", "sum");
        new ReactStrategy().execute(task, llm, memory, registry(), config);
        return new Run(calls, contexts);
    }

    private static ToolRegistry registry() {
        AraTool look = new AraTool() {
            @Override public String toolId() { return "look"; }
            @Override public String description() { return "looks"; }
            @Override public String argumentSchema() { return "{}"; }
            @Override public ToolResult execute(String argumentJson) { return ToolResult.success("look", "seen"); }
        };
        return new ToolRegistry() {
            @Override public List<AraTool> resolveEnabled(List<String> ids) { return List.of(look); }
            @Override public Optional<AraTool> findById(String id) { return Optional.of(look); }
            @Override public ToolResult execute(String toolId, String argumentJson) { return look.execute(argumentJson); }
        };
    }
}
