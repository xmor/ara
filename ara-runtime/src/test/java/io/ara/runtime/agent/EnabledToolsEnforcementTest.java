package io.ara.runtime.agent;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.common.AgentId;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.AraRuntime;
import io.ara.runtime.interceptor.AgentInterceptorChain;
import io.ara.runtime.strategy.ExecutionPlanner;
import io.ara.runtime.strategy.ReactStrategy;
import io.ara.runtime.stubs.InMemoryMemoryManager;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An agent runs only the tools it was given: a call to any other tool — one registered for
 * another agent, or the delegation tool when the agent did not enable delegation — is refused
 * before it runs, and the model reads why. Covered through the runtime and for an agent built by
 * hand, which has no runtime around it but still has its own {@code enabledTools}.
 */
class EnabledToolsEnforcementTest {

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

    /** A registry holding every tool of the deployment, resolving only the ids it is asked for. */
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

    private static AgentConfig agent(String id, List<String> enabledTools) {
        return AgentConfig.defaults()
                .agentId(AgentId.of(id)).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").enabledTools(enabledTools).maxIterations(5)
                .build();
    }

    @Test
    void aRegisteredToolTheAgentWasNotGiven_isRefusedAndNeverRuns() {
        CountingTool lights = new CountingTool("lights");
        CountingTool door = new CountingTool("door");
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("door", "{}")
                .thenFinalAnswer("I cannot open the door.")
                .build());
        AraRuntime runtime = AraRuntime.builder().llmClient(llm).toolRegistry(registryOf(lights, door)).build();
        try {
            AraAgent agent = runtime.createAgent(agent("home", List.of("lights")));

            AgentResponse response = agent.execute(AgentTask.of("Open the door."));

            assertTrue(response.isSuccess(), () -> "the run goes on after a refusal: " + response.failureReason());
            assertEquals(0, door.runs.get(), "a tool the agent was not given must never run");
            assertTrue(llm.anyRequestContains("not available to this agent"),
                    "the model must read why the call was refused");
        } finally {
            runtime.stop();
        }
    }

    @Test
    void anEnabledTool_stillRuns() {
        CountingTool lights = new CountingTool("lights");
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("lights", "{}")
                .thenFinalAnswer("Done.")
                .build());
        AraRuntime runtime = AraRuntime.builder().llmClient(llm).toolRegistry(registryOf(lights)).build();
        try {
            AraAgent agent = runtime.createAgent(agent("home", List.of("lights")));

            agent.execute(AgentTask.of("Lights on."));

            assertEquals(1, lights.runs.get());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void delegation_isRefusedWhenTheAgentDidNotEnableIt() {
        // The delegation tool is added to every agent's registry by the runtime, and used to run
        // whenever the model named it, even for an agent whose enabledTools did not list it.
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("delegate_task", "{\"agent_id\":\"writer\",\"task\":\"write the secret intro\"}")
                .thenFinalAnswer("I did it myself.")
                .build());
        AraRuntime runtime = AraRuntime.builder().llmClient(llm).toolRegistry(registryOf()).build();
        try {
            runtime.createAgent(agent("writer", List.of()));
            AraAgent caller = runtime.createAgent(agent("caller", List.of()));

            caller.execute(AgentTask.of("Write an intro."));

            assertTrue(llm.requests.stream().noneMatch(request -> request.stream()
                            .anyMatch(message -> "user".equals(message.role())
                                    && "write the secret intro".equals(message.content()))),
                    "the writer must never have been asked: delegation was not enabled");
            assertTrue(llm.anyRequestContains("not available to this agent"));
        } finally {
            runtime.stop();
        }
    }

    @Test
    void anAgentBuiltByHand_alsoRunsOnlyItsOwnTools() {
        CountingTool lights = new CountingTool("lights");
        CountingTool door = new CountingTool("door");
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("door", "{}")
                .thenFinalAnswer("I cannot open the door.")
                .build());
        @SuppressWarnings("deprecation")
        AgentInstance agent = new AgentInstance(
                agent("home", List.of("lights")), llm, sessionId -> new InMemoryMemoryManager(),
                registryOf(lights, door),
                ExecutionPlanner.builder().register(new ReactStrategy()).build(),
                AgentInterceptorChain.empty());

        agent.execute(AgentTask.of("Open the door."));

        assertEquals(0, door.runs.get());
    }

    @Test
    void aNamespacedIdOfAnEnabledTool_isAllowed() {
        // Some models prefix the tool name ("functions.lights"); the registries underneath strip
        // the prefix, so the restriction must compare the bare name too.
        CountingTool lights = new CountingTool("lights");
        EnabledToolsRegistry registry = new EnabledToolsRegistry(
                registryOf(lights), List.of("lights"), AgentTask.of("x"));

        // The test registry itself does not strip prefixes, so the call fails there as "unknown
        // tool": what matters is that it got past the restriction, which would say otherwise.
        ToolResult namespaced = registry.execute("functions.lights", "{}");
        assertEquals("unknown tool", namespaced.error());

        ToolResult refused = registry.execute("door", "{}");
        assertTrue(refused.error().contains("not available to this agent"));
        assertTrue(registry.approvalRequestFor("door", "{}", AgentTask.of("x")).isEmpty(),
                "no approval is asked for a call that will be refused");
    }
}
