package io.ara.runtime;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.common.AgentId;
import io.ara.core.hitl.ApprovalDecision;
import io.ara.core.hitl.ApprovalGate;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.llm.LlmProfile;
import io.ara.core.mcp.McpClient;
import io.ara.core.mcp.McpTool;
import io.ara.core.mcp.McpToolResult;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The tools of an agent's MCP servers pass the same policies as every other tool. They used to
 * be added by the session wiring on top of the runtime's policy chain, so a call to one ran with
 * no approval, no scope check and no span, even for an agent that required human approval for
 * every action.
 */
class McpToolsPassThePoliciesTest {

    /** An MCP connection that is never really called: the tool below stands for its adapter. */
    private static final class IdleMcpClient implements McpClient {
        @Override public CompletableFuture<List<McpTool>> listTools() {
            return CompletableFuture.completedFuture(List.of());
        }
        @Override public CompletableFuture<McpToolResult> callTool(String name, Map<String, Object> args) {
            return CompletableFuture.completedFuture(McpToolResult.success("ok"));
        }
        @Override public void close() { }
    }

    /** The tool the MCP server exposes. */
    private static final class DeleteRepo implements AraTool {
        final AtomicInteger runs = new AtomicInteger();

        @Override public String toolId() { return "delete_repo"; }
        @Override public String description() { return "deletes a repository"; }
        @Override public String argumentSchema() { return "{}"; }
        @Override public ToolResult execute(String argumentJson) {
            runs.incrementAndGet();
            return ToolResult.success(toolId(), "deleted");
        }
    }

    /** Refuses every request, and keeps them. */
    private static final class RefusingGate implements ApprovalGate {
        final List<ApprovalRequest> requests = new CopyOnWriteArrayList<>();

        @Override public CompletableFuture<ApprovalDecision> requestApproval(ApprovalRequest request) {
            requests.add(request);
            return CompletableFuture.completedFuture(new ApprovalDecision.Rejected("not today"));
        }
        @Override public void submit(String requestId, ApprovalDecision decision) { }
        @Override public List<ApprovalRequest> getPendingRequests() { return List.of(); }
    }

    private static AraRuntime runtimeWith(DeleteRepo tool, ApprovalGate gate, String... script) {
        ScriptedLlmClient.Builder llm = ScriptedLlmClient.script().thenToolCall(script[0], "{}");
        for (int i = 1; i < script.length; i++) {
            llm.thenFinalAnswer(script[i]);
        }
        AraRuntime.Builder builder = AraRuntime.builder()
                .llmClient(llm.build())
                .mcpServer("github", IdleMcpClient::new, client -> List.of(tool));
        if (gate != null) {
            builder.approvalGate(gate);
        }
        return builder.build();
    }

    private static AgentConfig agent(boolean humanApprovalRequired) {
        return AgentConfig.defaults()
                .agentId(AgentId.of("ops")).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").maxIterations(5)
                .mcpServerIds(List.of("github")).enabledTools(List.of("delete_repo"))
                .humanApprovalRequired(humanApprovalRequired)
                .build();
    }

    @Test
    void anMcpTool_isGatedLikeAnyOtherTool() {
        DeleteRepo deleteRepo = new DeleteRepo();
        RefusingGate gate = new RefusingGate();
        AraRuntime runtime = runtimeWith(deleteRepo, gate, "delete_repo", "Not deleted.");
        try {
            AraAgent agent = runtime.createAgent(agent(true));

            agent.execute(AgentTask.of("Delete the old repository."));

            assertEquals(1, gate.requests.size(), "the call must have been put to a human");
            assertEquals(0, deleteRepo.runs.get(), "a rejected call must not run");
        } finally {
            runtime.stop();
        }
    }

    @Test
    void anEnabledMcpTool_runs() {
        DeleteRepo deleteRepo = new DeleteRepo();
        AraRuntime runtime = runtimeWith(deleteRepo, null, "delete_repo", "Deleted.");
        try {
            AraAgent agent = runtime.createAgent(agent(false));

            agent.execute(AgentTask.of("Delete the old repository."));

            assertEquals(1, deleteRepo.runs.get());
        } finally {
            runtime.stop();
        }
    }
}
