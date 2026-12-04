package io.ara.runtime.hitl;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.auth.AuthorizationException;
import io.ara.core.auth.ScopeSet;
import io.ara.core.common.AgentId;
import io.ara.core.hitl.ApprovalDecision;
import io.ara.core.hitl.ApprovalGate;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.Reversibility;
import io.ara.core.tool.SideEffects;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.core.tool.ToolSpec;
import io.ara.runtime.AraRuntime;
import io.ara.runtime.agent.AgentInstance;
import io.ara.runtime.auth.ScopeVerifier;
import io.ara.runtime.interceptor.AgentInterceptorChain;
import io.ara.runtime.strategy.ExecutionPlanner;
import io.ara.runtime.strategy.ReactStrategy;
import io.ara.runtime.stubs.InMemoryMemoryManager;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An action that requires a human never runs without one. An agent whose settings ask for
 * approval is refused when the runtime has no gate; a tool that declares itself irreversible is
 * refused at each call; an agent can list the tools that need approval; and the arguments a
 * reviewer corrects are the ones that run.
 */
class ApprovalWithoutGateTest {

    /** A tool that keeps the arguments of each run. */
    private static final class RecordingTool implements AraTool {
        final List<String> runs = new CopyOnWriteArrayList<>();
        private final String id;

        RecordingTool(String id) {
            this.id = id;
        }

        @Override public String toolId() { return id; }
        @Override public String description() { return id; }
        @Override public String argumentSchema() { return "{}"; }
        @Override public ToolResult execute(String argumentJson) {
            runs.add(argumentJson);
            return ToolResult.success(id, id + " done");
        }
    }

    /** Holds the tools; {@code irreversible} ones declare themselves irreversible and high-impact. */
    private static ToolRegistry registryOf(List<String> irreversible, AraTool... tools) {
        return new ToolRegistry() {
            @Override public List<AraTool> resolveEnabled(List<String> ids) {
                return List.of(tools).stream().filter(tool -> ids.contains(tool.toolId())).toList();
            }
            @Override public Optional<AraTool> findById(String id) {
                return List.of(tools).stream().filter(tool -> tool.toolId().equals(id)).findFirst();
            }
            @Override public Optional<ToolSpec> specFor(String id) {
                return irreversible.contains(id)
                        ? Optional.of(ToolSpec.builtin(id, SideEffects.EXTERNAL_WRITE,
                                new Reversibility.IrreversibleHighImpact()))
                        : Optional.empty();
            }
            @Override public ToolResult execute(String id, String json) {
                return findById(id).map(tool -> tool.execute(json))
                        .orElseGet(() -> ToolResult.failure(id, "unknown tool"));
            }
        };
    }

    /** Answers every request with the same decision, and keeps the requests. */
    private static final class FixedGate implements ApprovalGate {
        final List<ApprovalRequest> requests = new CopyOnWriteArrayList<>();
        private final ApprovalDecision decision;

        FixedGate(ApprovalDecision decision) {
            this.decision = decision;
        }

        @Override public CompletableFuture<ApprovalDecision> requestApproval(ApprovalRequest request) {
            requests.add(request);
            return CompletableFuture.completedFuture(decision);
        }
        @Override public void submit(String requestId, ApprovalDecision decision) { }
        @Override public List<ApprovalRequest> getPendingRequests() { return List.of(); }
    }

    /** Wraps a scripted client and keeps every request it receives. */
    private static final class Recording implements LlmClient {
        final List<List<LlmMessage>> requests = new CopyOnWriteArrayList<>();
        private final LlmClient delegate;

        Recording(LlmClient delegate) {
            this.delegate = delegate;
        }

        @Override public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            requests.add(List.copyOf(messages));
            return delegate.complete(messages, context);
        }
        @Override public String providerId() { return "recording"; }

        boolean anyRequestContains(String fragment) {
            return requests.stream().flatMap(List::stream)
                    .anyMatch(message -> message.content() != null && message.content().contains(fragment));
        }
    }

    private static AgentConfig.Builder agent(String... tools) {
        return AgentConfig.defaults()
                .agentId(AgentId.of("ops")).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").maxIterations(5).enabledTools(List.of(tools));
    }

    private static AraRuntime runtime(LlmClient llm, ToolRegistry tools, ApprovalGate gate) {
        AraRuntime.Builder builder = AraRuntime.builder().llmClient(llm).toolRegistry(tools);
        if (gate != null) {
            builder.approvalGate(gate);
        }
        return builder.build();
    }

    // ── settings that ask for approval, without a gate ───────────────────────

    @Test
    void humanApprovalRequired_withoutAGate_refusesTheAgent() {
        AraRuntime runtime = runtime(ScriptedLlmClient.script().build(), registryOf(List.of()), null);
        try {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> runtime.createAgent(agent().humanApprovalRequired(true).build()));
            assertTrue(refused.getMessage().contains("humanApprovalRequired"), refused.getMessage());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void approvalRequiredTools_withoutAGate_refusesTheAgent() {
        RecordingTool deleteRepo = new RecordingTool("delete_repo");
        AraRuntime runtime = runtime(ScriptedLlmClient.script().build(), registryOf(List.of(), deleteRepo), null);
        try {
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> runtime.createAgent(
                    agent("delete_repo").approvalRequiredTools(List.of("delete_repo")).build()));
            assertTrue(refused.getMessage().contains("delete_repo"), refused.getMessage());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void requiresApproval_withoutAGate_refusesTheAgent() {
        AraRuntime runtime = runtime(ScriptedLlmClient.script().build(), registryOf(List.of()), null);
        try {
            assertThrows(IllegalStateException.class,
                    () -> runtime.createAgent(agent().requiresApproval(true).build()));
        } finally {
            runtime.stop();
        }
    }

    @Test
    void anAgentBuiltByHand_askingForApproval_isRefused() {
        @SuppressWarnings("deprecation")
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new AgentInstance(
                agent().humanApprovalRequired(true).build(), ScriptedLlmClient.script().build(),
                sessionId -> new InMemoryMemoryManager(), registryOf(List.of()),
                ExecutionPlanner.builder().register(new ReactStrategy()).build(), AgentInterceptorChain.empty()));
        assertTrue(refused.getMessage().contains("AraRuntime"), refused.getMessage());
    }

    @Test
    @SuppressWarnings("deprecation")
    void delegatingToAnAgentThatRequiresApproval_withoutAGate_isRefused() {
        AraAgent target = new AgentInstance(agent().requiresApproval(true).build(),
                ScriptedLlmClient.script().build(), sessionId -> new InMemoryMemoryManager(), registryOf(List.of()),
                ExecutionPlanner.builder().register(new ReactStrategy()).build(), AgentInterceptorChain.empty());

        AuthorizationException refused = assertThrows(AuthorizationException.class,
                () -> ScopeVerifier.checkApproved(target, null, "caller", ScopeSet.EMPTY));
        assertEquals(AuthorizationException.Reason.APPROVAL_REQUIRED, refused.reason());
    }

    // ── a tool that declares itself irreversible, without a gate ─────────────

    @Test
    void anIrreversibleTool_withoutAGate_isRefusedAtEachCall_andNeverRuns() {
        RecordingTool wipe = new RecordingTool("wipe_disk");
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("wipe_disk", "{}")
                .thenFinalAnswer("I could not wipe the disk.")
                .build());
        AraRuntime runtime = runtime(llm, registryOf(List.of("wipe_disk"), wipe), null);
        try {
            runtime.createAgent(agent("wipe_disk").build()).execute(AgentTask.of("Wipe the disk."));

            assertEquals(List.of(), wipe.runs, "an irreversible action must not run without a human");
            assertTrue(llm.anyRequestContains("requires human approval"), "the model must read why");
        } finally {
            runtime.stop();
        }
    }

    // ── tools the agent lists as needing approval ────────────────────────────

    @Test
    void aListedTool_isPutToAHuman_andAnUnlistedOneIsNot() {
        RecordingTool deleteRepo = new RecordingTool("delete_repo");
        RecordingTool listRepos = new RecordingTool("list_repos");
        FixedGate gate = new FixedGate(new ApprovalDecision.Rejected("no"));
        LlmClient llm = ScriptedLlmClient.script()
                .thenToolCall("list_repos", "{}")
                .thenToolCall("delete_repo", "{}")
                .thenFinalAnswer("Listed, not deleted.")
                .build();
        AraRuntime runtime = runtime(llm, registryOf(List.of(), deleteRepo, listRepos), gate);
        try {
            runtime.createAgent(agent("delete_repo", "list_repos")
                    .approvalRequiredTools(List.of("delete_repo")).build()).execute(AgentTask.of("Clean up."));

            assertEquals(1, listRepos.runs.size(), "an unlisted tool runs without asking");
            assertEquals(1, gate.requests.size());
            assertEquals("delete_repo", gate.requests.get(0).action());
            assertEquals(List.of(), deleteRepo.runs, "the rejected call must not run");
        } finally {
            runtime.stop();
        }
    }

    @Test
    void approvalRequiredTools_mustBeEnabled() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> agent("list_repos").approvalRequiredTools(List.of("delete_repo")).build());
        assertTrue(refused.getMessage().contains("delete_repo"), refused.getMessage());
    }

    // ── the reviewer's corrected arguments ───────────────────────────────────

    @Test
    void argumentsCorrectedAsAMap_areTheOnesThatRun() {
        // A payload that was not a String used to be ignored, and the original arguments ran.
        RecordingTool deleteRepo = new RecordingTool("delete_repo");
        FixedGate gate = new FixedGate(new ApprovalDecision.Modified(Map.of("name", "old-sandbox")));
        LlmClient llm = ScriptedLlmClient.script()
                .thenToolCall("delete_repo", "{\"name\":\"production\"}")
                .thenFinalAnswer("Deleted.")
                .build();
        AraRuntime runtime = runtime(llm, registryOf(List.of(), deleteRepo), gate);
        try {
            runtime.createAgent(agent("delete_repo").approvalRequiredTools(List.of("delete_repo")).build())
                    .execute(AgentTask.of("Delete the old repository."));

            assertEquals(List.of("{\"name\":\"old-sandbox\"}"), deleteRepo.runs);
        } finally {
            runtime.stop();
        }
    }
}
