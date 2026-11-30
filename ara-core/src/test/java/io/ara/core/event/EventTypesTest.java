package io.ara.core.event;

import io.ara.core.common.AgentId;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventTypesTest {

    private static final URI SOURCE = URI.create("ara://mail/support");
    private static final Instant TIME = Instant.parse("2026-11-30T10:00:00Z");

    @Test
    void anEventIsIdentifiedBySourceAndIdTogether() {
        AraEvent a = AraEvent.signal(SOURCE, "42", "ara.mail.received", TIME);
        AraEvent b = AraEvent.signal(URI.create("ara://mail/sales"), "42", "ara.mail.received", TIME);
        assertEquals("ara://mail/support#42", a.key());
        assertFalse(a.key().equals(b.key()));
    }

    @Test
    void absentOptionalPartsBecomeEmptyNeverNull() {
        AraEvent event = new AraEvent("1", SOURCE, "t", TIME, null, null, null, null);
        assertEquals("", event.subject());
        assertEquals("", event.text());
        assertTrue(event.data().isObject() && event.data().isEmpty());
        assertTrue(event.attachments().isEmpty());
    }

    @Test
    void requiredPartsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> AraEvent.signal(SOURCE, " ", "t", TIME));
        assertThrows(IllegalArgumentException.class, () -> AraEvent.signal(SOURCE, "1", "", TIME));
        assertThrows(NullPointerException.class, () -> AraEvent.signal(null, "1", "t", TIME));
        assertThrows(IllegalArgumentException.class, () -> new EventAttachment(" ", "a/b", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new EventAttachment("f", "", new byte[0]));
    }

    @Test
    void contentCanBeReplacedOrDropped() {
        EventAttachment file = new EventAttachment("a.pdf", "application/pdf", new byte[]{1, 2, 3});
        AraEvent event = new AraEvent("1", SOURCE, "t", TIME, "s", null, "body", List.of(file));
        assertEquals(3, file.sizeBytes());
        assertTrue(event.withoutAttachments().attachments().isEmpty());
        AraEvent plain = AraEvent.signal(SOURCE, "2", "t", TIME);
        assertSame(plain, plain.withoutAttachments());
        AraEvent rewritten = event.withContent("body + text of a.pdf", List.of());
        assertEquals("body + text of a.pdf", rewritten.text());
        assertEquals(event.key(), rewritten.key());
    }

    @Test
    void aTriggerValidatesItsDefinition() {
        EventTrigger trigger = new EventTrigger("t", EventFilter.ANY, AgentId.of("a"), "go", Duration.ofMinutes(1),
                EventTrigger.Concurrency.QUEUE, true);
        assertFalse(trigger.withActive(false).active());
        assertThrows(IllegalArgumentException.class, () -> new EventTrigger(" ", EventFilter.ANY, AgentId.of("a"),
                "go", null, EventTrigger.Concurrency.SKIP, true));
        assertThrows(IllegalArgumentException.class, () -> new EventTrigger("t", EventFilter.ANY, AgentId.of("a"),
                "go", Duration.ZERO, EventTrigger.Concurrency.SKIP, true));
    }

    @Test
    void filtersRejectUnknownAttributesAndCopyTheirRules() {
        assertThrows(IllegalArgumentException.class, () -> new EventFilter.Exact("from", "x"));
        assertThrows(NullPointerException.class, () -> new EventFilter.Prefix("type", null));
        java.util.ArrayList<EventFilter> rules = new java.util.ArrayList<>(List.of(new EventFilter.Exact("type", "t")));
        EventFilter.All all = new EventFilter.All(rules);
        rules.clear();
        assertEquals(1, all.filters().size());
        assertTrue(((EventFilter.All) EventFilter.ANY).filters().isEmpty());
    }
}
