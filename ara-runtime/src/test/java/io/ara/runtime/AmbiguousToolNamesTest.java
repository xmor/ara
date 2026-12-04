package io.ara.runtime;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.common.AgentId;
import io.ara.core.llm.LlmProfile;
import io.ara.core.mcp.McpClient;
import io.ara.core.mcp.McpTool;
import io.ara.core.mcp.McpToolResult;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool name the agent enabled must have one owner. Two MCP servers exposing the same name, or an
 * MCP server exposing the name of a tool the agent already has, used to resolve silently to one of
 * them; now the session is not built and the error says which sources clash.
 */
class AmbiguousToolNamesTest {

    private static final class IdleMcpClient implements McpClient {
        @Override public CompletableFuture<List<McpTool>> listTools() {
            return CompletableFuture.completedFuture(List.of());
        }
        @Override public CompletableFuture<McpToolResult> callTool(String name, Map<String, Object> args) {
            return CompletableFuture.completedFuture(McpToolResult.success("ok"));
        }
        @Override public void close() { }
    }

    private static final Supplier<McpClient> CONNECTOR = IdleMcpClient::new;

    private static AraTool tool(String id) {
        return new AraTool() {
            @Override public String toolId() { return id; }
            @Override public String description() { return id; }
            @Override public String argumentSchema() { return "{}"; }
            @Override public ToolResult execute(String argumentJson) { return ToolResult.success(id, "done"); }
        };
    }

    private static ToolRegistry registryOf(AraTool... tools) {
        return new ToolRegistry() {
            @Override public List<AraTool> resolveEnabled(List<String> ids) {
                return List.of(tools).stream().filter(tool -> ids.contains(tool.toolId())).toList();
            }
            @Override public Optional<AraTool> findById(String id) {
                return List.of(tools).stream().filter(tool -> tool.toolId().equals(id)).findFirst();
            }
            @Override public ToolResult execute(String id, String json) {
                return findById(id).map(tool -> tool.execute(json))
                        .orElseGet(() -> ToolResult.failure(id, "unknown tool"));
            }
        };
    }

    private static AgentConfig agent(List<String> servers, List<String> enabledTools) {
        return AgentConfig.defaults()
                .agentId(AgentId.of("researcher")).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").maxIterations(3)
                .mcpServerIds(servers).enabledTools(enabledTools)
                .build();
    }

    /** Runs one task, and returns the failure it ended with: a failed response or a thrown exception. */
    private static String failureOf(AraRuntime runtime, AgentConfig config) {
        try {
            AraAgent agent = runtime.createAgent(config);
            AgentResponse response = agent.execute(AgentTask.of("Search."));
            return response.isSuccess() ? null : response.failureReason();
        } catch (RuntimeException e) {
            return e.getMessage();
        } finally {
            runtime.stop();
        }
    }

    @Test
    void twoServersExposingAnEnabledName_stopTheSession() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script().thenFinalAnswer("ok").build())
                .mcpServer("web", CONNECTOR, client -> List.of(tool("search")))
                .mcpServer("docs", CONNECTOR, client -> List.of(tool("search")))
                .build();

        String failure = failureOf(runtime, agent(List.of("web", "docs"), List.of("search")));

        assertTrue(failure != null && failure.contains("'search'") && failure.contains("'web'")
                && failure.contains("'docs'"), () -> "expected the clash to be named, got: " + failure);
    }

    @Test
    void anMcpToolNamedLikeARegistryTool_stopsTheSession() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script().thenFinalAnswer("ok").build())
                .toolRegistry(registryOf(tool("search")))
                .mcpServer("web", CONNECTOR, client -> List.of(tool("search")))
                .build();

        String failure = failureOf(runtime, agent(List.of("web"), List.of("search")));

        assertTrue(failure != null && failure.contains("the agent's tool registry"),
                () -> "expected the clash with the registry to be named, got: " + failure);
    }

    @Test
    void aClashOnANameTheAgentDoesNotUse_isNoProblem() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script().thenFinalAnswer("ok").build())
                .mcpServer("web", CONNECTOR, client -> List.of(tool("search"), tool("fetch")))
                .mcpServer("docs", CONNECTOR, client -> List.of(tool("search")))
                .build();

        String failure = failureOf(runtime, agent(List.of("web", "docs"), List.of("fetch")));

        assertFalse(failure != null, () -> "an unused clash must not stop the agent, got: " + failure);
    }
}
