package io.ara.runtime.agent;

import io.ara.core.agent.AgentConfig;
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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Each agent's tools see the folder that agent works in, and only that one. */
class AgentWorkingFolderTest {

    /** A tool that records the folder its task carries. */
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final AraTool probe = new AraTool() {
        @Override public String toolId() { return "probe"; }
        @Override public String description() { return "records the working folder"; }
        @Override public String argumentSchema() { return "{\"type\":\"object\"}"; }
        @Override public ToolResult execute(String arguments) { return ToolResult.success("probe", "no task"); }
        @Override public ToolResult execute(String arguments, AgentTask task) {
            seen.add(task.runContext().workingFolder().orElse("(none)"));
            return ToolResult.success("probe", "ok");
        }
    };
    private final ToolRegistry registry = new ToolRegistry() {
        @Override public List<AraTool> resolveEnabled(List<String> ids) { return ids.contains("probe") ? List.of(probe) : List.of(); }
        @Override public List<AraTool> all() { return List.of(probe); }
        @Override public Optional<AraTool> findById(String id) { return id.equals("probe") ? Optional.of(probe) : Optional.empty(); }
        @Override public ToolResult execute(String id, String args) { return probe.execute(args); }
        @Override public ToolResult execute(String id, String args, AgentTask task) { return probe.execute(args, task); }
    };

    private AgentConfig agent(String id, String folder) {
        AgentConfig.Builder b = AgentConfig.defaults().agentId(AgentId.of(id)).agentType("t")
                .primaryLlm(LlmProfile.of(id)).plannerStrategy("react").enabledTools(List.of("probe")).maxIterations(5);
        return (folder == null ? b : b.workingFolder(folder)).build();
    }

    @Test
    void everyAgentsToolsSeeThatAgentsFolder() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient("a", ScriptedLlmClient.script().thenToolCall("probe", "{}").thenFinalAnswer("fatto").build())
                .llmClient("b", ScriptedLlmClient.script().thenToolCall("probe", "{}").thenFinalAnswer("fatto").build())
                .llmClient("c", ScriptedLlmClient.script().thenToolCall("probe", "{}").thenFinalAnswer("fatto").build())
                .toolRegistry(registry).build();
        try {
            AraAgent a = runtime.createAgent(agent("a", "/work/one"));
            AraAgent b = runtime.createAgent(agent("b", "/work/two"));
            AraAgent c = runtime.createAgent(agent("c", null));

            assertTrue(a.execute(AgentTask.of("go")).isSuccess());
            assertTrue(b.execute(AgentTask.of("go")).isSuccess());
            assertTrue(c.execute(AgentTask.of("go")).isSuccess());

            assertEquals(List.of("/work/one", "/work/two", "(none)"), seen);
        } finally {
            runtime.stop();
        }
    }

    @Test
    void aTaskThatArrivesWithAnotherFolder_isNotTrustedWhenTheAgentHasNone() {
        AraRuntime runtime = AraRuntime.builder()
                .llmClient("c", ScriptedLlmClient.script().thenToolCall("probe", "{}").thenFinalAnswer("fatto").build())
                .toolRegistry(registry).build();
        try {
            AraAgent c = runtime.createAgent(agent("c", null));
            AgentTask inherited = AgentTask.of("go").withRunContext(
                    AgentTask.of("x").runContext().withOpaque(io.ara.core.agent.RunContext.WORKING_FOLDER_KEY, "/caller/folder"));

            assertTrue(c.execute(inherited).isSuccess());

            assertEquals(List.of("(none)"), seen, "the caller's folder does not leak into an agent that has none");
        } finally {
            runtime.stop();
        }
    }
}
