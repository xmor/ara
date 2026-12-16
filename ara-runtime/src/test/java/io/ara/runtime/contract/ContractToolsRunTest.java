package io.ara.runtime.contract;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentContract;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.common.AgentId;
import io.ara.core.llm.LlmProfile;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.AraRuntime;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A tool an agent's contract brings is one the agent can call, through the whole runtime, without
 * listing it in {@code enabledTools} — and only that agent: another agent naming it is refused.
 */
class ContractToolsRunTest {

    /** A tool that counts its runs. */
    private static final class CountingTool implements AraTool {
        final AtomicInteger runs = new AtomicInteger();
        private final String id;

        CountingTool(String id) {
            this.id = id;
        }

        @Override public String toolId() { return id; }
        @Override public String description() { return "the " + id + " tool"; }
        @Override public String argumentSchema() { return "{}"; }
        @Override public ToolResult execute(String argumentJson) {
            runs.incrementAndGet();
            return ToolResult.success(id, id + " done");
        }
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

    private static AgentConfig agent(String id) {
        return AgentConfig.defaults()
                .agentId(AgentId.of(id)).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").enabledTools(List.of()).maxIterations(5)
                .build();
    }

    @Test
    void theAgentWhoseContractBringsTheTool_runsIt() {
        CountingTool loadSkill = new CountingTool("use_skill");
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script()
                        .thenToolCall("use_skill", "{\"name\":\"docx\"}")
                        .thenFinalAnswer("Loaded.")
                        .build())
                .toolRegistry(registryOf())
                .build();
        try {
            AraAgent agent = runtime.createAgent(agent("writer"), AgentContract.builder().addTool(loadSkill).build());

            AgentResponse response = agent.execute(AgentTask.of("Edit the letter."));

            assertTrue(response.isSuccess(), () -> String.valueOf(response.failureReason()));
            assertEquals(1, loadSkill.runs.get());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void anotherAgent_cannotRunIt() {
        CountingTool loadSkill = new CountingTool("use_skill");
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script()
                        .thenToolCall("use_skill", "{\"name\":\"docx\"}")
                        .thenFinalAnswer("Could not.")
                        .build())
                .toolRegistry(registryOf())
                .build();
        try {
            runtime.createAgent(agent("writer"), AgentContract.builder().addTool(loadSkill).build());
            AraAgent other = runtime.createAgent(agent("other"));

            other.execute(AgentTask.of("Edit the letter."));

            assertEquals(0, loadSkill.runs.get(), "the tool belongs to the writer's contract only");
        } finally {
            runtime.stop();
        }
    }

    @Test
    void aContractTool_namedLikeARuntimeTool_failsWhenTheAgentIsCreated() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient(ScriptedLlmClient.script().thenFinalAnswer("x").build())
                .toolRegistry(registryOf(new CountingTool("search")))
                .build();
        try {
            AgentContract contract = AgentContract.builder().addTool(new CountingTool("search")).build();

            assertThrows(IllegalArgumentException.class, () -> runtime.createAgent(agent("writer"), contract));
        } finally {
            runtime.stop();
        }
    }
}
