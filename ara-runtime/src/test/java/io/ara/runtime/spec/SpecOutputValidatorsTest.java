package io.ara.runtime.spec;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentContract;
import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.agent.processor.ProcessingResult;
import io.ara.core.llm.LlmProfile;
import io.ara.core.spec.AgentSpec;
import io.ara.runtime.contract.JsonSchemaValidator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A spec's named validators become the contract's output processors, after what it already holds, or the build fails. */
class SpecOutputValidatorsTest {

    private static final OutputProcessor FIRST = ProcessingResult::pass;
    private static final OutputProcessor SECOND = ProcessingResult::pass;
    private static final Map<String, OutputProcessor> REGISTERED = Map.of("first", FIRST, "second", SECOND);

    private static AgentSpec spec(String... validators) {
        return AgentSpec.root(AgentConfig.defaults().agentType("reader").primaryLlm(LlmProfile.of("main")).build())
                .withOutputRepairAttempts(2).withOutputValidators(List.of(validators));
    }

    @Test
    void theNamedProcessors_areAdded_inTheListedOrder_afterWhatTheContractHolds_withTheRepairAttempts() {
        JsonSchemaValidator schema = JsonSchemaValidator.jsonOnly();
        AgentContract.Builder contract = AgentContract.builder().addOutputProcessor(schema);

        SpecOutputValidators.applyTo(contract, spec("second", "first"), REGISTERED);

        AgentContract built = contract.build();
        assertEquals(List.of(schema, SECOND, FIRST), built.outputProcessors());
        assertEquals(2, built.outputRepairAttempts());
    }

    @Test
    void aSpecNamingNone_leavesTheContractAsItWas() {
        AgentContract.Builder contract = AgentContract.builder();

        SpecOutputValidators.applyTo(contract, spec(), REGISTERED);

        assertTrue(contract.build().isEmpty());
    }

    @Test
    void anUnknownName_failsTheBuild_withTheRegisteredNames() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> SpecOutputValidators.applyTo(AgentContract.builder(), spec("first", "thrid"), REGISTERED));

        assertTrue(error.getMessage().contains("'thrid'") && error.getMessage().contains("[first, second]"),
                error.getMessage());
    }

    @Test
    void theSameProcessorInstance_isUsed_notACopy() {
        AgentContract.Builder contract = AgentContract.builder();

        SpecOutputValidators.applyTo(contract, spec("first"), REGISTERED);

        assertSame(FIRST, contract.build().outputProcessors().get(0));
    }
}
