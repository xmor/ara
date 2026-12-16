package io.ara.core.spec;

import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmProfile;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code skillRefs}: the skills an agent may load — an overlay that moves {@link AgentSpec#effectiveHash()} and nothing else. */
class AgentSpecSkillRefsTest {

    private static AgentSpec base() {
        return AgentSpec.root(AgentConfig.defaults().agentType("analyst")
                .systemPrompt("Analyse.").primaryLlm(LlmProfile.of("test-model")).build());
    }

    @Test
    void aRootSpecNamesNoSkill() {
        assertEquals(List.of(), base().skillRefs());
    }

    @Test
    void withSkillRefs_setsThem_andTouchesNothingElse() {
        AgentSpec base = base().withOutputValidators(List.of("icao9303-mrz")).withFewShotRefs(List.of("fs"));

        AgentSpec with = base.withSkillRefs(List.of("expense-report", "docx@3f2a91c0"));

        assertEquals(List.of("expense-report", "docx@3f2a91c0"), with.skillRefs());
        assertEquals(base.config(), with.config());
        assertEquals(base.lineage(), with.lineage());
        assertEquals(base.outputValidators(), with.outputValidators());
        assertEquals(base.fewShotRefs(), with.fewShotRefs());
    }

    @Test
    void aMalformedReference_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> base().withSkillRefs(List.of("Expense Report")));
        assertThrows(IllegalArgumentException.class, () -> base().withSkillRefs(List.of("docx@")));
    }

    @Test
    void oneSkill_cannotBeNamedTwice_evenAtTwoVersions() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> base().withSkillRefs(List.of("docx@1", "docx@2")));

        assertTrue(error.getMessage().contains("docx"), error.getMessage());
    }

    @Test
    void null_meansNone_soASpecArchivedBeforeTheFieldExistedStillDecodes() {
        AgentSpec base = base();

        AgentSpec decoded = new AgentSpec(base.config(), base.lineage(), List.of(), null, null, 0, List.of(), null);

        assertEquals(List.of(), decoded.skillRefs());
        assertEquals(base.specHash(), decoded.effectiveHash());
    }

    @Test
    void effectiveHash_isTheSpecHash_withoutSkills_andMovesWithThemAndTheirOrder() {
        AgentSpec base = base();
        AgentSpec ab = base.withSkillRefs(List.of("a", "b"));

        assertEquals(base.specHash(), base.withSkillRefs(List.of()).effectiveHash());
        assertNotEquals(base.effectiveHash(), ab.effectiveHash());
        assertNotEquals(ab.effectiveHash(), base.withSkillRefs(List.of("b", "a")).effectiveHash(),
                "the order of the index is part of what runs");
        assertNotEquals(ab.effectiveHash(), base.withOutputValidators(List.of("a", "b")).effectiveHash(),
                "the same names on another axis are another overlay");
        assertEquals(base.specHash(), ab.specHash(), "the behavioural hash does not move");
    }

    @Test
    void addingSkills_leavesTheDigestOfTheOtherOverlaysAsItWas() {
        AgentSpec withValidators = base().withOutputValidators(List.of("icao9303-mrz"));

        assertEquals(withValidators.effectiveHash(), withValidators.withSkillRefs(List.of()).effectiveHash(),
                "an archived effectiveHash must keep naming the same candidate");
    }

    @Test
    void everyCopyCarriesTheSkills() {
        AgentSpec spec = base().withSkillRefs(List.of("docx"));

        assertEquals(spec.skillRefs(), spec.withStatus(new SpecStatus.Shadow()).skillRefs());
        assertEquals(spec.skillRefs(), spec.withFewShotRefs(List.of("fs")).skillRefs());
        assertEquals(spec.skillRefs(), spec.withSchemaRef("in").skillRefs());
        assertEquals(spec.skillRefs(), spec.withOutputSchemaRef("out").skillRefs());
        assertEquals(spec.skillRefs(), spec.withOutputRepairAttempts(2).skillRefs());
        assertEquals(spec.skillRefs(), spec.withOutputValidators(List.of("v")).skillRefs());
        assertEquals(spec.skillRefs(), spec.derive(AgentConfig.defaults().agentType("analyst")
                .systemPrompt("Other.").primaryLlm(LlmProfile.of("test-model")).build()).skillRefs());
    }

    @Test
    void theSevenArgConstructor_keepsWorking_withNoSkill() {
        AgentSpec base = base();

        AgentSpec viaSeven = new AgentSpec(base.config(), base.lineage(), List.of(), null, null, 0, List.of("v"));

        assertEquals(List.of(), viaSeven.skillRefs());
        assertEquals(List.of("v"), viaSeven.outputValidators());
    }
}
