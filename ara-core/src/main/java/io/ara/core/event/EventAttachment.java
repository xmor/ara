package io.ara.core.event;

import java.util.Objects;

/**
 * A file carried by an {@link AraEvent}, such as a mail attachment.
 *
 * <p>The bytes travel with the event rather than as a {@code MediaRef} because the event is
 * produced before anything decides which agent will read it: the dispatcher is what puts them in
 * the runtime's media store, for the one run that needs them, and removes them afterwards.
 *
 * <p>Immutable in its fields; the {@code content} array is shared, not copied, to avoid doubling
 * every attachment in memory. Nobody may write into it. Like any record holding an array,
 * {@code equals} compares the array by reference.
 *
 * @param name     the file name as the producer gave it, never blank
 * @param mimeType the declared type, e.g. {@code application/pdf}, never blank
 * @param content  the bytes
 */
public record EventAttachment(String name, String mimeType, byte[] content) {

    public EventAttachment {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(mimeType, "mimeType must not be null");
        Objects.requireNonNull(content, "content must not be null");
        if (name.isBlank()) throw new IllegalArgumentException("name must not be blank");
        if (mimeType.isBlank()) throw new IllegalArgumentException("mimeType must not be blank");
    }

    public long sizeBytes() {
        return content.length;
    }
}
