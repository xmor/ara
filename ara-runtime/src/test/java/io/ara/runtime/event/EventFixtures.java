package io.ara.runtime.event;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ara.core.agent.AgentResponse;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventAttachment;
import io.ara.core.event.EventFilter;
import io.ara.core.event.EventTrigger;
import io.ara.core.common.AgentId;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Events, triggers and a recording listener shared by the event tests. */
final class EventFixtures {

    static final URI MAILBOX = URI.create("ara://mail/support");

    private EventFixtures() {}

    /** A mail-like event from {@link #MAILBOX}. */
    static AraEvent mail(String id, String from, String subject, String body, EventAttachment... attachments) {
        ObjectNode data = JsonNodeFactory.instance.objectNode().put("from", from);
        data.putObject("headers").put("priority", "high");
        return new AraEvent(id, MAILBOX, "ara.mail.received", Instant.parse("2026-11-30T10:00:00Z"),
                subject, data, body, List.of(attachments));
    }

    static EventAttachment pdf(String name) {
        return new EventAttachment(name, "application/pdf", ("%PDF " + name).getBytes(StandardCharsets.UTF_8));
    }

    static EventTrigger trigger(String id, EventFilter filter, String agent, EventTrigger.Concurrency concurrency) {
        return new EventTrigger(id, filter, AgentId.of(agent), "Read: {event.subject}", null, concurrency, true);
    }

    static EventTrigger trigger(String id, String agent, Duration maxDuration) {
        return new EventTrigger(id, EventFilter.ANY, AgentId.of(agent), "Read: {event.subject}", maxDuration,
                EventTrigger.Concurrency.SKIP, true);
    }

    /** Records every callback, in order. Thread-safe. */
    static final class Recorder implements TriggerListener {
        final List<String> fires = new CopyOnWriteArrayList<>();
        final List<AgentResponse> completions = new CopyOnWriteArrayList<>();
        /** Every callback in arrival order, as {@code "fire t:1"} / {@code "complete t:1"}. */
        final List<String> order = new CopyOnWriteArrayList<>();

        @Override
        public void onFire(EventTrigger trigger, AraEvent event) {
            fires.add(trigger.id() + ":" + event.id());
            order.add("fire " + trigger.id() + ":" + event.id());
        }

        @Override
        public void onComplete(EventTrigger trigger, AraEvent event, AgentResponse response) {
            completions.add(response);
            order.add("complete " + trigger.id() + ":" + event.id());
        }

        long skipped() {
            return completions.stream()
                    .filter(r -> r.failureReasonOpt().orElse("").startsWith(TriggerDispatcher.SKIPPED))
                    .count();
        }
    }

    /** Polls {@code condition} until it holds or five seconds pass. */
    static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }
}
