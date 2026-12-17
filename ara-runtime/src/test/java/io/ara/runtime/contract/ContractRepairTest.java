package io.ara.runtime.contract;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentContract;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentState;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.agent.processor.ProcessingResult;
import io.ara.core.common.AgentId;
import io.ara.core.common.Money;
import io.ara.runtime.agent.ContractEnforcingAgent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@link AgentContract#outputRepairAttempts()} as applied by {@code ContractEnforcer}. */
class ContractRepairTest {

    private static final AgentId ID = AgentId.of("repair-agent");

    private static final String SCHEMA = """
            {"type":"object","required":["total"],"properties":{"total":{"type":"number"}}}""";

    private static AgentContract schemaContract(int repairs) {
        JsonSchemaValidator validator = JsonSchemaValidator.forOutput(SCHEMA);
        return AgentContract.builder()
                .outputSchema(validator)
                .addOutputProcessor(validator)
                .outputRepairAttempts(repairs)
                .build();
    }

    @Test
    void defaultIsZero_andRejectionFailsAtOnce() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":\"ten\"}", "{\"total\":10}");
        AgentContract contract = AgentContract.builder()
                .addOutputProcessor(JsonSchemaValidator.forOutput(SCHEMA))
                .build();
        assertEquals(0, contract.outputRepairAttempts());

        AgentResponse r = new ContractEnforcingAgent(inner, contract).execute(AgentTask.of("sum"));

        assertFalse(r.isSuccess());
        assertTrue(r.failureReason().startsWith("Contract output violation: Schema violations"), r.failureReason());
        assertEquals(1, inner.inputs.size(), "no repair attempt without opting in");
    }

    @Test
    void rejectedAnswer_isRepaired_onTheNextAttempt() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":\"ten\"}", "{\"total\":10}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(2)).execute(AgentTask.of("sum 4 and 6"));

        assertTrue(r.isSuccess(), r.failureReason());
        assertEquals("{\"total\":10}", r.content());
        assertEquals(2, inner.inputs.size());
    }

    @Test
    void repairInput_carriesOriginalRequest_rejectedAnswer_andReason() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":\"ten\"}", "{\"total\":10}");

        new ContractEnforcingAgent(inner, schemaContract(1)).execute(AgentTask.of("sum 4 and 6"));

        String repair = inner.inputs.get(1);
        assertTrue(repair.startsWith("sum 4 and 6"), repair);
        assertTrue(repair.contains("{\"total\":\"ten\"}"), "rejected answer quoted back: " + repair);
        assertTrue(repair.contains("$.total"), "rejection reason with its path: " + repair);
    }

    @Test
    void repairAttempt_reusesTheShapedTaskWithoutTheNativeSchema() {
        ScriptedAgent inner = new ScriptedAgent("{}", "{\"total\":1}");

        new ContractEnforcingAgent(inner, schemaContract(1)).execute(AgentTask.of("x"));

        // The repair turn keeps the shaped task — same id, same input shaping — but drops the
        // native output schema: a response_format that forces the final JSON leaves the model no
        // way to ask for a tool, so a repair that could only re-emit the rejected shape would
        // re-emit it verbatim. The schema still governs the retry through the output chain.
        assertEquals(inner.tasks.get(0).taskId(), inner.tasks.get(1).taskId());
        assertNotNull(inner.tasks.get(0).hints());
        assertTrue(inner.tasks.get(0).hints().hasOutputSchema(), "the first call carries the schema");
        assertFalse(inner.tasks.get(1).hints().hasOutputSchema(),
                "the repair call must be able to answer with a tool call instead of the schema");
        assertNull(inner.tasks.get(0).hints().finalCallOutputJsonSchema());
        assertEquals(inner.tasks.get(0).hints().outputJsonSchema(),
                inner.tasks.get(1).hints().finalCallOutputJsonSchema(),
                "the schema is kept for the repair's last call, the one made without tools");
    }

    @Test
    void attemptsExhausted_failWithTheLastReason() {
        ScriptedAgent inner = new ScriptedAgent("{}", "{\"total\":\"a\"}", "{\"total\":\"b\"}", "{\"total\":3}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(2)).execute(AgentTask.of("x"));

        assertFalse(r.isSuccess());
        assertEquals(3, inner.inputs.size(), "1 attempt + 2 repairs, never a 4th");
        assertTrue(r.failureReason().contains("$.total"), r.failureReason());
        assertTrue(inner.inputs.get(2).contains("{\"total\":\"a\"}"),
                "each repair quotes the answer it is repairing");
    }

    @Test
    void usage_accumulatesAcrossAttempts() {
        ScriptedAgent inner = new ScriptedAgent("{}", "{\"total\":\"a\"}", "{\"total\":1}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(3)).execute(AgentTask.of("x"));

        assertTrue(r.isSuccess());
        assertEquals(3 * ScriptedAgent.ITERATIONS, r.iterationsUsed());
        assertEquals(3 * ScriptedAgent.IN_TOKENS, r.inputTokens());
        assertEquals(3 * ScriptedAgent.OUT_TOKENS, r.outputTokens());
        assertEquals(0, Money.of("0.03", "USD").compareTo(r.estimatedCost()));
    }

    @Test
    void usage_isKept_whenRepairsAreExhausted() {
        ScriptedAgent inner = new ScriptedAgent("{}", "{}");
        AgentContract contract = schemaContract(1);
        AgentResponse r = new ContractEnforcingAgent(inner, contract).execute(AgentTask.of("x"));
        assertFalse(r.isSuccess());
        assertEquals(2 * ScriptedAgent.IN_TOKENS, r.inputTokens());
        assertEquals(2 * ScriptedAgent.OUT_TOKENS, r.outputTokens());
    }

    /**
     * A repair turn answered in plain prose is rejected by the schema validator, which offers no fallback;
     * when an earlier rejection carried one — the MRZ check that writes its failed outcome into the answer —
     * that fallback is kept, so the fields the earlier turn had read well are not lost with the task.
     */
    @Test
    void aProseRepair_keepsTheLastFallbackAnEarlierRejectionCarried() {
        // Turn 1: valid per the schema but rejected by the second processor, which offers a fallback.
        // Repair: prose ("I could not read it") — rejected by the schema validator, no fallback.
        ScriptedAgent inner = new ScriptedAgent("{\"total\":10}",
                "I could not read it, sorry", "I could not read it, sorry", "I could not read it, sorry");
        JsonSchemaValidator schema = JsonSchemaValidator.forOutput(SCHEMA);
        OutputProcessor withFallback = payload -> ProcessingResult.rejectOrKeep(
                "not the real check", payload.replace("\"total\":10", "\"total\":10,\"checked\":false"));
        AgentContract contract = AgentContract.builder()
                .outputSchema(schema)
                .addOutputProcessor(schema)          // index 0: rejects prose with no fallback
                .addOutputProcessor(withFallback)    // index 1: rejects the first answer, offers a fallback
                .outputRepairAttempts(3)
                .build();

        AgentResponse r = new ContractEnforcingAgent(inner, contract).execute(AgentTask.of("sum"));

        assertTrue(r.isSuccess(),
                "the fallback is kept as the answer, the same as the MRZ check's own fallback");
        assertEquals("{\"total\":10,\"checked\":false}", r.content(),
                "the fallback the first rejection carried is what survives");
    }

    @Test
    void aRepairThatRepeatsTheRejectedAnswer_stopsTheLoop() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":\"ten\"}", " {\"total\":\"ten\"}\n", "{\"total\":10}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(5)).execute(AgentTask.of("x"));

        assertFalse(r.isSuccess());
        assertEquals(2, inner.inputs.size(), "the repeat is the last attempt, not one of five");
        assertTrue(r.failureReason().contains("$.total"), "still the validator's reason: " + r.failureReason());
        assertTrue(r.failureReason().contains("returned the same answer"), r.failureReason());
        assertEquals(2 * ScriptedAgent.IN_TOKENS, r.inputTokens(), "both attempts are billed");
        assertEquals(AgentState.FAILED, r.finalState());
    }

    @Test
    void aRepairThatChangesTheAnswer_getsTheAttemptsLeft() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":\"ten\"}", "{\"total\":\"10\"}", "{\"total\":10}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(5)).execute(AgentTask.of("x"));

        assertTrue(r.isSuccess(), r.failureReason());
        assertEquals(3, inner.inputs.size());
    }

    @Test
    void innerFailureDuringRepair_isReturned_notRepairedAgain() {
        ScriptedAgent inner = new ScriptedAgent("{}", ScriptedAgent.FAIL, "{\"total\":1}");

        AgentResponse r = new ContractEnforcingAgent(inner, schemaContract(3)).execute(AgentTask.of("x"));

        assertFalse(r.isSuccess());
        assertEquals("boom", r.failureReason());
        assertEquals(2, inner.inputs.size());
        assertEquals(ScriptedAgent.IN_TOKENS, r.inputTokens(), "the first attempt's usage is kept");
    }

    @Test
    void inputRejection_isNeverRepaired() {
        ScriptedAgent inner = new ScriptedAgent("{\"total\":1}");
        AgentContract contract = AgentContract.builder()
                .addInputProcessor(in -> ProcessingResult.reject("no"))
                .outputRepairAttempts(3)
                .build();

        AgentResponse r = new ContractEnforcingAgent(inner, contract).execute(AgentTask.of("x"));

        assertFalse(r.isSuccess());
        assertTrue(inner.inputs.isEmpty());
    }

    @Test
    void repairedAnswer_stillGoesThroughTransformingProcessors() {
        ScriptedAgent inner = new ScriptedAgent("```json\n{}\n```", "```json\n{\"total\":2}\n```");
        JsonSchemaValidator validator = JsonSchemaValidator.forOutput(SCHEMA);
        AgentContract contract = AgentContract.builder()
                .addOutputProcessor(MarkdownFenceStripper.instance())
                .addOutputProcessor(validator)
                .outputRepairAttempts(1)
                .build();

        AgentResponse r = new ContractEnforcingAgent(inner, contract).execute(AgentTask.of("x"));

        assertTrue(r.isSuccess(), r.failureReason());
        assertEquals("{\"total\":2}", r.content().strip());
    }

    @Test
    void longRejectedAnswer_isTruncatedInTheRepairInput() {
        String huge = "{\"total\":\"" + "x".repeat(10_000) + "\"}";
        ScriptedAgent inner = new ScriptedAgent(huge, "{\"total\":1}");

        new ContractEnforcingAgent(inner, schemaContract(1)).execute(AgentTask.of("x"));

        assertTrue(inner.inputs.get(1).length() < 6_000, "length " + inner.inputs.get(1).length());
        assertTrue(inner.inputs.get(1).contains("[… truncated]"));
    }

    @Test
    void negativeAttempts_areRejected() {
        assertThrows(IllegalArgumentException.class, () -> AgentContract.builder().outputRepairAttempts(-1));
        assertThrows(IllegalArgumentException.class,
                () -> new AgentContract(List.of(), List.of(), List.of(), List.of(), null, null, -1));
    }

    // ── Stub ──────────────────────────────────────────────────────────────────

    /** Answers from a script, one entry per execute(); {@link #FAIL} answers with a failure. */
    // ── A rejection with a fallback ──────────────────────────────────────────────────────────────────

    /** Rejects every answer that does not say "good"; when no repair fixes it, keeps it marked as unverified. */
    private static final io.ara.core.agent.processor.OutputProcessor STRICT_WITH_FALLBACK = answer ->
            answer.contains("good") ? ProcessingResult.pass(answer)
                    : ProcessingResult.rejectOrKeep("not good: look again", answer + " [unverified]");

    /** Appends a mark, so a test sees that the rest of the chain ran on what it was given. */
    private static final io.ara.core.agent.processor.OutputProcessor MARK = answer -> ProcessingResult.pass(answer + " [marked]");

    private static AgentContract fallbackContract(int repairs, io.ara.core.agent.processor.OutputProcessor after) {
        return AgentContract.builder().addOutputProcessor(STRICT_WITH_FALLBACK).addOutputProcessor(after)
                .outputRepairAttempts(repairs).build();
    }

    @Test
    void whenTheRepairsAreSpent_aRejectionWithAFallback_keepsItThroughTheRestOfTheChain() {
        ScriptedAgent inner = new ScriptedAgent("bad 1", "bad 2", "bad 3");

        AgentResponse r = new ContractEnforcingAgent(inner, fallbackContract(2, MARK)).execute(AgentTask.of("x"));

        assertTrue(r.isSuccess(), r.failureReason());
        assertEquals("bad 3 [unverified] [marked]", r.content(), "the last attempt's fallback, then the processors after");
        assertEquals(3, inner.inputs.size(), "every repair was tried first");
    }

    @Test
    void whenARepairRepeatsItself_theFallbackIsKept_withoutFurtherAttempts() {
        ScriptedAgent inner = new ScriptedAgent("bad", "bad", "good");

        AgentResponse r = new ContractEnforcingAgent(inner, fallbackContract(5, MARK)).execute(AgentTask.of("x"));

        assertTrue(r.isSuccess(), r.failureReason());
        assertEquals("bad [unverified] [marked]", r.content());
        assertEquals(2, inner.inputs.size());
    }

    @Test
    void aRepairThatSucceeds_isPreferredToTheFallback() {
        ScriptedAgent inner = new ScriptedAgent("bad", "good");

        AgentResponse r = new ContractEnforcingAgent(inner, fallbackContract(2, MARK)).execute(AgentTask.of("x"));

        assertEquals("good [marked]", r.content());
    }

    @Test
    void withoutRepairs_theFallbackIsKeptAtOnce() {
        ScriptedAgent inner = new ScriptedAgent("bad");

        AgentResponse r = new ContractEnforcingAgent(inner, fallbackContract(0, MARK)).execute(AgentTask.of("x"));

        assertEquals("bad [unverified] [marked]", r.content());
    }

    @Test
    void aFallbackThatALaterProcessorRejects_endsAsAViolation() {
        ScriptedAgent inner = new ScriptedAgent("bad", "bad 2");
        io.ara.core.agent.processor.OutputProcessor refusesUnverified = answer -> answer.contains("unverified")
                ? ProcessingResult.reject("unverified answers are not accepted here") : ProcessingResult.pass(answer);

        AgentResponse r = new ContractEnforcingAgent(inner, fallbackContract(1, refusesUnverified)).execute(AgentTask.of("x"));

        assertFalse(r.isSuccess());
        assertEquals("", r.content());
        assertTrue(r.failureReason().contains("unverified answers are not accepted here"), r.failureReason());
    }

    private static final class ScriptedAgent implements AraAgent {
        static final String FAIL       = "<<fail>>";
        static final int    ITERATIONS = 2;
        static final int    IN_TOKENS  = 100;
        static final int    OUT_TOKENS = 20;

        final Deque<String>   script;
        final List<String>    inputs = new ArrayList<>();
        final List<AgentTask> tasks  = new ArrayList<>();

        ScriptedAgent(String... answers) { this.script = new ArrayDeque<>(List.of(answers)); }

        @Override public AgentId agentId() { return ID; }
        @Override public AgentConfig config() { return null; }
        @Override public AgentState currentState() { return AgentState.IDLE; }
        @Override public void terminate() {}

        @Override
        public AgentResponse execute(AgentTask task) {
            inputs.add(task.input());
            tasks.add(task);
            String answer = script.removeFirst();
            if (FAIL.equals(answer)) {
                return AgentResponse.failure(task.taskId(), ID, "boom", Duration.ofMillis(1));
            }
            return AgentResponse.success(task.taskId(), ID, answer, ITERATIONS, IN_TOKENS, OUT_TOKENS,
                    Money.of("0.01", "USD"), Duration.ofMillis(1), List.of());
        }
    }
}
