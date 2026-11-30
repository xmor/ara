package io.ara.runtime.event;

import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgents;
import io.ara.core.common.AgentId;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventFilter;
import io.ara.core.event.EventSource;
import io.ara.core.event.EventTrigger;
import io.ara.core.media.MediaStore;
import io.ara.runtime.agent.AgentRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.ara.runtime.event.EventFixtures.mail;
import static io.ara.runtime.event.EventFixtures.trigger;
import static io.ara.runtime.event.EventFixtures.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalEventBrokerTest {

    private final AgentRegistry registry = new AgentRegistry();
    private final List<String> runs = new CopyOnWriteArrayList<>();
    private final TriggerDispatcher dispatcher = new TriggerDispatcher(registry, MediaStore.inMemory(), AttachmentPolicy.AS_IS);
    private final EventStore store = EventStore.inMemory();
    private final EventFixtures.Recorder recorder = new EventFixtures.Recorder();
    private final LocalEventBroker broker = new LocalEventBroker(dispatcher, store, recorder);

    @AfterEach
    void close() {
        broker.stop();
        dispatcher.close();
    }

    private void agent(String id) {
        registry.register(AraAgents.deterministic(AgentId.of(id), (AgentTask task) -> {
            runs.add(id);
            return "ok";
        }));
    }

    @Test
    void oneEventReachesEveryMatchingTriggerAndNoOther() throws Exception {
        agent("invoices");
        agent("everything");
        agent("ticks");
        broker.putTrigger(trigger("invoices", new EventFilter.Prefix("subject", "Invoice"), "invoices",
                EventTrigger.Concurrency.QUEUE));
        broker.putTrigger(trigger("all-mail", new EventFilter.Exact("type", "ara.mail.received"), "everything",
                EventTrigger.Concurrency.QUEUE));
        broker.putTrigger(trigger("ticks", new EventFilter.Exact("type", "ara.schedule.tick"), "ticks",
                EventTrigger.Concurrency.QUEUE));

        assertEquals(2, broker.publish(mail("1", "a@x", "Invoice 7", "")));

        waitFor(() -> recorder.completions.size() == 2);
        assertEquals(List.of("everything", "invoices"), runs.stream().sorted().toList());
        assertTrue(store.pending().isEmpty(), "both deliveries are closed in the store");
    }

    @Test
    void theSameEventIsDeliveredOnlyOnce() throws Exception {
        agent("reader");
        broker.putTrigger(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.QUEUE));

        assertEquals(1, broker.publish(mail("1", "a@x", "s", "")));
        assertEquals(0, broker.publish(mail("1", "a@x", "s", "")));

        waitFor(() -> runs.size() == 1);
        assertEquals(1, runs.size());
    }

    @Test
    void anInactiveTriggerMatchesNothing() {
        agent("reader");
        broker.putTrigger(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.QUEUE).withActive(false));

        assertEquals(0, broker.publish(mail("1", "a@x", "s", "")));
    }

    @Test
    void aPollStoresThenAcknowledgesThenRuns() throws Exception {
        agent("reader");
        broker.putTrigger(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.QUEUE));
        FakeSource source = new FakeSource(List.of(mail("1", "a@x", "one", ""), mail("2", "a@x", "two", "")));

        broker.putSource("mailbox", source);

        waitFor(() -> source.acknowledged.size() == 2 && runs.size() == 2);
        assertEquals(List.of("1", "2"), source.acknowledged);
        assertEquals(2, runs.size());
        assertEquals(0, broker.pollNow("mailbox"), "nothing new on the next poll");
    }

    @Test
    void anUnreachableSourceIsPolledAgainLater() throws Exception {
        FakeSource source = new FakeSource(List.of());
        source.failuresLeft = 1;

        broker.putSource("mailbox", source);

        waitFor(() -> source.polls >= 2);
        assertTrue(source.polls >= 2, "the failed poll did not cancel the next ones");
    }

    @Test
    void removingASourceClosesIt() {
        FakeSource source = new FakeSource(List.of());
        broker.putSource("mailbox", source);

        broker.removeSource("mailbox");

        assertTrue(source.closed);
        assertThrows(NoSuchElementException.class, () -> broker.pollNow("mailbox"));
        assertThrows(NoSuchElementException.class, () -> broker.removeSource("mailbox"));
    }

    @Test
    void interruptedDeliveriesRunAgainAndThoseWithoutATriggerAreClosed() throws Exception {
        agent("reader");
        store.store(mail("1", "a@x", "kept", ""), List.of("t"));
        store.store(mail("2", "a@x", "orphan", ""), List.of("gone"));
        broker.putTrigger(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.QUEUE));

        assertEquals(1, broker.resumePending());

        waitFor(() -> runs.size() == 1);
        waitFor(() -> store.pending().isEmpty());
        assertTrue(store.pending().isEmpty());
    }

    @Test
    void removingATriggerStopsItsDeliveries() {
        agent("reader");
        broker.putTrigger(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.QUEUE));

        broker.removeTrigger("t");

        assertEquals(0, broker.publish(mail("1", "a@x", "s", "")));
        assertTrue(broker.trigger("t").isEmpty());
        assertThrows(NoSuchElementException.class, () -> broker.removeTrigger("t"));
    }

    @Test
    void aRedeliveryRunsTheEventAgainWhateverTheStoreRemembers() throws Exception {
        agent("reader");
        broker.putTrigger(trigger("t", new EventFilter.Exact("type", "never"), "reader", EventTrigger.Concurrency.QUEUE));
        AraEvent event = mail("1", "a@x", "s", "");
        store.store(event, List.of());

        assertTrue(broker.redeliver("t", event).get().isSuccess());
        assertEquals(List.of("reader"), runs);
        assertThrows(NoSuchElementException.class, () -> broker.redeliver("missing", event));
    }

    @Test
    void aSourceMustHaveAPositiveInterval() {
        FakeSource source = new FakeSource(List.of());
        source.interval = Duration.ZERO;
        assertThrows(IllegalArgumentException.class, () -> broker.putSource("bad", source));
    }

    /** A source that returns its events until acknowledged, as a mailbox returns unread mail. */
    private static final class FakeSource implements EventSource {
        private final List<AraEvent> unread;
        final List<String> acknowledged = new CopyOnWriteArrayList<>();
        volatile int polls;
        volatile int failuresLeft;
        volatile boolean closed;
        Duration interval = Duration.ofMillis(20);

        FakeSource(List<AraEvent> events) {
            this.unread = new CopyOnWriteArrayList<>(events);
        }

        @Override
        public List<AraEvent> poll() throws Exception {
            polls++;
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new java.io.IOException("connection refused");
            }
            return new ArrayList<>(unread);
        }

        @Override
        public void acknowledge(AraEvent event) {
            unread.remove(event);
            acknowledged.add(event.id());
        }

        @Override
        public Duration interval() {
            return interval;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
