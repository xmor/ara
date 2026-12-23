package io.ara.adapters.llm;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The encoded form of media — the Base64 or UTF-8 string an adapter is about to put on the wire
 * — kept per content digest so a repeated encoding is not paid again.
 *
 * <h2>Why it exists</h2>
 * <p>A ReAct run sends the whole history again at every iteration, attachments included, and the
 * adapter turns each attachment back into wire form by reading its bytes out of the
 * {@link io.ara.core.media.MediaStore} — a full clone, for the store's immutability contract —
 * and encoding them. A 10 MB PDF kept in context across a 15-iteration run would thus cost a
 * 10 MB clone and a ~13 MB Base64 string on <em>every one</em> of those calls, all discarded
 * after the request is sent. That is wasted work: a stored reference's {@code mediaId} is the
 * SHA-256 digest of its bytes, so the encoding of a given key is a pure function of it — the
 * same document encodes to the same string forever, in any store, on any run.
 *
 * <h2>What is held, and why a string</h2>
 * <p>The encoded string, not the raw bytes: the string is exactly what is sent, it is immutable
 * in Java (a cached {@code byte[]} would have to be cloned back out on every hit, undoing half
 * the saving), and skipping the encode itself is the point. External (URI-backed) references
 * never reach this cache — they are handed to the provider as URIs — and neither do derived ids
 * (a PDF page {@code <digest>#p1}, a fitted copy {@code <digest>#fit}): they are named after
 * their original, but their bytes depend on the client that made them, so the caller keeps
 * them out and every key here is a content digest.
 *
 * <p>The key carries the encoding alongside the digest ({@code "b64:"} / {@code "text:"}): the
 * same bytes attached under two media types would otherwise share one entry, and the two
 * encodings of the same digest differ.
 *
 * <h2>Scope and bound</h2>
 * <p>Process-wide and shared by every adapter and run, for the same reason
 * {@code ToolConversionUtils}'s tool-spec cache is: the value is a pure function of a stable
 * key. It is bounded by the <em>characters</em> it holds, not by entry count: a single 10 MB
 * PDF must not be evicted by twenty 200 KB images. One payload that alone exceeds the budget is
 * encoded each time rather than held — the same rule as {@code PdfAsImagesLlmClient}'s
 * rendered-page budget, which this mirrors in structure as well.
 *
 * <p>A {@code MediaStore.delete} that lands after a put is not propagated: the deleted
 * payload's encoding can linger until the LRU evicts it, which the budget bounds.
 *
 * <h2>Thread safety</h2>
 * <p>Every method is safe for concurrent use. The map and its byte counter are guarded by the
 * map itself; the encode (store read + Base64/UTF-8) runs <em>outside</em> the lock, so a
 * multi-MB payload never holds the cache up while it is being produced — at the cost that two
 * threads racing on one cold key both encode it and the last put wins. Both values are
 * identical, so the race is duplicated work, never wrong data.
 */
final class MediaEncodingCache {

    private final long budgetBytes;
    /** Access-ordered: the least recently used encoding is the first to go. Guarded by itself. */
    private final Map<String, String> byKey = new LinkedHashMap<>(16, 0.75f, true);
    private long heldBytes;

    /**
     * @param budgetBytes how much encoded media is kept between calls; the weight of an entry
     *                    is the length of its string (its byte count for Base64, which is
     *                    all-ASCII; for decoded text it is within a factor of two of it)
     */
    MediaEncodingCache(long budgetBytes) {
        if (budgetBytes < 0) {
            throw new IllegalArgumentException("budgetBytes must not be negative: " + budgetBytes);
        }
        this.budgetBytes = budgetBytes;
    }

    /**
     * The cached encoding of {@code key}, or its computation when absent. The store read and the
     * encode run outside the lock, so a big payload is never produced while holding the cache up.
     *
     * @param key    a content digest, prefixed with the encoding it feeds ({@code "b64:"} or
     *               {@code "text:"})
     * @param encode  the resolution of the digest back to bytes plus its encoding
     */
    String getOrCompute(String key, Supplier<String> encode) {
        synchronized (byKey) {
            String hit = byKey.get(key);
            if (hit != null) {
                return hit;   // the access-ordered get also moves it to the most recently used end
            }
        }
        String value = encode.get();
        if (value.length() > budgetBytes) {
            return value;   // it alone does not fit: encode it each time rather than evict the cache or hold more than was allowed
        }
        synchronized (byKey) {
            String previous = byKey.put(key, value);
            heldBytes += value.length() - (previous != null ? previous.length() : 0);
            var it = byKey.entrySet().iterator();
            while (heldBytes > budgetBytes && it.hasNext()) {
                Map.Entry<String, String> eldest = it.next();
                if (eldest.getKey().equals(key)) {
                    continue;   // never drop what was just added
                }
                heldBytes -= eldest.getValue().length();
                it.remove();
            }
        }
        return value;
    }

    /** How much encoded media is held right now (for tests and diagnostics). */
    long cachedBytes() {
        synchronized (byKey) {
            return heldBytes;
        }
    }
}
