package io.ara.runtime.llm;

import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Flow;

/**
 * {@link LlmClient} decorator that logs request messages and the response at INFO level.
 * Applied automatically by {@link io.ara.runtime.factory.DefaultLlmRouter} when
 * {@code LlmConfig.logIo()} is {@code true}.
 *
 * <p>Attachments are logged as name, type and size. Their bytes never reach this class — a
 * {@code MediaRef} carries none — which is why the log stays readable with a 2 MB PDF
 * attached, with no flag to turn media logging off.
 *
 * <h2>Cost when the log is not wanted</h2>
 * <p>When INFO is not enabled, a stream is a pure pass-through: no token is copied into a
 * buffer, only a character count runs along for the error log. The decision is made when the
 * stream starts — a subscriber that did not start accumulating cannot start midway — so a
 * log-level change takes effect from the next stream. When INFO is enabled, at most the first
 * {@code maxChars} characters of the response are kept: all the log line can show. A long
 * response used to sit in memory for the whole stream, only to have its tail discarded from
 * the log line, and a second full copy was made of it at completion before the truncation.
 */
public final class LoggingLlmClient extends DelegatingLlmClient {

    private static final Logger log = LoggerFactory.getLogger(LoggingLlmClient.class);

    private final int maxChars;

    public LoggingLlmClient(LlmClient delegate, int maxChars) {
        super(delegate);
        this.maxChars = maxChars;
    }

    @Override
    public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) throws LlmException {
        logRequest(messages, context != null ? context.logLlmIoMaxChars() : maxChars);
        LlmCompletion completion = delegate.complete(messages, context);
        logResponse(completion, context != null ? context.logLlmIoMaxChars() : maxChars);
        return completion;
    }

    @Override
    @SuppressWarnings("deprecation")
    public LlmCompletion complete(List<LlmMessage> messages, AgentConfig config) {
        logRequest(messages, maxChars);
        LlmCompletion completion = delegate.complete(messages, config);
        logResponse(completion, maxChars);
        return completion;
    }

    @Override
    public Flow.Publisher<String> stream(List<LlmMessage> messages, LlmCallContext context) {
        int chars = context != null ? context.logLlmIoMaxChars() : maxChars;
        logRequest(messages, chars);
        // Sampled once, at stream start: a subscriber that did not start accumulating cannot
        // start midway, so this is where "will the response be logged" is decided.
        boolean logResponse = log.isInfoEnabled();
        // Everything the log line can show: the configured truncation, or the whole response
        // when the caller asked for no truncation.
        int cap = chars > 0 ? chars : Integer.MAX_VALUE;
        Flow.Publisher<String> upstream = delegate.stream(messages, context);
        return subscriber -> upstream.subscribe(new Flow.Subscriber<>() {
            /**
             * The response so far, at most {@code cap} characters. Null when the response is
             * not logged at all — then this subscriber copies no token, and the only per-token
             * work is the length count below.
             */
            private final StringBuilder head = logResponse ? new StringBuilder() : null;
            /** Characters received so far: the "after N chars" of the error log and the "[+N]" of the truncated one. */
            private long seen;

            @Override public void onSubscribe(Flow.Subscription s) { subscriber.onSubscribe(s); }

            @Override public void onNext(String item) {
                if (head != null && head.length() < cap) {
                    int room = cap - head.length();
                    head.append(room >= item.length() ? item : item.substring(0, room));
                }
                seen += item.length();
                subscriber.onNext(item);
            }

            @Override public void onError(Throwable t) {
                log.warn("LLM STREAM ERROR after {} chars: {}", seen, t.toString());
                subscriber.onError(t);
            }

            @Override public void onComplete() {
                if (logResponse) {
                    log.info("LLM RESPONSE (stream) text={}", responseText(head, seen, chars));
                }
                subscriber.onComplete();
            }
        });
    }

    private void logRequest(List<LlmMessage> messages, int chars) {
        if (!log.isInfoEnabled()) return;
        StringBuilder sb = new StringBuilder("LLM REQUEST [").append(messages.size()).append(" messages]");
        for (LlmMessage m : messages) {
            sb.append("\n  [").append(m.role()).append("] ").append(truncate(m.content(), chars));
            for (var ref : m.media()) {
                sb.append("\n    + media ").append(ref.name())
                  .append(" (").append(ref.mimeType()).append(", ")
                  .append(ref.sizeBytes()).append(" bytes)");
            }
        }
        log.info("{}", sb);
    }

    private void logResponse(LlmCompletion c, int chars) {
        if (!log.isInfoEnabled()) return;
        log.info("LLM RESPONSE text={} finishReason={} promptTokens={} outputTokens={}",
                truncate(c.text(), chars), c.finishReason(), c.promptTokens(), c.outputTokens());
    }

    private static String truncate(String s, int maxChars) {
        if (s == null) return "<null>";
        if (maxChars <= 0 || s.length() <= maxChars) return s;
        return s.substring(0, maxChars) + "…[+" + (s.length() - maxChars) + "]";
    }

    /**
     * The streamed response as the log shows it, from the head the subscriber kept: the whole
     * text when it fits within {@code maxChars} (or no truncation was configured — the head
     * then holds all of it), otherwise the first {@code maxChars} characters plus a suffix
     * naming how many more were dropped. The head already holds exactly the part shown, so
     * this makes no copy of the rest of the response.
     */
    private static String responseText(StringBuilder head, long seen, int maxChars) {
        String text = head.toString();
        if (maxChars <= 0 || seen <= maxChars) {
            return text;
        }
        return text + "…[+" + (seen - maxChars) + "]";
    }
}
