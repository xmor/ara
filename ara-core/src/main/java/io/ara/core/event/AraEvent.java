package io.ara.core.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Something that happened outside an agent and that may start one: a new mail in a mailbox,
 * a schedule's tick, and later a webhook call or a file dropped in a folder.
 *
 * <p>The attribute names follow CloudEvents ({@code id}, {@code source}, {@code type},
 * {@code time}, {@code subject}, {@code data}), the CNCF envelope most event brokers already
 * speak, so an adapter to that format is a field-for-field copy. The SDK itself is not used:
 * the core depends on Jackson only, and CloudEvents' extension mechanism, binary encodings and
 * protocol bindings have no consumer here. Two fields are ARA's own: {@code text}, the
 * free-form content an agent reads (a mail body), and {@code attachments}, the files that travel
 * with it — CloudEvents carries a single {@code data} payload and leaves both to the producer.
 *
 * <p><b>Identity.</b> As in CloudEvents, an event is identified by {@code source} and {@code id}
 * together: two mailboxes may both produce an event {@code "INBOX/7/42"}. {@link #key()} is that
 * pair as a single string, the form deduplication and storage use.
 *
 * <p><b>Untrusted content.</b> {@code text}, {@code data} and the attachments come from outside
 * the system: whoever renders them into an agent's input must mark them as data, never as
 * instructions.
 *
 * <p>Immutable, apart from the attachment byte arrays, which are shared, not copied — see
 * {@link EventAttachment}.
 *
 * @param id          identifier of the event within its source, never blank
 * @param source      where the event comes from, e.g. {@code ara://mail/support}
 * @param type        what happened, dotted and reverse-DNS-like, e.g. {@code ara.mail.received}
 * @param time        when it happened, as reported by the source
 * @param subject     what the event is about, one human-readable line; may be empty, never null
 * @param data        structured details, a JSON object; an empty object when there are none
 * @param text        free-form content for the agent; may be empty, never null
 * @param attachments files carried by the event; may be empty, never null
 */
public record AraEvent(
        String id,
        URI source,
        String type,
        Instant time,
        String subject,
        JsonNode data,
        String text,
        List<EventAttachment> attachments
) {

    public AraEvent {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(source, "source must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(time, "time must not be null");
        if (id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        if (type.isBlank()) throw new IllegalArgumentException("type must not be blank");
        subject = subject == null ? "" : subject;
        data = data == null ? JsonNodeFactory.instance.objectNode() : data;
        text = text == null ? "" : text;
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    /** An event with no subject, data, text or attachments: a bare signal such as a tick. */
    public static AraEvent signal(URI source, String id, String type, Instant time) {
        return new AraEvent(id, source, type, time, "", null, "", List.of());
    }

    /** The event's identity, {@code source} and {@code id} joined: unique across all sources. */
    public String key() {
        return source + "#" + id;
    }

    /** The same event without its attachments, e.g. once they have been handed to a media store. */
    public AraEvent withoutAttachments() {
        return attachments.isEmpty() ? this : new AraEvent(id, source, type, time, subject, data, text, List.of());
    }

    /** The same event with different text and attachments, e.g. after a policy converted some files to text. */
    public AraEvent withContent(String newText, List<EventAttachment> newAttachments) {
        return new AraEvent(id, source, type, time, subject, data, newText, newAttachments);
    }
}
