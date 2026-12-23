package io.ara.runtime.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCallParserTest {

    private static final String TOOL_ID_JSON = "{\"tool_id\":\"noop\",\"arguments\":{\"x\":1}}";
    private static final String NAME_JSON = "{\"name\":\"functions.get_current_time\",\"arguments\":{\"tz\":\"UTC\"}}";
    private static final String NO_ARGS_JSON = "{\"tool_id\":\"noop\"}";
    private static final String SCHEMA_JSON = "{\"name\":\"noop\",\"arguments\":{\"type\":\"object\",\"properties\":{\"x\":{}}}}";
    private static final String UNPARSEABLE_JSON = "{not json}";

    @Test
    void extractsToolIdAndArgumentsInOneParse() {
        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractNameAndArgs(TOOL_ID_JSON);
        assertEquals("noop", parsed.toolId());
        assertEquals("{\"x\":1}", parsed.argumentJson());
    }

    @Test
    void nameFallbackStripsProviderNamespace() {
        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractNameAndArgs(NAME_JSON);
        assertEquals("get_current_time", parsed.toolId());
        assertEquals("{\"tz\":\"UTC\"}", parsed.argumentJson());
    }

    /**
     * A domain JSON that happens to carry a "name" field is not a tool call: an agent that transcribes
     * identity cards answers {"name": "LEONARDO", ...}, and the inline heuristic must read that as data,
     * not as a call to a tool called LEONARDO. A "name" keyed call is recognised only with "arguments".
     */
    @Test
    void aNameKeyedJsonWithoutArguments_isData_notAToolCall() {
        String transcription = "{\"surname\":\"BRUNACCI\",\"name\":\"LEONARDO\",\"date_of_birth\":\"1973-05-25\"}";

        assertEquals(java.util.Optional.empty(), ToolCallParser.extractInline(transcription));
        assertEquals(java.util.Optional.empty(), ToolCallParser.extractInline(
                "Answer: " + transcription));
    }

    /**
     * Behaviour pin for the single-pass candidate collection: a tool call nested inside
     * another JSON object is still found the same way the old indexOf + per-"{" re-scan
     * found it — the outer candidate is tried first (parses to "unknown", the substring
     * match is not a key match) and the inner one wins. This pins behaviour the rewrite
     * must preserve, not an endorsement of the nesting itself.
     */
    @Test
    void aCallNestedInsideAnotherObject_isStillFound_theSameWay() {
        String text = "data: {\"data\":{\"name\":\"search\",\"arguments\":{\"q\":\"x\"}}} end";

        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractInline(text).orElseThrow();
        assertEquals("search", parsed.toolId());
        assertEquals("{\"q\":\"x\"}", parsed.argumentJson());
    }

    /**
     * The old candidate pass cost O(n) per "{" found (each re-scan ran to the end of its
     * object, or to the end of the text when the object never closed): 200k unclosed
     * braces meant ~4×10^10 character visits. The stack pass visits each character once;
     * the bound below fails a quadratic regression by orders of magnitude while leaving
     * any linear implementation plenty of headroom.
     */
    @Test
    void unbalancedBraceHeavyText_staysLinear() {
        String text = "prefix " + "{".repeat(200_000);

        long start = System.nanoTime();
        assertEquals(java.util.Optional.empty(), ToolCallParser.extractInline(text));
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 5_000, "200k unclosed braces took " + millis + " ms — the candidate pass is no longer quadratic");
    }

    @Test
    void missingArgumentsBecomesEmptyObject() {
        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractNameAndArgs(NO_ARGS_JSON);
        assertEquals("noop", parsed.toolId());
        assertEquals("{}", parsed.argumentJson());
    }

    @Test
    void matchesTheTwoSeparateAccessors() {
        String[] samples = {TOOL_ID_JSON, NAME_JSON, NO_ARGS_JSON};
        for (String json : samples) {
            ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractNameAndArgs(json);
            assertEquals(ToolCallParser.extractToolName(json), parsed.toolId(), "name for: " + json);
            assertEquals(ToolCallParser.extractToolArgs(json), parsed.argumentJson(), "args for: " + json);
        }
    }

    @Test
    void nullAndUnparseableJsonFallBackToEmptyValues() {
        ToolCallParser.ToolCallRequest nullParsed = ToolCallParser.extractNameAndArgs(null);
        assertEquals("", nullParsed.toolId());
        assertEquals("{}", nullParsed.argumentJson());

        ToolCallParser.ToolCallRequest badParsed = ToolCallParser.extractNameAndArgs(UNPARSEABLE_JSON);
        assertEquals("", badParsed.toolId());
        assertEquals("{}", badParsed.argumentJson());
    }

    @Test
    void schemaShapedArgumentsPassThroughLikeTheSingleAccessorDoes() {
        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractNameAndArgs(SCHEMA_JSON);
        assertEquals(ToolCallParser.extractToolName(SCHEMA_JSON), parsed.toolId());
        assertEquals(ToolCallParser.extractToolArgs(SCHEMA_JSON), parsed.argumentJson());
    }

    /**
     * A quote in the prose before the call is prose: an odd one ("27\"", a quotation left open) used to make the
     * single-pass scan read the JSON after it as the inside of a string, and the call was lost.
     */
    @Test
    void anUnpairedQuoteInTheProseBeforeTheCall_doesNotHideIt() {
        String[] texts = {
            "Lo schermo è da 27\" e cerco: {\"tool_id\":\"search\",\"arguments\":{\"q\":\"x\"}}",
            "He said \"hi. Now {\"tool_id\":\"search\",\"arguments\":{\"q\":\"x\"}}",
        };
        for (String text : texts) {
            ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractInline(text).orElseThrow(() -> new AssertionError(text));
            assertEquals("search", parsed.toolId(), text);
            assertEquals("{\"q\":\"x\"}", parsed.argumentJson(), text);
        }
    }

    /** A brace inside a string value is part of the string, as before. */
    @Test
    void aBraceInsideAStringValue_isText() {
        String text = "Ecco: {\"tool_id\":\"note\",\"arguments\":{\"text\":\"use } and { freely\"}}";
        ToolCallParser.ToolCallRequest parsed = ToolCallParser.extractInline(text).orElseThrow();
        assertEquals("note", parsed.toolId());
        assertEquals("{\"text\":\"use } and { freely\"}", parsed.argumentJson());
    }
}
