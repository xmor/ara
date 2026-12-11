package io.ara.adapters.llm;

import com.sun.net.httpserver.HttpServer;
import io.ara.adapters.llm.anthropic.AnthropicLlmClient;
import io.ara.adapters.llm.mistral.MistralLlmClient;
import io.ara.adapters.llm.ollama.OllamaLlmClient;
import io.ara.adapters.llm.openai.OpenAiLlmClient;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.ReasoningEffort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What goes on the wire when a profile sets extra request fields: merged over the client's own,
 * nested objects included, on blocking and streaming calls; and refused by providers whose
 * requests take no such fields.
 */
class RequestParametersWireTest {

    private HttpServer server;
    private final AtomicReference<String> body = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private static final String OPENAI_REPLY = """
            {"id":"c","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    private static final String OPENAI_STREAM = """
            data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}

            data: [DONE]

            """;

    /** Serves {@code reply} with {@code contentType} to any request and remembers the last body. */
    private String serve(String reply, String contentType) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private String wire() {
        return body.get().replaceAll("\\s+", "");
    }

    /** A client whose deployment switched Qwen's thinking off and adds a gateway field of its own. */
    private static OpenAiLlmClient qwenClient(String base) {
        return OpenAiLlmClient.builder().apiKey("k").baseUrl(base + "/v1").modelName("m")
                .timeout(Duration.ofSeconds(10)).forceHttp1(true)
                .customParameters(Map.of("chat_template_kwargs", Map.of("enable_thinking", false), "route", "gpu-a"))
                .build();
    }

    private static LlmCallContext withParameters(Map<String, Object> parameters) {
        return new LlmCallContext.Builder().requestParameters(parameters).build();
    }

    private static void ask(LlmClient client, LlmCallContext context) {
        client.complete(List.of(LlmMessage.user("hi")), context);
    }

    @Test
    void openAi_mergesTheProfilesFieldsOverTheClients_keyByKey() throws Exception {
        OpenAiLlmClient client = qwenClient(serve(OPENAI_REPLY, "application/json"));

        ask(client, withParameters(Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"))));

        assertTrue(wire().contains("\"enable_thinking\":false"), "the client's nested field survives: " + body.get());
        assertTrue(wire().contains("\"reasoning_effort\":\"low\""), "next to the profile's: " + body.get());
        assertTrue(wire().contains("\"route\":\"gpu-a\""), "and so does its top-level one: " + body.get());
    }

    @Test
    void openAi_theProfileWins_whereBothSetTheSameKey() throws Exception {
        OpenAiLlmClient client = qwenClient(serve(OPENAI_REPLY, "application/json"));

        ask(client, withParameters(Map.of("chat_template_kwargs", Map.of("enable_thinking", true), "route", "gpu-b")));

        assertTrue(wire().contains("\"enable_thinking\":true"), body.get());
        assertTrue(wire().contains("\"route\":\"gpu-b\""), body.get());
        assertFalse(wire().contains("gpu-a"), body.get());
    }

    @Test
    void openAi_sendsTheFieldsAlongWithTheEffort() throws Exception {
        OpenAiLlmClient client = qwenClient(serve(OPENAI_REPLY, "application/json"));

        ask(client, new LlmCallContext.Builder().reasoningEffort(ReasoningEffort.HIGH)
                .requestParameters(Map.of("top_k", 20)).build());

        assertTrue(wire().contains("\"reasoning_effort\":\"high\""), body.get());
        assertTrue(wire().contains("\"top_k\":20"), body.get());
        assertTrue(wire().contains("\"enable_thinking\":false"), body.get());
    }

    @Test
    void openAi_aClientWithoutExtraFields_sendsJustTheProfiles() throws Exception {
        OpenAiLlmClient client = OpenAiLlmClient.builder().apiKey("k").baseUrl(serve(OPENAI_REPLY, "application/json") + "/v1")
                .modelName("m").timeout(Duration.ofSeconds(10)).forceHttp1(true).build();

        ask(client, withParameters(Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"))));

        assertTrue(wire().contains("\"chat_template_kwargs\":{\"reasoning_effort\":\"low\"}"), body.get());
    }

    @Test
    void openAi_theStreamCarriesTheMergedFieldsToo() throws Exception {
        OpenAiLlmClient client = qwenClient(serve(OPENAI_STREAM, "text/event-stream"));
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        client.stream(List.of(LlmMessage.user("hi")),
                withParameters(Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"))))
                .subscribe(new Flow.Subscriber<>() {
                    @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                    @Override public void onNext(String item) { }
                    @Override public void onError(Throwable throwable) { failure.set(throwable); done.countDown(); }
                    @Override public void onComplete() { done.countDown(); }
                });

        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertNull(failure.get());
        assertTrue(wire().contains("\"enable_thinking\":false"), body.get());
        assertTrue(wire().contains("\"reasoning_effort\":\"low\""), body.get());
    }

    // ── providers whose requests take no extra fields ──────────────────────────────────

    private static void assertRefusedBeforeSending(LlmClient client, AtomicReference<String> body) {
        LlmException error = assertThrows(LlmException.class, () -> ask(client, withParameters(Map.of("top_k", 20))));

        assertTrue(error.getMessage().contains("top_k"), error.getMessage());
        assertFalse(error.shouldFailover(), "a configuration error is not a reason to try another endpoint");
        assertNull(body.get(), "nothing reached the provider");
    }

    @Test
    void anthropic_refusesExtraFields() throws Exception {
        String base = serve("{}", "application/json");
        assertRefusedBeforeSending(AnthropicLlmClient.builder().apiKey("k").baseUrl(base + "/v1/").modelName("claude")
                .timeout(Duration.ofSeconds(10)).build(), body);
    }

    @Test
    void ollama_refusesExtraFields() throws Exception {
        String base = serve("{}", "application/json");
        assertRefusedBeforeSending(OllamaLlmClient.builder().baseUrl(base).modelName("qwen3")
                .timeout(Duration.ofSeconds(10)).build(), body);
    }

    @Test
    void mistral_refusesExtraFields() throws Exception {
        String base = serve("{}", "application/json");
        assertRefusedBeforeSending(MistralLlmClient.builder().apiKey("k").baseUrl(base + "/v1").modelName("mistral")
                .timeout(Duration.ofSeconds(10)).build(), body);
    }
}
