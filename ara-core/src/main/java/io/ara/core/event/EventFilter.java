package io.ara.core.event;

import java.util.List;
import java.util.Objects;

/**
 * Which events an {@link EventTrigger} reacts to.
 *
 * <p>An attribute is one of {@code source}, {@code type}, {@code subject}, or
 * {@code data.<path>} — a dotted path into the event's JSON data, e.g. {@code data.from}.
 * The evaluation lives in the runtime ({@code EventFilters}); this type only describes the rule,
 * so a rule can be stored and read back as plain data.
 *
 * <p>Deliberately small: equality, prefix and a conjunction cover "the events of this source",
 * "every mail" ({@code type} prefix) and "mail from this sender". Suffix, negation, disjunction
 * and numeric comparisons are what EventBridge and Knative offer next; none has a caller yet,
 * and each one added here is one every stored rule format has to carry forever. Being sealed,
 * a new kind of rule is a compile error at every evaluator until it is handled.
 *
 * <p>Immutable.
 */
public sealed interface EventFilter permits EventFilter.Exact, EventFilter.Prefix, EventFilter.All {

    /** Matches every event. */
    EventFilter ANY = new All(List.of());

    /** The attribute equals {@code value}. An absent attribute never matches. */
    record Exact(String attribute, String value) implements EventFilter {
        public Exact {
            requireAttribute(attribute);
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    /** The attribute starts with {@code value}. An absent attribute never matches. */
    record Prefix(String attribute, String value) implements EventFilter {
        public Prefix {
            requireAttribute(attribute);
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    /** Every rule matches; with no rules at all, the event matches. */
    record All(List<EventFilter> filters) implements EventFilter {
        public All {
            filters = List.copyOf(Objects.requireNonNull(filters, "filters must not be null"));
        }
    }

    private static void requireAttribute(String attribute) {
        Objects.requireNonNull(attribute, "attribute must not be null");
        boolean known = attribute.equals("source") || attribute.equals("type") || attribute.equals("subject")
                || (attribute.startsWith("data.") && attribute.length() > "data.".length());
        if (!known) {
            throw new IllegalArgumentException(
                    "unknown event attribute '" + attribute + "': use source, type, subject or data.<path>");
        }
    }
}
