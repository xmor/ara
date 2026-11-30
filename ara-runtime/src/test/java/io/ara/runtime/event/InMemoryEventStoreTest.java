package io.ara.runtime.event;

import io.ara.core.agent.AgentResponse;
import io.ara.core.common.AgentId;
import io.ara.core.event.AraEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static io.ara.runtime.event.EventFixtures.mail;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryEventStoreTest {

    private static final AgentResponse DONE = AgentResponse.failure("x", AgentId.of("a"), "any", Duration.ZERO);

    @Test
    void anEventIsStoredOnceAndKeptUntilEveryDeliveryIsDone() {
        InMemoryEventStore store = new InMemoryEventStore(10);
        AraEvent event = mail("1", "a@x", "s", "");

        assertTrue(store.store(event, List.of("t1", "t2")));
        assertFalse(store.store(event, List.of("t1")));
        assertEquals(2, store.pending().size());

        store.completed(event, "t1", DONE);
        assertEquals(List.of("t2"), store.pending().stream().map(EventStore.PendingDelivery::triggerId).toList());

        store.completed(event, "t2", DONE);
        assertTrue(store.pending().isEmpty());
        assertFalse(store.store(event, List.of("t1")), "the key is still remembered once done");
    }

    @Test
    void anEventNobodyWantedIsStillRemembered() {
        InMemoryEventStore store = new InMemoryEventStore(10);
        assertTrue(store.store(mail("1", "a@x", "s", ""), List.of()));
        assertFalse(store.store(mail("1", "a@x", "s", ""), List.of()));
    }

    @Test
    void onlyTheMostRecentKeysAreRemembered() {
        InMemoryEventStore store = new InMemoryEventStore(2);
        store.store(mail("1", "a@x", "s", ""), List.of());
        store.store(mail("2", "a@x", "s", ""), List.of());
        store.store(mail("3", "a@x", "s", ""), List.of());

        assertTrue(store.store(mail("1", "a@x", "s", ""), List.of()), "the oldest key was forgotten");
        assertFalse(store.store(mail("3", "a@x", "s", ""), List.of()));
    }

    @Test
    void completingAnUnknownDeliveryIsHarmless() {
        InMemoryEventStore store = new InMemoryEventStore(2);
        store.completed(mail("9", "a@x", "s", ""), "t", DONE);
        assertTrue(store.pending().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new InMemoryEventStore(0));
    }
}
