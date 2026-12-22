package io.ara.runtime.wiring;

import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.LlmSelectionPolicy;
import io.ara.core.llm.LlmTransport;
import io.ara.core.tool.ToolRegistry;
import io.ara.runtime.factory.DefaultLlmRouter;
import io.ara.core.telemetry.AraTelemetry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The two places that assemble a chain of models, seen from the models: each one receives the
 * options of its own profile, whichever policy picked it.
 */
class FallbackProfileOptionsTest {

    private static final Map<String, Object> QWEN_OFF =
            Map.of("chat_template_kwargs", Map.of("enable_thinking", false));

    /** Remembers every context it was called with; fails each call when asked to, like a dead endpoint. */
    private static final class Model implements LlmClient {
        final List<LlmCallContext> calls = new ArrayList<>();
        private final String id;
        private final boolean down;

        Model(String id, boolean down) {
            this.id = id;
            this.down = down;
        }

        @Override public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            calls.add(context);
            if (down) {
                throw LlmException.serverError(id, "simulated 503", 503);
            }
            return new LlmCompletion("ok-" + id, 1, 1, "stop", null);
        }

        @Override public String providerId() { return id; }
    }

    private static AgentConfig agent(LlmSelectionPolicy policy) {
        return AgentConfig.defaults().agentType("t")
                .primaryLlm(LlmProfile.builder().transportId("qwen").temperature(0.0).requestParameters(QWEN_OFF).build())
                .fallbackLlm(LlmProfile.builder().transportId("gpt-oss").temperature(1.0).build())
                .llmSelectionPolicy(policy)
                .build();
    }

    private static LlmCompletion ask(LlmClient client, AgentConfig config) {
        return client.complete(List.of(LlmMessage.user("hi")), LlmCallContext.from(config));
    }

    private static DefaultResourceRegistry<LlmTransport, LlmClient> registryOf(Model... models) {
        DefaultResourceRegistry<LlmTransport, LlmClient> registry = new DefaultResourceRegistry<>(
                transport -> { throw new IllegalStateException("only seeded clients here"); }, client -> { });
        for (Model model : models) {
            registry.seed(model.providerId(), model);
        }
        return registry;
    }

    @Test
    void wiring_failover_theFallbackGetsItsOwnOptions_notThePrimarys() {
        Model qwen = new Model("qwen", true);
        Model gptOss = new Model("gpt-oss", false);
        AgentConfig config = agent(LlmSelectionPolicy.FAILOVER);
        AgentWiring wiring = DefaultWiringFactory.builder(registryOf(qwen, gptOss), "qwen", cfg -> ToolRegistry.empty())
                .build()
                .build(config);

        assertEquals("ok-gpt-oss", ask(wiring.llm(), config).text());

        assertEquals(QWEN_OFF, qwen.calls.get(0).requestParameters(), "the primary keeps its own");
        assertEquals(0.0, qwen.calls.get(0).temperature());
        assertNull(gptOss.calls.get(0).requestParameters(), "Qwen's fields never reach the fallback");
        assertEquals(1.0, gptOss.calls.get(0).temperature(), "the fallback's own temperature");
        wiring.close();
    }

    @Test
    void wiring_roundRobin_eachTurnGoesOutWithThatModelsOptions() {
        Model qwen = new Model("qwen", false);
        Model gptOss = new Model("gpt-oss", false);
        AgentConfig config = agent(LlmSelectionPolicy.ROUND_ROBIN);
        AgentWiring wiring = DefaultWiringFactory.builder(registryOf(qwen, gptOss), "qwen", cfg -> ToolRegistry.empty())
                .build()
                .build(config);

        ask(wiring.llm(), config);
        ask(wiring.llm(), config);

        assertEquals(QWEN_OFF, qwen.calls.get(0).requestParameters());
        assertNull(gptOss.calls.get(0).requestParameters());
        assertEquals(1.0, gptOss.calls.get(0).temperature());
        wiring.close();
    }

    @Test
    void router_failover_theFallbackGetsItsOwnOptions() {
        Model qwen = new Model("qwen", true);
        Model gptOss = new Model("gpt-oss", false);
        AgentConfig config = agent(LlmSelectionPolicy.FAILOVER);
        DefaultLlmRouter router = DefaultLlmRouter.over(
                Map.of("qwen", qwen, "gpt-oss", gptOss), "qwen", null, AraTelemetry.noop());

        ask(router.select(config.llm(), LlmCallContext.from(config)), config);

        assertNull(gptOss.calls.get(0).requestParameters());
        assertEquals(1.0, gptOss.calls.get(0).temperature());
    }

    @Test
    void router_roundRobin_theFallbacksTurnGoesOutWithItsOwnOptions() {
        Model qwen = new Model("qwen", false);
        Model gptOss = new Model("gpt-oss", false);
        AgentConfig config = agent(LlmSelectionPolicy.ROUND_ROBIN);
        DefaultLlmRouter router = DefaultLlmRouter.over(
                Map.of("qwen", qwen, "gpt-oss", gptOss), "qwen", null, AraTelemetry.noop());

        ask(router.select(config.llm(), LlmCallContext.from(config)), config);
        ask(router.select(config.llm(), LlmCallContext.from(config)), config);

        assertEquals(QWEN_OFF, qwen.calls.get(0).requestParameters());
        assertNull(gptOss.calls.get(0).requestParameters());
    }
}
