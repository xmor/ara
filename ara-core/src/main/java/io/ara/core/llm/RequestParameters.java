package io.ara.core.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one normalisation of {@link LlmProfile#requestParameters()}, shared with {@link
 * LlmCallContext} so the two cannot disagree on what an absent value is. Stateless; thread-safe.
 *
 * <p><b>Absent is {@code null}, never an empty map.</b> The profile is part of an agent's
 * content hash, where a {@code null} component is skipped and an empty map is written as
 * {@code {}}: normalising empty to {@code null} keeps the hash of every agent that never set
 * the field exactly what it was before the field existed.
 *
 * <p><b>JSON values only, checked here.</b> These values go to the wire as JSON and into the
 * hash, so anything else (a {@code java.time} value, a record) would either fail at the first
 * request, far from where it was set, or serialise to a shape that depends on the library.
 * Rejecting it when the profile is built puts the error where the mistake is.
 *
 * <p>The copy is deep and unmodifiable, so a caller that keeps mutating its own map cannot
 * change a profile already built. {@code Map.copyOf} is not used because it refuses JSON
 * {@code null} values, which a request body may legitimately carry.
 */
final class RequestParameters {

    private RequestParameters() {}

    /**
     * A deep, unmodifiable copy of {@code parameters}, or {@code null} when it is {@code null}
     * or empty.
     *
     * @throws IllegalArgumentException if a key is blank or a value is not JSON
     */
    static Map<String, Object> immutableOrNull(Map<String, Object> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return null;
        }
        return copyOfObject(parameters, "requestParameters");
    }

    private static Map<String, Object> copyOfObject(Map<?, ?> object, String path) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : object.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(path + ": every key must be a non-blank string, got '"
                        + entry.getKey() + "'");
            }
            copy.put(key, copyOfValue(entry.getValue(), path + "." + key));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object copyOfValue(Object value, String path) {
        return switch (value) {
            case null -> null;
            case String s -> s;
            case Number n -> n;
            case Boolean b -> b;
            case Map<?, ?> map -> copyOfObject(map, path);
            case List<?> list -> {
                List<Object> copy = new ArrayList<>(list.size());
                for (int i = 0; i < list.size(); i++) {
                    copy.add(copyOfValue(list.get(i), path + "[" + i + "]"));
                }
                yield Collections.unmodifiableList(copy);
            }
            default -> throw new IllegalArgumentException(path + ": " + value.getClass().getSimpleName()
                    + " is not a JSON value; use strings, numbers, booleans, null, maps and lists");
        };
    }
}
