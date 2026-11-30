package io.ara.runtime.event;

import com.fasterxml.jackson.databind.JsonNode;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventFilter;

import java.util.Optional;

/**
 * Evaluates an {@link EventFilter} against an {@link AraEvent}.
 *
 * <p>Kept out of the filter records themselves so that {@code ara-core} stays a set of plain
 * descriptions; the one place that knows how an attribute is read is {@link #attribute}, which
 * {@link EventInputs} uses too, so a filter and a template always agree on what
 * {@code data.from} means.
 *
 * <p>Thread-safe; stateless.
 */
public final class EventFilters {

    private EventFilters() {}

    /** Whether {@code event} satisfies {@code filter}. */
    public static boolean matches(EventFilter filter, AraEvent event) {
        return switch (filter) {
            case EventFilter.Exact exact -> attribute(event, exact.attribute())
                    .map(exact.value()::equals)
                    .orElse(false);
            case EventFilter.Prefix prefix -> attribute(event, prefix.attribute())
                    .map(value -> value.startsWith(prefix.value()))
                    .orElse(false);
            case EventFilter.All all -> all.filters().stream().allMatch(inner -> matches(inner, event));
        };
    }

    /**
     * Reads one attribute as text: {@code source}, {@code type}, {@code subject}, or
     * {@code data.<dotted.path>}. A data value that is not a JSON string is returned as its JSON
     * text ({@code 42}, {@code true}, {@code ["a","b"]}); a missing or null one is empty.
     */
    static Optional<String> attribute(AraEvent event, String name) {
        return switch (name) {
            case "source" -> Optional.of(event.source().toString());
            case "type" -> Optional.of(event.type());
            case "subject" -> Optional.of(event.subject());
            default -> name.startsWith("data.") ? dataValue(event.data(), name.substring("data.".length())) : Optional.empty();
        };
    }

    private static Optional<String> dataValue(JsonNode data, String dottedPath) {
        JsonNode node = data;
        for (String step : dottedPath.split("\\.")) {
            node = node.path(step);
        }
        if (node.isMissingNode() || node.isNull()) {
            return Optional.empty();
        }
        return Optional.of(node.isTextual() ? node.asText() : node.toString());
    }
}
