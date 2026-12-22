package io.ara.runtime.llm;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link LoggingLlmClient} retains and emits, at each log level.
 *
 * <p>The property under test on the stream path: a response is buffered only while the log
 * line is wanted, and only as far as the log line shows — a long response must not sit in
 * memory for the whole stream (and a second full copy of it must not be made at completion),
 * and nothing at all when INFO is disabled. The appender captures the events; the levels are
 * set per test and restored, so the tests hold whatever the surrounding logback default is.
 */
class LoggingLlmClientTest {

    private static final Logger TARGET =
            (Logger) LoggerFactory.getLogger(LoggingLlmClient.class);

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void attachAppender() {
        appender.start();
        TARGET.addAppender(appender);
        previousLevel = TARGET.getLevel();
    }

    @AfterEach
    void detachAppender() {
        TARGET.setLevel(previousLevel);
        TARGET.detachAppender(appender);
        appender.stop();
    }

    // ── Stream: what is retained, at each level ──────────────────────────────

    @Test
    void stream_is_a_pure_pass_through_when_info_is_disabled() throws Exception {
        TARGET.setLevel(Level.WARN);
        LoggingLlmClient client = new LoggingLlmClient(
                new StreamDelegate(List.of("Hel", "lo ", "wor", "ld"), null), 100);

        // The cast disambiguates from the deprecated AgentConfig overload, and exercises the
        // context-less path, where the client's own maxChars applies.
        List<String> received = collect(client.stream(List.of(LlmMessage.user("hi")), (LlmCallContext) null));

        assertEquals(List.of("Hel", "lo ", "wor", "ld"), received, "every token still reaches the caller");
        assertTrue(appender.list.isEmpty(), "no log line at all when INFO is disabled");
    }

    @Test
    void stream_response_log_holds_no_more_than_the_truncated_head() throws Exception {
        TARGET.setLevel(Level.INFO);
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 10; i++) tokens.add("a".repeat(1000));
        LoggingLlmClient client = new LoggingLlmClient(new StreamDelegate(tokens, null), 6);
        LlmCallContext context = new LlmCallContext.Builder().agentType("test").logLlmIoMaxChars(6).build();

        List<String> received = collect(client.stream(List.of(LlmMessage.user("hi")), context));

        assertEquals(10, received.size(), "the truncation is the log's, not the stream's");
        assertEquals("LLM RESPONSE (stream) text=aaaaaa…[+9994]",
                appender.list.stream()
                        .filter(e -> e.getFormattedMessage().startsWith("LLM RESPONSE (stream)"))
                        .findFirst().orElseThrow().getFormattedMessage());
    }

    @Test
    void stream_response_log_keeps_a_short_response_whole() throws Exception {
        TARGET.setLevel(Level.INFO);
        LoggingLlmClient client = new LoggingLlmClient(
                new StreamDelegate(List.of("hello", " world"), null), 100);
        LlmCallContext context = new LlmCallContext.Builder().agentType("test").logLlmIoMaxChars(100).build();

        collect(client.stream(List.of(LlmMessage.user("hi")), context));

        assertEquals("LLM RESPONSE (stream) text=hello world",
                appender.list.stream()
                        .filter(e -> e.getFormattedMessage().startsWith("LLM RESPONSE (stream)"))
                        .findFirst().orElseThrow().getFormattedMessage());
    }

    @Test
    void stream_error_log_reports_the_chars_seen_so_far() throws Exception {
        // INFO disabled on purpose: this is the pass-through path, where the character count
        // is the only state kept per token.
        TARGET.setLevel(Level.WARN);
        RuntimeException boom = new RuntimeException("boom");
        LoggingLlmClient client = new LoggingLlmClient(
                new StreamDelegate(List.of("ab", "cd", "ef"), boom), 100);
        LlmCallContext context = new LlmCallContext.Builder().agentType("test").logLlmIoMaxChars(100).build();

        collect(client.stream(List.of(LlmMessage.user("hi")), context));

        assertEquals("LLM STREAM ERROR after 6 chars: java.lang.RuntimeException: boom",
                appender.list.stream().filter(e -> e.getLevel() == Level.WARN)
                        .findFirst().orElseThrow().getFormattedMessage());
    }

    // ── Complete: the pre-existing behaviour stays ───────────────────────────

    @Test
    void complete_logs_request_and_response_truncated_at_info() {
        TARGET.setLevel(Level.INFO);
        LoggingLlmClient client = new LoggingLlmClient(
                new CompleteDelegate(new LlmCompletion("world answer", 3, 2, "stop", null)), 5);

        client.complete(List.of(LlmMessage.user("hello world, this is long")),
                new LlmCallContext.Builder().agentType("test").logLlmIoMaxChars(5).build());

        String logged = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertTrue(logged.contains("LLM REQUEST [1 messages]"));
        assertTrue(logged.contains("[user] hello…[+20]"), "the request truncates per message");
        assertTrue(logged.contains("LLM RESPONSE text=world…[+7] finishReason=stop promptTokens=3 outputTokens=2"));
    }

    @Test
    void complete_logs_nothing_when_info_is_disabled() {
        TARGET.setLevel(Level.WARN);
        LoggingLlmClient client = new LoggingLlmClient(
                new CompleteDelegate(new LlmCompletion("answer", 1, 1, "stop", null)), 5);

        LlmCompletion completion = client.complete(List.of(LlmMessage.user("hi")),
                new LlmCallContext.Builder().agentType("test").build());

        assertEquals("answer", completion.text(), "the completion is returned untouched");
        assertTrue(appender.list.isEmpty());
    }

    // ── Stubs ────────────────────────────────────────────────────────────────

    /** A delegate whose stream emits its tokens in order on the calling thread, then completes
     *  (or fails) — deterministic, no thread of its own. */
    private static final class StreamDelegate implements LlmClient {
        private final List<String> tokens;
        private final RuntimeException failure;

        StreamDelegate(List<String> tokens, RuntimeException failure) {
            this.tokens = tokens;
            this.failure = failure;
        }

        @Override
        public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            throw new UnsupportedOperationException("this delegate only streams");
        }

        @Override
        public Flow.Publisher<String> stream(List<LlmMessage> messages, LlmCallContext context) {
            return subscriber -> {
                final int[] i = {0};
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                        long left = n;
                        while (left-- > 0 && i[0] < tokens.size()) {
                            subscriber.onNext(tokens.get(i[0]++));
                        }
                        if (i[0] >= tokens.size()) {
                            if (failure != null) {
                                subscriber.onError(failure);
                            } else {
                                subscriber.onComplete();
                            }
                        }
                    }

                    @Override
                    public void cancel() { }
                });
            };
        }

        @Override
        public String providerId() { return "stream-test"; }
    }

    private static final class CompleteDelegate implements LlmClient {
        private final LlmCompletion completion;

        CompleteDelegate(LlmCompletion completion) {
            this.completion = completion;
        }

        @Override
        public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            return completion;
        }

        @Override
        public String providerId() { return "complete-test"; }
    }

    private static List<String> collect(Flow.Publisher<String> publisher) throws InterruptedException {
        List<String> received = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(String item) { received.add(item); }
            @Override public void onError(Throwable t) { done.countDown(); }
            @Override public void onComplete() { done.countDown(); }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS), "the stream neither completed nor failed");
        return received;
    }
}
