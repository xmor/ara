package io.ara.core.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractAraToolTruncatedArgumentsTest {

    private static final AbstractAraTool TOOL = new AbstractAraTool() {
        @Override public String toolId() { return "file_write"; }
        @Override public String description() { return "d"; }
        @Override public String argumentSchema() { return "{}"; }
        @Override protected ToolResult doExecute(JsonNode args) { return ToolResult.success(toolId(), "ok"); }
    };

    @Test
    void argumentsCutOffInTheMiddleOfAStringTellTheModelWhatToDo() {
        ToolResult r = TOOL.execute("{\"filename\": \"a.md\", \"content\": \"# Titolo\\n| Opzione | Esito");

        assertFalse(r.success());
        String message = r.error();
        assertTrue(message.contains("cut off") && message.contains("smaller pieces"), message);
    }

    @Test
    void validArgumentsAreUntouched() {
        assertTrue(TOOL.execute("{\"a\":1}").success());
    }
}
