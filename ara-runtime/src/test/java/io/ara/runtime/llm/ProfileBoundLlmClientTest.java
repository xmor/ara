package io.ara.runtime.llm;

import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.ReasoningEffort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A fallback receives the options of its own profile, never the primary's, and a value the caller
 * set for one call survives.
 */
class ProfileBoundLlmClientTest {

    /** Answers every call and remembers the context it was given. */
    static final class RecordingClient implements LlmClient {
        final AtomicReference<LlmCallContext> seen = new AtomicReference<>();
        private final String id;

        RecordingClient(String id) { this.id = id; }

        @Override public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            seen.set(context);
            return new LlmCompletion("ok-" + id, 1, 1, "stop", null);
        }

        @Override public String providerId() { return id; }
    }

    private static final Map<String, Object> QWEN_LOW =
            Map.of("chat_template_kwargs", Map.of("reasoning_effort", "low"));

    private static final LlmProfile PRIMARY = LlmProfile.builder().transportId("qwen")
            .temperature(0.0).topP(0.9).reasoningEffort(ReasoningEffort.NONE).requestParameters(QWEN_LOW).build();

    /** The context a strategy builds: the primary profile's options. */
    private static LlmCallContext primaryContext() {
        return new LlmCallContext.Builder().temperature(0.0).topP(0.9)
                .reasoningEffort(ReasoningEffort.NONE).requestParameters(QWEN_LOW).build();
    }

    private static LlmCallContext callThroughFallback(LlmProfile fallback, LlmCallContext context) {
        RecordingClient model = new RecordingClient("fallback");
        LlmClient bound = ProfileBoundLlmClient.bind(model, PRIMARY, fallback);
        bound.complete(List.of(LlmMessage.user("hi")), context);
        return model.seen.get();
    }

    @Test
    void aFallbackThatSetNothing_receivesNothing() {
        LlmCallContext seen = callThroughFallback(LlmProfile.of("gpt-oss"), primaryContext());

        assertNull(seen.temperature());
        assertNull(seen.topP());
        assertNull(seen.reasoningEffort());
        assertNull(seen.requestParameters(), "Qwen's chat_template_kwargs never reach another model");
    }

    @Test
    void aFallback_receivesItsOwnOptions() {
        Map<String, Object> ownFields = Map.of("service_tier", "flex");
        LlmProfile fallback = LlmProfile.builder().transportId("gpt-oss").temperature(1.0)
                .reasoningEffort(ReasoningEffort.HIGH).returnReasoning(true).requestParameters(ownFields).build();

        LlmCallContext seen = callThroughFallback(fallback, primaryContext());

        assertEquals(1.0, seen.temperature());
        assertEquals(ReasoningEffort.HIGH, seen.reasoningEffort());
        assertEquals(Boolean.TRUE, seen.returnReasoning());
        assertEquals(ownFields, seen.requestParameters());
    }

    @Test
    void aValueSetForThisCall_isTheCallersAndSurvives() {
        LlmCallContext context = primaryContext().withReasoningEffort(ReasoningEffort.LOW).withTemperature(0.7);

        LlmCallContext seen = callThroughFallback(LlmProfile.of("gpt-oss"), context);

        assertEquals(ReasoningEffort.LOW, seen.reasoningEffort(), "differs from the primary's: set on purpose");
        assertEquals(0.7, seen.temperature(), "the per-call override lives in a field of its own");
    }

    @Test
    void whatIsNotAProfileOption_isLeftAlone() {
        LlmCallContext context = new LlmCallContext.Builder().maxOutputTokens(123).sessionId("s").seed(7)
                .outputJsonSchema("{}").nativeJsonSchema(true).build();

        LlmCallContext seen = callThroughFallback(LlmProfile.of("gpt-oss"), context);

        assertEquals(123, seen.maxOutputTokens());
        assertEquals("s", seen.sessionId());
        assertEquals(7, seen.seed());
        assertEquals("{}", seen.outputJsonSchema());
        assertTrue(seen.nativeJsonSchema(), "decided once for the chain, with the prompt: the primary's holds");
    }

    @Test
    void theStream_isRewrittenToo() throws Exception {
        RecordingClient model = new RecordingClient("fallback");
        LlmClient bound = ProfileBoundLlmClient.bind(model, PRIMARY, LlmProfile.of("gpt-oss"));
        CountDownLatch done = new CountDownLatch(1);

        bound.stream(List.of(LlmMessage.user("hi")), primaryContext()).subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(String item) { }
            @Override public void onError(Throwable throwable) { done.countDown(); }
            @Override public void onComplete() { done.countDown(); }
        });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(model.seen.get().requestParameters());
    }

    @Test
    void bindToProfiles_leavesThePrimaryAsItIs_andBindsTheRest() {
        LlmClient primary = new RecordingClient("qwen");
        LlmClient fallback = new RecordingClient("gpt-oss");

        List<LlmClient> bound = ProfileBoundLlmClient.bindToProfiles(
                List.of(primary, fallback), List.of(PRIMARY, LlmProfile.of("gpt-oss")));

        assertSame(primary, bound.get(0), "the context already carries the primary's options");
        assertTrue(bound.get(1) instanceof ProfileBoundLlmClient);
        assertEquals("gpt-oss", bound.get(1).providerId(), "a decorator does not hide what it wraps");
    }

    @Test
    void bindToProfiles_wantsOneProfilePerClient() {
        assertThrows(IllegalArgumentException.class, () -> ProfileBoundLlmClient.bindToProfiles(
                List.of(new RecordingClient("a")), List.of(PRIMARY, LlmProfile.of("b"))));
    }
}
