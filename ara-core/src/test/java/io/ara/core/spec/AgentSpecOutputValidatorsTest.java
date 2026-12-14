package io.ara.core.spec;

import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmProfile;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code outputValidators}: the named checks run on the answer — an overlay that moves {@link AgentSpec#effectiveHash()} and nothing else. */
class AgentSpecOutputValidatorsTest {

    private static AgentSpec base() {
        return AgentSpec.root(AgentConfig.defaults().agentType("analyst")
                .systemPrompt("Analyse.").primaryLlm(LlmProfile.of("test-model")).build());
    }

    @Test
    void aRootSpecNamesNoValidator() {
        assertEquals(List.of(), base().outputValidators());
    }

    @Test
    void withOutputValidators_setsThem_andTouchesNothingElse() {
        AgentSpec base = base().withOutputSchemaRef("out-1").withOutputRepairAttempts(1);

        AgentSpec with = base.withOutputValidators(List.of("icao9303-mrz"));

        assertEquals(List.of("icao9303-mrz"), with.outputValidators());
        assertEquals(base.config(), with.config());
        assertEquals(base.lineage(), with.lineage());
        assertEquals("out-1", with.outputSchemaRef());
        assertEquals(1, with.outputRepairAttempts());
    }

    @Test
    void aBlankName_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> base().withOutputValidators(List.of(" ")));
    }

    @Test
    void null_meansNone_soASpecArchivedBeforeTheFieldExistedStillDecodes() {
        AgentSpec base = base();

        AgentSpec decoded = new AgentSpec(base.config(), base.lineage(), List.of(), null, null, 0, null);

        assertEquals(List.of(), decoded.outputValidators());
        assertEquals(base.specHash(), decoded.effectiveHash());
    }

    @Test
    void effectiveHash_isTheSpecHash_withoutValidators_andMovesWithThemAndTheirOrder() {
        AgentSpec base = base();
        AgentSpec ab = base.withOutputValidators(List.of("a", "b"));

        assertEquals(base.specHash(), base.withOutputValidators(List.of()).effectiveHash());
        assertNotEquals(base.effectiveHash(), ab.effectiveHash());
        assertNotEquals(ab.effectiveHash(), base.withOutputValidators(List.of("b", "a")).effectiveHash(),
                "the order the checks run in is part of what runs");
        assertEquals(base.specHash(), ab.specHash(), "the behavioural hash does not move");
    }

    @Test
    void everyCopyCarriesTheValidators() {
        AgentSpec spec = base().withOutputValidators(List.of("icao9303-mrz"));

        assertEquals(spec.outputValidators(), spec.withStatus(new SpecStatus.Shadow()).outputValidators());
        assertEquals(spec.outputValidators(), spec.withFewShotRefs(List.of("fs")).outputValidators());
        assertEquals(spec.outputValidators(), spec.withSchemaRef("in").outputValidators());
        assertEquals(spec.outputValidators(), spec.withOutputSchemaRef("out").outputValidators());
        assertEquals(spec.outputValidators(), spec.withOutputRepairAttempts(2).outputValidators());
        assertEquals(spec.outputValidators(), spec.derive(AgentConfig.defaults().agentType("analyst")
                .systemPrompt("Other.").primaryLlm(LlmProfile.of("test-model")).build()).outputValidators());
    }

    @Test
    void theSixArgConstructor_keepsWorking_withNoValidator() {
        AgentSpec base = base();

        AgentSpec viaSix = new AgentSpec(base.config(), base.lineage(), List.of(), null, "out-1", 2);

        assertEquals(List.of(), viaSix.outputValidators());
        assertEquals(2, viaSix.outputRepairAttempts());
    }
}
