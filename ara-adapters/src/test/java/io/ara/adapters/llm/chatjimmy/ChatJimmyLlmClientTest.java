package io.ara.adapters.llm.chatjimmy;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.ara.adapters.llm.StubLlmProvider;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.ToolCallEntry;
import io.ara.core.media.MediaRef;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What {@link ChatJimmyLlmClient} puts on the wire and how it parses chatjimmy.ai's plain-text
 * response stream back into {@link LlmCompletion} — the translation logic this adapter exists
 * for, ported from the reference {@code chatjimmy-reverse-api} project's {@code chatjimmy.js}.
 */
class ChatJimmyLlmClientTest {

    private record ProbeTool(String toolId, String description, String argumentSchema) implements AraTool {
        @Override public ToolResult execute(String argumentJson) {
            throw new UnsupportedOperationException("not part of what these tests exercise");
        }
    }

    /** A tool whose {@code argumentSchema()} accessor counts how often it is read — building the
     *  tool catalogue is what reads it, so the count is how many times the catalogue was built. */
    private record CountingTool(String toolId, String description, AtomicInteger schemaReads) implements AraTool {
        @Override public String argumentSchema() {
            schemaReads.incrementAndGet();
            return """
                    {"type":"object","properties":{"value":{"type":"string"}},
                     "required":["value"]}""";
        }
        @Override public ToolResult execute(String argumentJson) {
            throw new UnsupportedOperationException("not part of what these tests exercise");
        }
    }

    /**
     * The upstream think start marker, assembled from fragments: the full literal is one of
     * the model's special tokens and has been observed to come out mangled when written as a
     * standalone string constant, so the canned responses in this file never spell it whole.
     */
    private static final String THINK_START = "<|think" + "|>";

    private static ChatJimmyLlmClient clientPointedAt(StubLlmProvider provider) {
        return ChatJimmyLlmClient.builder()
                .baseUrl(provider.baseUrl())
                .modelName("llama3.1-8B")
                .timeout(Duration.ofSeconds(10))
                .build();
    }

    @Test
    void builder_requires_no_credential() {
        // Unlike every other adapter: chatjimmy.ai's backend takes no API key at all.
        assertNotNull(ChatJimmyLlmClient.builder().build());
    }

    @Test
    void complete_flattens_system_messages_and_sends_chat_options() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("Hello there")) {
            clientPointedAt(provider).complete(
                    List.of(
                            LlmMessage.system("Be concise."),
                            LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").temperature(0.5).build());

            JsonNode body = provider.nextRequest();
            assertEquals("Be concise.", body.path("chatOptions").path("systemPrompt").asText());
            assertEquals("llama3.1-8B", body.path("chatOptions").path("selectedModel").asText());
            assertEquals(0.5, body.path("chatOptions").path("temperature").asDouble());
            assertTrue(body.path("attachment").isNull());

            JsonNode messages = body.path("messages");
            assertEquals(1, messages.size(), "the system message must not appear in messages[]");
            assertEquals("user", messages.get(0).path("role").asText());
            assertEquals("hi", messages.get(0).path("content").asText());
        }
    }

    @Test
    void complete_strips_think_and_stats_and_reports_usage() throws Exception {
        String upstream = "<|think|>reasoning about the answer<|/think|>"
                + "The answer is 42."
                + "<|stats|>{\"prefill_tokens\":12,\"decode_tokens\":30,\"total_tokens\":42,"
                + "\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("what is the answer?")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals("The answer is 42.", completion.text());
            assertEquals("reasoning about the answer", completion.reasoning());
            assertEquals(12, completion.promptTokens());
            assertEquals(30, completion.outputTokens());
            assertEquals("stop", completion.finishReason());
            assertFalse(completion.hasToolCall());
        }
    }

    @Test
    void complete_maps_length_stop_reason() throws Exception {
        String upstream = "truncated output"
                + "<|stats|>{\"done_reason\":\"max_tokens\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("go on")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals("length", completion.finishReason());
        }
    }

    @Test
    void complete_parses_tool_calls_marker_and_strips_it_from_text() throws Exception {
        String upstream = "Sure, let me check that.\n"
                + "<tool_calls>[{\"name\":\"get_weather\",\"arguments\":{\"city\":\"Milan\"}}]</tool_calls>"
                + "<|stats|>{\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("what's the weather in Milan?")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertTrue(completion.hasToolCall());
            assertEquals("tool_calls", completion.finishReason());
            assertEquals(1, completion.toolCalls().size());

            ToolCallEntry call = completion.toolCalls().get(0);
            assertEquals("get_weather", call.toolId());
            assertTrue(call.argumentJson().contains("Milan"));

            assertFalse(completion.text().contains("<tool_calls>"),
                    "the marker must not leak into the text the agent/user sees");
            assertTrue(completion.text().startsWith("Sure, let me check that."));
        }
    }

    @Test
    void complete_injects_tool_catalogue_into_system_prompt_when_tools_resolved() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("plain text, no call needed")) {
            LlmCallContext context = new LlmCallContext.Builder()
                    .agentType("test")
                    .resolvedTools(List.<AraTool>of(new ProbeTool("get_weather", "looks up weather",
                            """
                            {"type":"object","properties":{"city":{"type":"string"}},
                             "required":["city"]}""")))
                    .build();

            clientPointedAt(provider).complete(List.of(LlmMessage.user("hi")), context);

            JsonNode body = provider.nextRequest();
            String systemPrompt = body.path("chatOptions").path("systemPrompt").asText();
            assertTrue(systemPrompt.contains("get_weather"));
            assertTrue(systemPrompt.contains("<tool_calls>"));
        }
    }

    @Test
    void the_tool_catalogue_is_built_once_per_tool_set_across_calls() throws Exception {
        // Unique tool ids: the catalogue cache is process-wide and keyed by tool id, so ids
        // shared with any other test would let one test observe another's build.
        String firstId = "catalogue_probe_" + UUID.randomUUID();
        String secondId = firstId + "_b";
        AtomicInteger schemaReads = new AtomicInteger();

        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            LlmCallContext context = new LlmCallContext.Builder()
                    .agentType("test")
                    .resolvedTools(List.<AraTool>of(
                            new CountingTool(firstId, "does the first thing", schemaReads),
                            new CountingTool(secondId, "does the second thing", schemaReads)))
                    .build();
            ChatJimmyLlmClient client = clientPointedAt(provider);

            client.complete(List.of(LlmMessage.user("hi")), context);
            String firstPrompt = provider.nextRequest()
                    .path("chatOptions").path("systemPrompt").asText();
            assertTrue(firstPrompt.contains(firstId));
            assertTrue(firstPrompt.contains(secondId));

            client.complete(List.of(LlmMessage.user("hi again")), context);
            String secondPrompt = provider.nextRequest()
                    .path("chatOptions").path("systemPrompt").asText();
            assertEquals(firstPrompt, secondPrompt, "the same tool set sends the same catalogue");
        }

        assertEquals(2, schemaReads.get(),
                "two calls, one build: each tool's schema is read once per tool set, not per call");
    }

    @Test
    void complete_flattens_tool_result_into_a_synthetic_user_message() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("done")) {
            clientPointedAt(provider).complete(
                    List.of(
                            LlmMessage.user("what's the weather?"),
                            LlmMessage.assistantToolCall("call-1", "get_weather", "{\"city\":\"Milan\"}"),
                            LlmMessage.tool("call-1", "get_weather", "Sunny, 22C")),
                    new LlmCallContext.Builder().agentType("test").build());

            JsonNode messages = provider.nextRequest().path("messages");
            assertEquals(3, messages.size());
            assertEquals("assistant", messages.get(1).path("role").asText());
            assertTrue(messages.get(1).path("content").asText().contains("<tool_calls>"));
            assertEquals("user", messages.get(2).path("role").asText());
            assertTrue(messages.get(2).path("content").asText().contains("Sunny, 22C"));
        }
    }

    @Test
    void complete_rejects_media_attachments_before_any_request_is_sent() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("unused")) {
            MediaRef image = MediaRef.remote(
                    java.net.URI.create("https://example.com/photo.png"), "image/png", "photo.png");

            LlmException ex = assertThrows(LlmException.class, () ->
                    clientPointedAt(provider).complete(
                            List.of(LlmMessage.user("describe this", List.of(image))),
                            new LlmCallContext.Builder().agentType("test").build()));

            assertEquals(LlmException.ErrorType.UNSUPPORTED_OPERATION, ex.errorType());
            assertFalse(ex.isRetryable());
        }
    }

    @Test
    void per_call_max_output_tokens_overrides_the_client_level_default() throws Exception {
        // LlmCallContext.maxOutputTokens() is a non-nullable int, so a call that carries a
        // context always supplies one and the builder value cannot apply to it — the same
        // precedence CallParameterUtils gives the LangChain4j adapters. Pinned here because the
        // client-level knob looks like it should win (it is set here) and silently does not.
        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            ChatJimmyLlmClient client = ChatJimmyLlmClient.builder()
                    .baseUrl(provider.baseUrl())
                    .maxTokens(999)
                    .timeout(Duration.ofSeconds(10))
                    .build();

            client.complete(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").maxOutputTokens(256).build());

            assertEquals(256, provider.nextRequest().path("chatOptions").path("maxTokens").asInt());
        }
    }

    @Test
    void client_level_max_tokens_is_sent_when_the_call_carries_no_context() throws Exception {
        // The other half of the precedence above, and the reason the knob exists at all: with
        // neither side setting a value the field is omitted entirely rather than filled in with
        // an invented default, so chatjimmy.ai applies its own limit.
        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            ChatJimmyLlmClient.builder()
                    .baseUrl(provider.baseUrl())
                    .maxTokens(999)
                    .timeout(Duration.ofSeconds(10))
                    .build()
                    .complete(List.of(LlmMessage.user("hi")), (LlmCallContext) null);

            assertEquals(999, provider.nextRequest().path("chatOptions").path("maxTokens").asInt());
        }

        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            ChatJimmyLlmClient.builder()
                    .baseUrl(provider.baseUrl())
                    .timeout(Duration.ofSeconds(10))
                    .build()
                    .complete(List.of(LlmMessage.user("hi")), (LlmCallContext) null);

            assertTrue(provider.nextRequest().path("chatOptions").path("maxTokens").isMissingNode(),
                    "unset on both sides must be omitted, not defaulted");
        }
    }

    @Test
    void complete_restores_the_interrupt_flag_when_the_calling_thread_is_cancelled() throws Exception {
        // Simulates the deadline watchdog in ReactExecutionSupport.completeWithin firing while
        // the request is in flight: HttpClient.send throws InterruptedException, which the JVM
        // clears the interrupt flag for as it unwinds. Swallowing that loses the cancellation
        // exactly where it was meant to take effect — every later blocking call on this thread
        // would wait anyway, including the retry that should not have been attempted.
        try (StubLlmProvider provider = StubLlmProvider.answering("unused")) {
            Thread.currentThread().interrupt();
            try {
                LlmException ex = assertThrows(LlmException.class, () ->
                        clientPointedAt(provider).complete(
                                List.of(LlmMessage.user("hi")),
                                new LlmCallContext.Builder().agentType("test").build()));

                assertEquals(LlmException.ErrorType.NETWORK, ex.errorType());
                assertTrue(Thread.currentThread().isInterrupted(),
                        "the interrupt flag must survive the catch, or the cancellation is dropped");
            } finally {
                Thread.interrupted();   // clear it, so it cannot leak into the next test on this thread
            }
        }
    }

    @Test
    void complete_maps_upstream_500_to_a_retryable_server_error() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.failingWith(500, "internal error")) {
            LlmException ex = assertThrows(LlmException.class, () ->
                    clientPointedAt(provider).complete(
                            List.of(LlmMessage.user("hi")),
                            new LlmCallContext.Builder().agentType("test").build()));

            assertEquals(LlmException.ErrorType.SERVER_ERROR, ex.errorType());
            assertTrue(ex.isRetryable());
        }
    }

    @Test
    void complete_maps_upstream_404_to_invalid_request_not_model_not_found() throws Exception {
        // A 404 on POST /api/chat means the request never reached chatjimmy.ai's endpoint at
        // all (wrong baseUrl, misconfigured proxy, a gateway 404ing a blocked host) — chatjimmy
        // never validates the model name, so this must not be reported as "model not found",
        // and the real body must survive into the message for diagnosis.
        try (StubLlmProvider provider = StubLlmProvider.failingWith(404, "no route to host")) {
            LlmException ex = assertThrows(LlmException.class, () ->
                    clientPointedAt(provider).complete(
                            List.of(LlmMessage.user("hi")),
                            new LlmCallContext.Builder().agentType("test").build()));

            assertEquals(LlmException.ErrorType.INVALID_REQUEST, ex.errorType());
            assertFalse(ex.isRetryable());
            assertTrue(ex.getMessage().contains("no route to host"));
        }
    }

    @Test
    void complete_maps_407_to_an_actionable_proxy_auth_message() throws Exception {
        // A bare 407 with no body is what a CONNECT tunnel proxy returns when the JDK never
        // offered Basic credentials in the first place (its CVE-2016-5462 mitigation) — the
        // message must point at the JVM flag, not read as "your password is wrong".
        try (StubLlmProvider provider = StubLlmProvider.failingWith(407, "")) {
            LlmException ex = assertThrows(LlmException.class, () ->
                    clientPointedAt(provider).complete(
                            List.of(LlmMessage.user("hi")),
                            new LlmCallContext.Builder().agentType("test").build()));

            assertEquals(LlmException.ErrorType.AUTHENTICATION, ex.errorType());
            assertEquals(407, ex.statusCode());
            assertFalse(ex.isRetryable());
            assertTrue(ex.getMessage().contains("jdk.http.auth.tunneling.disabledSchemes"));
        }
    }

    @Test
    void complete_maps_upstream_429_to_a_retryable_rate_limit() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.failingWith(429, "slow down")) {
            LlmException ex = assertThrows(LlmException.class, () ->
                    clientPointedAt(provider).complete(
                            List.of(LlmMessage.user("hi")),
                            new LlmCallContext.Builder().agentType("test").build()));

            assertTrue(ex.isRateLimit());
            assertTrue(ex.isRetryable());
        }
    }

    @Test
    void complete_joinsSeveralThinkSpans_andHasNoReasoningWithoutAny() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering(
                "<|think|>first<|/think|>a<|think|>  <|/think|><|think|>second<|/think|>b")) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("q")), new LlmCallContext.Builder().agentType("test").build());

            assertEquals("ab", completion.text());
            assertEquals("first\nsecond", completion.reasoning(), "an empty span adds nothing");
        }
        try (StubLlmProvider provider = StubLlmProvider.answering("plain")) {
            assertNull(clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("q")), new LlmCallContext.Builder().agentType("test").build()).reasoning());
        }
    }

    @Test
    void complete_parses_a_fenced_tool_call_block_and_strips_it() throws Exception {
        String upstream = "Let me check that.\n"
                + "```tool_call\n[{\"name\":\"get_weather\",\"arguments\":{\"city\":\"Rome\"}}]\n```"
                + "<|stats|>{\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("weather?")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertTrue(completion.hasToolCall());
            assertEquals("get_weather", completion.toolCalls().get(0).toolId());
            assertEquals("Let me check that.", completion.text());
        }
    }

    @Test
    void complete_prefers_the_marker_form_for_parsing_but_strips_both_forms() throws Exception {
        String upstream = "Doing it."
                + "<tool_calls>[{\"name\":\"a\",\"arguments\":{\"x\":1}}]</tool_calls>"
                + "```tool_call\n[{\"name\":\"b\",\"arguments\":{\"y\":2}}]\n```"
                + "<|stats|>{\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("go")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals(1, completion.toolCalls().size(), "the marker form wins the parse");
            assertEquals("a", completion.toolCalls().get(0).toolId());
            assertEquals("Doing it.", completion.text(), "the fenced block is stripped anyway");
        }
    }

    @Test
    void complete_ignores_an_empty_tool_calls_block() throws Exception {
        String upstream = "no calls<tool_calls></tool_calls><|stats|>{\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("go")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertFalse(completion.hasToolCall());
            assertEquals("no calls", completion.text());
        }
    }

    @Test
    void complete_parses_the_legacy_stats_form() throws Exception {
        String upstream = "done here<stats>{\"prefill_tokens\":5,\"decode_tokens\":7}</stats>";

        try (StubLlmProvider provider = StubLlmProvider.answering(upstream)) {
            LlmCompletion completion = clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("go")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals("done here", completion.text());
            assertEquals(5, completion.promptTokens());
            assertEquals(7, completion.outputTokens());
            assertEquals("stop", completion.finishReason());
        }
    }

    @Test
    void complete_renders_unchanged_tool_call_history_identically_on_every_call() throws Exception {
        LlmMessage singleCall = LlmMessage.assistantToolCall(
                "call-1", "get_weather", "{\"city\":\"Milan\"}");
        LlmMessage batch = new LlmMessage("assistant_tool_calls",
                "[{\"id\":\"c1\",\"name\":\"a\",\"args\":\"{\\\"x\\\":1}\"},"
                        + "{\"id\":\"c2\",\"name\":\"b\",\"args\":\"{\\\"y\\\":2}\"}]",
                null, null);
        LlmCallContext context = new LlmCallContext.Builder().agentType("test").build();

        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            ChatJimmyLlmClient client = clientPointedAt(provider);
            // A second, value-equal copy of the single call: the rendered marker must not
            // depend on the message object, only on its contents.
            LlmMessage singleCallCopy = LlmMessage.assistantToolCall(
                    "call-1", "get_weather", "{\"city\":\"Milan\"}");

            client.complete(List.of(LlmMessage.user("q"), singleCall, batch), context);
            JsonNode firstBody = provider.nextRequest();
            client.complete(List.of(LlmMessage.user("q"), singleCallCopy, batch), context);
            JsonNode secondBody = provider.nextRequest();

            assertEquals(firstBody.path("messages"), secondBody.path("messages"));
            assertEquals("<tool_calls>"
                    + "[{\"name\":\"get_weather\",\"arguments\":{\"city\":\"Milan\"}}]"
                    + "</tool_calls>",
                    firstBody.path("messages").get(1).path("content").asText());
        }
    }

    @Test
    void complete_rethrows_malformed_tool_calls_batch_json_on_every_call() throws Exception {
        // A failed render must not be cached: the second call throws again instead of
        // replaying a stale (or empty) marker.
        LlmMessage badBatch = new LlmMessage("assistant_tool_calls", "not json at all", null, null);
        LlmCallContext context = new LlmCallContext.Builder().agentType("test").build();

        try (StubLlmProvider provider = StubLlmProvider.answering("ok")) {
            ChatJimmyLlmClient client = clientPointedAt(provider);
            assertThrows(IllegalArgumentException.class,
                    () -> client.complete(List.of(badBatch), context));
            assertThrows(IllegalArgumentException.class,
                    () -> client.complete(List.of(badBatch), context));
        }
    }

    @Test
    void stream_emits_text_tokens_and_drops_think_and_stats_spans() throws Exception {
        List<String> chunks = List.of(
                "<|think|>pondering",
                "...<|/think|>Hello, ",
                "world!",
                "<|stats|>{\"done_reason\":\"stop\"}",
                "<|/stats|>");

        try (StubLlmProvider provider = StubLlmProvider.streamingText(chunks, Duration.ofMillis(20))) {
            Flow.Publisher<String> publisher = clientPointedAt(provider).stream(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            List<String> received = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);

            publisher.subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(String item) { received.add(item); }
                @Override public void onError(Throwable throwable) { done.countDown(); }
                @Override public void onComplete() { done.countDown(); }
            });

            assertTrue(done.await(10, TimeUnit.SECONDS), "stream never completed");
            String all = String.join("", received);
            assertEquals("Hello, world!", all);
        }
    }

    @Test
    void stream_closes_a_think_span_whose_marker_splits_at_a_chunk_boundary() throws Exception {
        // The closing marker below starts 3 characters before the 3000-byte chunk boundary, so
        // the drain that sees the last chunk of the span must find the marker starting inside
        // the characters it had already scanned: the search resumes from
        // previousLength - (markerLength - 1), never from the end of the previous buffer.
        String response = "A" + THINK_START + "r".repeat(2987) + "<|/think|>"
                + "B" + "<|think|>x<|/think|>" + "C"
                + "<|stats|>{\"done_reason\":\"stop\"}<|/stats|>";
        assertEquals(2997, response.indexOf("<|/think|>"));

        try (StubLlmProvider provider = chunkedStreamingText(response, 1000)) {
            assertEquals("ABC", collectStream(clientPointedAt(provider).stream(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build())));
        }
    }

    @Test
    void stream_drops_long_think_spans_that_arrive_across_many_chunks() throws Exception {
        String longSpan = "reasoning ".repeat(9000);   // ~108 KB per span
        String response = "start " + THINK_START + longSpan + "<|/think|>"
                + "middle " + THINK_START + longSpan + "<|/think|>"
                + "end"
                + "<|stats|>{\"done_reason\":\"stop\"}<|/stats|>";

        try (StubLlmProvider provider = chunkedStreamingText(response, 8000)) {
            assertEquals("start middle end", collectStream(clientPointedAt(provider).stream(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build())));
        }
    }

    private static StubLlmProvider chunkedStreamingText(String body, int chunkSize) throws Exception {
        List<String> chunks = new ArrayList<>();
        for (int offset = 0; offset < body.length(); offset += chunkSize) {
            chunks.add(body.substring(offset, Math.min(offset + chunkSize, body.length())));
        }
        return StubLlmProvider.streamingText(chunks, Duration.ofMillis(5));
    }

    private static String collectStream(Flow.Publisher<String> publisher) throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(String item) { received.add(item); }
            @Override public void onError(Throwable throwable) { done.countDown(); }
            @Override public void onComplete() { done.countDown(); }
        });
        assertTrue(done.await(30, TimeUnit.SECONDS), "stream never completed");
        return String.join("", received);
    }

    @Test
    void requests_are_routed_through_the_configured_http_proxy() throws Exception {
        // The "proxy" here is StubLlmProvider answering unconditionally, which is enough to
        // prove the client actually dialled it: baseUrl below resolves to nothing on its own,
        // so a direct (non-proxied) request would never reach this reply.
        try (StubLlmProvider proxy = StubLlmProvider.answering("proxied reply")) {
            URI proxyUri = URI.create(proxy.baseUrl());
            ChatJimmyLlmClient client = ChatJimmyLlmClient.builder()
                    .baseUrl("http://chatjimmy-proxy-test.invalid:9999")
                    .proxy(proxyUri.getHost(), proxyUri.getPort())
                    .timeout(Duration.ofSeconds(10))
                    .build();

            LlmCompletion completion = client.complete(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals("proxied reply", completion.text());
        }
    }

    @Test
    void proxy_credentials_are_sent_as_basic_auth_after_the_407_challenge() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            String authHeader = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            if (authHeader == null) {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                exchange.sendResponseHeaders(407, -1);
                exchange.close();
                return;
            }
            String expected = "Basic " + Base64.getEncoder()
                    .encodeToString("proxyuser:proxypass".getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, authHeader);
            byte[] out = "authenticated reply".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        proxy.start();
        try {
            ChatJimmyLlmClient client = ChatJimmyLlmClient.builder()
                    .baseUrl("http://chatjimmy-proxy-test.invalid:9999")
                    .proxy("127.0.0.1", proxy.getAddress().getPort(), "proxyuser", "proxypass")
                    .timeout(Duration.ofSeconds(10))
                    .build();

            LlmCompletion completion = client.complete(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertEquals("authenticated reply", completion.text());
            assertTrue(requestCount.get() >= 2,
                    "expected a 407 challenge followed by an authenticated retry");
        } finally {
            proxy.stop(0);
        }
    }

    /** The four headers that carry a bare address; {@code Forwarded} is the structured one. */
    private static final List<String> BARE_IP_HEADERS =
            List.of("x-forwarded-for", "x-real-ip", "true-client-ip", "x-client-ip");

    private static ChatJimmyLlmClient rotatingClientPointedAt(StubLlmProvider provider) {
        return ChatJimmyLlmClient.builder()
                .baseUrl(provider.baseUrl())
                .modelName("llama3.1-8B")
                .timeout(Duration.ofSeconds(10))
                .rotateClientIpHeaders(true)
                .build();
    }

    private static void assertAllFiveHeadersCarryTheSameAddress(Map<String, List<String>> headers) {
        String address = null;
        for (String header : BARE_IP_HEADERS) {
            List<String> values = headers.get(header);
            assertNotNull(values, () -> header + " missing from " + headers.keySet());
            assertEquals(1, values.size(), () -> header + " sent more than once: " + values);
            if (address == null) address = values.get(0);
            else assertEquals(address, values.get(0),
                    () -> header + " disagrees with the other client-address headers");
        }
        String claimed = address;
        assertTrue(IpAddressObfuscator.usesKnownPrefix(claimed),
                () -> "header carries an address outside the pool: " + claimed);

        // RFC 7239's structured form wraps the same address rather than replacing it, so a
        // consumer reading either header sees one origin.
        assertEquals(List.of("for=" + claimed), headers.get("forwarded"));
    }

    @Test
    void client_ip_headers_are_absent_unless_rotation_is_asked_for() throws Exception {
        // The default is the whole point: turning the feature on must be a decision, so the
        // default client has to send no trace of it.
        try (StubLlmProvider provider = StubLlmProvider.answering("plain reply")) {
            clientPointedAt(provider).complete(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            Map<String, List<String>> headers = provider.nextRequestHeaders();
            for (String header : BARE_IP_HEADERS) {
                assertFalse(headers.containsKey(header), () -> header + " sent without rotation enabled");
            }
            assertFalse(headers.containsKey("forwarded"));
        }
    }

    @Test
    void complete_carries_one_rotated_address_on_all_five_headers() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("rotated reply")) {
            rotatingClientPointedAt(provider).complete(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            assertAllFiveHeadersCarryTheSameAddress(provider.nextRequestHeaders());
        }
    }

    @Test
    void consecutive_requests_rotate_the_address() throws Exception {
        try (StubLlmProvider provider = StubLlmProvider.answering("first")) {
            ChatJimmyLlmClient client = rotatingClientPointedAt(provider);
            for (int call = 0; call < 4; call++) {
                client.complete(
                        List.of(LlmMessage.user("hi")),
                        new LlmCallContext.Builder().agentType("test").build());
            }

            Set<String> seen = new HashSet<>();
            for (int call = 0; call < 4; call++) {
                seen.add(provider.nextRequestHeaders().get("x-forwarded-for").get(0));
            }
            // Regenerating per request is what stops one origin accumulating the whole burst's
            // rate-limit budget. A regression that hoisted generation to construction time would
            // still satisfy every other test here — this is the one that catches it.
            assertTrue(seen.size() > 1,
                    () -> "four consecutive requests all claimed the same origin: " + seen);
        }
    }

    @Test
    void stream_carries_the_headers_too() throws Exception {
        // The streaming path builds its own HttpRequest through the same baseRequest helper; this
        // is what keeps the two from drifting apart.
        try (StubLlmProvider provider = StubLlmProvider.streamingText(List.of("hello"), Duration.ofMillis(10))) {
            Flow.Publisher<String> publisher = rotatingClientPointedAt(provider).stream(
                    List.of(LlmMessage.user("hi")),
                    new LlmCallContext.Builder().agentType("test").build());

            CountDownLatch done = new CountDownLatch(1);
            publisher.subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(String item) { }
                @Override public void onError(Throwable throwable) { done.countDown(); }
                @Override public void onComplete() { done.countDown(); }
            });

            assertTrue(done.await(10, TimeUnit.SECONDS), "stream never completed");
            assertAllFiveHeadersCarryTheSameAddress(provider.nextRequestHeaders());
        }
    }

    @Test
    void list_models_carries_the_headers_too() throws Exception {
        // The catalogue call goes to the same upstream as the chat call. Leaving it unrotated
        // would advertise the real address moments after a rotated chat request.
        try (StubLlmProvider provider = StubLlmProvider.answering(
                "{\"data\":[{\"id\":\"llama3.1-8B\"}]}")) {
            List<String> models = rotatingClientPointedAt(provider).listModels();

            assertTrue(models.contains("llama3.1-8B"));
            assertAllFiveHeadersCarryTheSameAddress(provider.nextRequestHeaders());
        }
    }
}
