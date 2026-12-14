package io.ara.runtime.contract;

import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.agent.processor.ProcessingResult;
import io.ara.runtime.AraRuntime;
import io.ara.runtime.stubs.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The output processors a runtime registers by name, for agent definitions to ask for: the built-in
 * ones are always there, an application adds its own, and the map cannot be changed from outside.
 */
class NamedOutputProcessorsTest {

    private static AraRuntime.Builder builder() {
        return AraRuntime.builder().llmClient(ScriptedLlmClient.script().thenFinalAnswer("ok").build());
    }

    @Test
    void everyRuntime_hasTheIcaoCheck_underItsName() {
        try (AraRuntime runtime = builder().build()) {
            assertEquals(Set.of(Icao9303MrzValidator.NAME), runtime.outputProcessors().keySet());
            assertInstanceOf(Icao9303MrzValidator.class, runtime.outputProcessors().get("icao9303-mrz"));
        }
    }

    @Test
    void anApplicationsProcessor_isRegisteredBesideTheBuiltIns() {
        OutputProcessor houseRules = ProcessingResult::pass;

        try (AraRuntime runtime = builder().outputProcessor("house-rules", houseRules).build()) {
            assertEquals(Set.of("icao9303-mrz", "house-rules"), runtime.outputProcessors().keySet());
            assertSame(houseRules, runtime.outputProcessors().get("house-rules"));
        }
    }

    @Test
    void theLastRegistrationOfAName_wins_aBuiltInOneIncluded() {
        OutputProcessor replacement = ProcessingResult::pass;

        try (AraRuntime runtime = builder().outputProcessor(Icao9303MrzValidator.NAME, replacement).build()) {
            assertSame(replacement, runtime.outputProcessors().get(Icao9303MrzValidator.NAME));
        }
    }

    @Test
    void aBlankName_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> builder().outputProcessor(" ", ProcessingResult::pass));
    }

    @Test
    void theMap_cannotBeChangedFromOutside() {
        try (AraRuntime runtime = builder().build()) {
            assertThrows(UnsupportedOperationException.class,
                    () -> runtime.outputProcessors().put("x", ProcessingResult::pass));
        }
    }
}
