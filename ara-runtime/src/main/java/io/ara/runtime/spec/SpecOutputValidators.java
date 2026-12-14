package io.ara.runtime.spec;

import io.ara.core.agent.AgentContract;
import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.spec.AgentSpec;

import java.util.Map;
import java.util.Objects;

/**
 * Turns a spec's {@code outputValidators} into the output processors of the contract the agent is
 * built with, looked up by name among the processors a runtime registers
 * ({@code AraRuntime.outputProcessors()}).
 *
 * <pre>{@code
 * AgentContract.Builder contract = AgentContract.builder();
 * SpecOutputValidators.applyTo(contract, spec, runtime.outputProcessors());
 * AraAgent agent = runtime.createAgent(spec.config(), contract.build());
 * }</pre>
 *
 * <p><b>A name with no processor is an error, not a skip.</b> A spec names a check because its
 * answers must pass it; building the agent without it would hand out unchecked answers as if they
 * were checked. The error lists the registered names. {@link AgentSpecCheck} reports the same
 * mistake earlier, before the spec is saved.
 *
 * <p><b>Order.</b> The processors are added in the listed order, after whatever the builder already
 * holds: call this after the output schema is added, so the checks read an answer whose shape the
 * schema has already vouched for. They also get the spec's {@code outputRepairAttempts}, as the
 * schema does: a check may reject, and its rejection is repaired like a schema one.
 *
 * <p>Stateless; thread-safe.
 */
public final class SpecOutputValidators {

    private SpecOutputValidators() {}

    /**
     * Adds to {@code contract} the processor of each name in {@code spec.outputValidators()}, and sets
     * the spec's repair attempts when there is at least one; does nothing when the spec names none.
     *
     * @param registered the runtime's processors by name, as {@code AraRuntime.outputProcessors()} gives them
     * @throws IllegalArgumentException if a name is not in {@code registered}
     */
    public static void applyTo(AgentContract.Builder contract, AgentSpec spec, Map<String, OutputProcessor> registered) {
        Objects.requireNonNull(contract, "contract must not be null");
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(registered, "registered must not be null");
        if (spec.outputValidators().isEmpty()) {
            return;
        }
        for (String name : spec.outputValidators()) {
            OutputProcessor processor = registered.get(name);
            if (processor == null) {
                throw new IllegalArgumentException("output validator '" + name + "' (contract.outputValidators) is "
                        + "not registered on the runtime; registered: " + registered.keySet().stream().sorted().toList());
            }
            contract.addOutputProcessor(processor);
        }
        contract.outputRepairAttempts(spec.outputRepairAttempts());
    }
}
