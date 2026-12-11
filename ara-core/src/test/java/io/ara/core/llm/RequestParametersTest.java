package io.ara.core.llm;

import io.ara.core.agent.AgentConfig;
import io.ara.core.common.Budget;
import io.ara.core.common.Money;
import io.ara.core.spec.AgentSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The extra request fields of a profile: what an absent value is, what a value may hold, and how
 * they reach the call context.
 */
class RequestParametersTest {

    private static final Map<String, Object> LOW_EFFORT =
            Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"));

    private static AgentConfig.Builder agent() {
        return AgentConfig.defaults().agentType("analyst").systemPrompt("p");
    }

    @Test
    void aProfile_sendsNothingExtra_unlessAskedTo() {
        assertNull(LlmProfile.of("main").requestParameters());
        assertNull(LlmProfile.builder().transportId("main").requestParameters(Map.of()).build().requestParameters(),
                "empty is absent");
    }

    @Test
    void anAgentThatNeverSetsThem_keepsItsHash() {
        String plain = AgentSpec.root(agent().primaryLlm(LlmProfile.of("main")).build()).specHash();
        String empty = AgentSpec.root(agent().primaryLlm(
                LlmProfile.builder().transportId("main").requestParameters(new HashMap<>()).build()).build()).specHash();

        // An empty map would be hashed as {} and move every archived agent's identity.
        assertEquals(plain, empty);
    }

    @Test
    void settingThem_changesTheHash_becauseTheyChangeTheRequest() {
        String plain = AgentSpec.root(agent().primaryLlm(LlmProfile.of("main")).build()).specHash();
        String set = AgentSpec.root(agent().primaryLlm(
                LlmProfile.builder().transportId("main").requestParameters(LOW_EFFORT).build()).build()).specHash();

        assertNotEquals(plain, set);
    }

    @Test
    void theProfileKeepsADeepCopy_thatNobodyCanChange() {
        Map<String, Object> nested = new LinkedHashMap<>(Map.of("reasoning_effort", "low"));
        List<Object> stops = new ArrayList<>(List.of("END"));
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("chat_template_kwargs", nested);
        source.put("stop", stops);

        LlmProfile profile = LlmProfile.builder().transportId("main").requestParameters(source).build();
        nested.put("reasoning_effort", "xhigh");
        stops.add("MORE");

        assertEquals(Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"), "stop", List.of("END")),
                profile.requestParameters());
        assertThrows(UnsupportedOperationException.class, () -> profile.requestParameters().put("x", 1));
    }

    @Test
    void aJsonNull_isAValueLikeAnyOther() {
        Map<String, Object> source = new HashMap<>();
        source.put("seed", null);

        LlmProfile profile = LlmProfile.builder().transportId("main").requestParameters(source).build();

        assertTrue(profile.requestParameters().containsKey("seed"));
    }

    @Test
    void aValueThatIsNotJson_isRejected_naming_whereItIs() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> LlmProfile.builder()
                .transportId("main").requestParameters(Map.of("kwargs", Map.of("when", java.time.LocalDate.now())))
                .build());

        assertTrue(error.getMessage().contains("requestParameters.kwargs.when"), error.getMessage());
    }

    @Test
    void aBlankKey_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> LlmProfile.builder()
                .transportId("main").requestParameters(Map.of(" ", 1)).build());
    }

    @Test
    void toBuilder_keepsThem() {
        LlmProfile profile = LlmProfile.builder().transportId("main").requestParameters(LOW_EFFORT).build();

        assertEquals(LOW_EFFORT, profile.toBuilder().temperature(0.2).build().requestParameters());
    }

    @Test
    void theFifteenArgumentConstructor_stillExists_andSendsNothingExtra() {
        LlmProfile profile = new LlmProfile("main", null, null, null, null, Budget.unlimited(), "EUR", false, false,
                Money.zero("EUR"), Money.zero("EUR"), null, ReasoningEffort.LOW, null, null);

        assertEquals(ReasoningEffort.LOW, profile.reasoningEffort());
        assertNull(profile.requestParameters());
    }

    @Test
    void theCallContext_carriesThePrimaryProfilesParameters() {
        AgentConfig config = agent()
                .primaryLlm(LlmProfile.builder().transportId("main").requestParameters(LOW_EFFORT).build())
                .build();

        LlmCallContext context = LlmCallContext.from(config);

        assertTrue(context.hasRequestParameters());
        assertEquals(LOW_EFFORT, context.requestParameters());
        assertEquals(LOW_EFFORT, context.toBuilder().seed(1).build().requestParameters(), "a copy keeps them");
    }

    @Test
    void aCallContext_withoutThem_saysSo() {
        assertFalse(new LlmCallContext.Builder().build().hasRequestParameters());
        assertFalse(new LlmCallContext.Builder().requestParameters(Map.of()).build().hasRequestParameters());
    }
}
