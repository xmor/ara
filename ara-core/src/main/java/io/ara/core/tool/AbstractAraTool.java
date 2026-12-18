package io.ara.core.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public abstract class AbstractAraTool implements AraTool {

    protected static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public final ToolResult execute(String argumentJson) {
        JsonNode args;
        try {
            args = MAPPER.readTree(argumentJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // Almost always an answer cut off by the model's output limit in the middle of a long argument: say so, with what to do
            // about it, instead of the parser's "Unexpected end-of-input" that the model cannot act on.
            return ToolResult.failure(toolId(), toolId() + " failed: the arguments are not valid JSON ("
                    + e.getOriginalMessage() + "); they were probably cut off because they were too long. "
                    + "Send them again in smaller pieces (a shorter text per call), and do not repeat the same long call.");
        }
        try {
            return doExecute(args);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failure(toolId(), toolId() + " interrupted");
        } catch (IllegalArgumentException e) {
            return ToolResult.failure(toolId(), e.getMessage());
        } catch (Exception e) {
            return ToolResult.failure(toolId(), toolId() + " failed: " + e.getMessage());
        }
    }

    protected abstract ToolResult doExecute(JsonNode args) throws Exception;
}