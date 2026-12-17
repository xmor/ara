package io.ara.core.llm;

import java.util.List;

/**
 * Per-invocation LLM execution parameters.
 *
 * <p>Carries parameters that vary from one call to the next from the caller down to the
 * strategy. Read by the strategy to build the {@link LlmCallContext}.
 *
 * <p>Not part of the data contract ({@link io.ara.core.agent.AgentContract}): it concerns
 * <em>how</em> the model is called, not <em>what shape</em> the output must have.
 * The channel is {@link io.ara.core.agent.AgentTask#hints()}.
 *
 * <p>{@code finalCallOutputJsonSchema} is a schema for one call only: the last one of a tool
 * loop, made without tools. A native {@code response_format} on every call would leave the model
 * no way to ask for a tool, and on the last call there is no tool to ask for, so that is where
 * the schema can be enforced at no cost. {@link LlmCallContext#of} does not read it; the loop
 * that knows which call is the last one does.
 */
public record LlmExecutionHints(
        String       outputJsonSchema,
        String       outputSchemaName,
        boolean      strictSchema,
        Double       temperatureOverride,
        List<String> stopSequences,
        Integer      seed,
        String       llmProviderOverride,
        String       finalCallOutputJsonSchema,
        String       finalCallOutputSchemaName,
        boolean      finalCallStrictSchema
) {
    /** Hints without a final-call schema. */
    public LlmExecutionHints(String outputJsonSchema, String outputSchemaName, boolean strictSchema,
                             Double temperatureOverride, List<String> stopSequences, Integer seed,
                             String llmProviderOverride) {
        this(outputJsonSchema, outputSchemaName, strictSchema,
                temperatureOverride, stopSequences, seed, llmProviderOverride, null, null, false);
    }

    /** Hints with a final-call schema, called as the schema of every call is: by default name and strictness. */
    public LlmExecutionHints(String outputJsonSchema, String outputSchemaName, boolean strictSchema,
                             Double temperatureOverride, List<String> stopSequences, Integer seed,
                             String llmProviderOverride, String finalCallOutputJsonSchema) {
        this(outputJsonSchema, outputSchemaName, strictSchema,
                temperatureOverride, stopSequences, seed, llmProviderOverride, finalCallOutputJsonSchema, null, false);
    }

    public static LlmExecutionHints empty() {
        return new LlmExecutionHints(null, null, false, null, List.of(), null, null);
    }

    public static LlmExecutionHints forSchema(String jsonSchema, String name, boolean strict) {
        return new LlmExecutionHints(jsonSchema, name, strict, null, List.of(), null, null);
    }

    public static LlmExecutionHints forSchema(String jsonSchema) {
        return forSchema(jsonSchema, "output", false);
    }

    public static LlmExecutionHints forTemperature(double temperature) {
        return new LlmExecutionHints(null, null, false, temperature, List.of(), null, null);
    }

    public static LlmExecutionHints forProvider(String providerId) {
        return new LlmExecutionHints(null, null, false, null, List.of(), null, providerId);
    }

    public static LlmExecutionHints forSeed(int seed) {
        return new LlmExecutionHints(null, null, false, null, List.of(), seed, null);
    }

    public boolean hasOutputSchema()     { return outputJsonSchema != null; }
    public boolean hasStopSequences()    { return stopSequences != null && !stopSequences.isEmpty(); }
    public boolean hasSeed()             { return seed != null; }
    public boolean hasProviderOverride() { return llmProviderOverride != null; }

    public LlmExecutionHints withOutputSchema(String schema, String name, boolean strict) {
        return new LlmExecutionHints(schema, name, strict,
                temperatureOverride, stopSequences, seed, llmProviderOverride, finalCallOutputJsonSchema, finalCallOutputSchemaName, finalCallStrictSchema);
    }

    /**
     * These hints with the output schema, if any, moved from every call to the final call only, with the name and the
     * strictness it had: the last call is held to the schema as the first would have been.
     */
    public LlmExecutionHints withOutputSchemaOnFinalCallOnly() {
        if (outputJsonSchema == null) return this;
        return new LlmExecutionHints(null, null, false,
                temperatureOverride, stopSequences, seed, llmProviderOverride,
                outputJsonSchema, outputSchemaName, strictSchema);
    }

    public LlmExecutionHints withTemperature(double temperature) {
        return new LlmExecutionHints(outputJsonSchema, outputSchemaName, strictSchema,
                temperature, stopSequences, seed, llmProviderOverride, finalCallOutputJsonSchema, finalCallOutputSchemaName, finalCallStrictSchema);
    }

    public LlmExecutionHints withStopSequences(List<String> stops) {
        return new LlmExecutionHints(outputJsonSchema, outputSchemaName, strictSchema,
                temperatureOverride, stops, seed, llmProviderOverride, finalCallOutputJsonSchema, finalCallOutputSchemaName, finalCallStrictSchema);
    }

    public LlmExecutionHints withSeed(int seed) {
        return new LlmExecutionHints(outputJsonSchema, outputSchemaName, strictSchema,
                temperatureOverride, stopSequences, seed, llmProviderOverride, finalCallOutputJsonSchema, finalCallOutputSchemaName, finalCallStrictSchema);
    }

    public LlmExecutionHints withProvider(String providerId) {
        return new LlmExecutionHints(outputJsonSchema, outputSchemaName, strictSchema,
                temperatureOverride, stopSequences, seed, providerId, finalCallOutputJsonSchema, finalCallOutputSchemaName, finalCallStrictSchema);
    }
}
