package io.ara.runtime.event;

import io.ara.core.event.AraEvent;
import io.ara.core.event.EventFilter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.ara.runtime.event.EventFixtures.mail;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventFiltersTest {

    private final AraEvent event = mail("1", "anna@example.com", "Invoice 42", "body");

    @Test
    void exactMatchesTheNamedAttribute() {
        assertTrue(EventFilters.matches(new EventFilter.Exact("type", "ara.mail.received"), event));
        assertTrue(EventFilters.matches(new EventFilter.Exact("source", "ara://mail/support"), event));
        assertFalse(EventFilters.matches(new EventFilter.Exact("subject", "Invoice"), event));
    }

    @Test
    void prefixMatchesTheStartOfTheValue() {
        assertTrue(EventFilters.matches(new EventFilter.Prefix("type", "ara.mail."), event));
        assertTrue(EventFilters.matches(new EventFilter.Prefix("subject", "Invoice"), event));
        assertFalse(EventFilters.matches(new EventFilter.Prefix("type", "ara.schedule."), event));
    }

    @Test
    void dataPathsReachNestedValues() {
        assertTrue(EventFilters.matches(new EventFilter.Exact("data.from", "anna@example.com"), event));
        assertTrue(EventFilters.matches(new EventFilter.Exact("data.headers.priority", "high"), event));
    }

    @Test
    void aMissingDataValueNeverMatches() {
        assertFalse(EventFilters.matches(new EventFilter.Exact("data.to", ""), event));
        assertFalse(EventFilters.matches(new EventFilter.Prefix("data.headers.missing", ""), event));
    }

    @Test
    void allRequiresEveryRuleAndAnEmptyAllMatchesEverything() {
        EventFilter both = new EventFilter.All(List.of(
                new EventFilter.Prefix("type", "ara.mail."),
                new EventFilter.Exact("data.from", "anna@example.com")));
        EventFilter wrongSender = new EventFilter.All(List.of(
                new EventFilter.Prefix("type", "ara.mail."),
                new EventFilter.Exact("data.from", "bob@example.com")));
        assertTrue(EventFilters.matches(both, event));
        assertFalse(EventFilters.matches(wrongSender, event));
        assertTrue(EventFilters.matches(EventFilter.ANY, event));
    }

    @Test
    void aNonTextDataValueIsComparedAsJson() {
        assertEquals("{\"priority\":\"high\"}", EventFilters.attribute(event, "data.headers").orElseThrow());
    }

    @Test
    void anUnknownAttributeIsRejectedWhenTheRuleIsBuilt() {
        assertThrows(IllegalArgumentException.class, () -> new EventFilter.Exact("sender", "x"));
        assertThrows(IllegalArgumentException.class, () -> new EventFilter.Prefix("data.", "x"));
    }
}
