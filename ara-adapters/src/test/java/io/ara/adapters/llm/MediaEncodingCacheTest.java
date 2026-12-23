package io.ara.adapters.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaResolver;
import io.ara.core.media.MediaStore;
import io.ara.core.media.MediaTypes;
import io.ara.core.media.MediaTypes.MediaKind;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/**
 * The encoded-media cache at the last step of the media path: the bytes a provider request
 * carries must not be read out of the store and re-encoded on every call that repeats an
 * attachment — a ReAct run repeats its history at every iteration.
 *
 * <p>Two layers are exercised. The wiring tests go through
 * {@link ToolConversionUtils#toNativeAwareChatMessages} with a resolver that counts its reads:
 * the property under test is that the <em>second</em> conversion comes from the cache, not the
 * store, and that the wire still carries exactly the same encoding. The budget tests drive a
 * small {@link MediaEncodingCache} directly, the way {@code PdfAsImagesLlmClientTest} drives
 * its rendered-page budget: eviction is about order, not size.
 *
 * <p>Every wiring test uses a payload no other test uses (UUID in the bytes): the cache is
 * process-wide and keyed by content digest, so reusing a byte sequence across tests would let
 * one test observe another's entry — the same trap {@code ToolConversionUtilsTest} avoids by
 * giving each case a distinct tool id.
 */
class MediaEncodingCacheTest {

    /** A client declaring exactly the media types the case under test needs. */
    private record FakeClient(String providerId, Set<String> supportedMediaTypes) implements LlmClient {
        @Override
        public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            throw new AssertionError("conversion tests must never reach the provider");
        }
    }

    private static final LlmClient CLIENT = new FakeClient(
            "fake", MediaTypes.ofKinds(MediaKind.IMAGE, MediaKind.TEXT));

    /** A resolver that counts how often the bytes are read. */
    private static MediaResolver counting(byte[] bytes, AtomicInteger reads) {
        return ref -> {
            reads.incrementAndGet();
            return bytes;
        };
    }

    /**
     * A stored reference. The mediaId has the shape of a digest (only a digest is cached: a derived id
     * such as {@code <digest>#p1} is not) and is unique per call; the resolver here ignores it.
     */
    private static MediaRef stored(byte[] bytes, String mimeType, String name) {
        return new MediaRef(MediaStore.digestOf(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)), mimeType, name,
                bytes.length, null);
    }

    private static List<Content> userContents(byte[] bytes, MediaRef ref, AtomicInteger reads) {
        LlmCallContext context = new LlmCallContext.Builder()
                .mediaResolver(counting(bytes, reads))
                .build();
        List<ChatMessage> converted = ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("describe it", List.of(ref))), context, CLIENT);
        return assertInstanceOf(UserMessage.class, converted.get(0)).contents();
    }

    // ── Wiring: the second call must not read the store ──────────────────────

    @Test
    void anImageIsReadFromTheStoreOnceAcrossRepeatedCalls() {
        byte[] bytes = ("png-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MediaRef image = stored(bytes, "image/png", "scan.png");
        AtomicInteger reads = new AtomicInteger();

        String expected = Base64.getEncoder().encodeToString(bytes);
        List<Content> first = userContents(bytes, image, reads);
        List<Content> second = userContents(bytes, image, reads);

        assertEquals(1, reads.get(), "the second conversion must come from the cache, not the store");
        assertEquals(expected, base64In(first));
        assertEquals(expected, base64In(second));
    }

    @Test
    void aTextFileIsDecodedOnceAcrossRepeatedCalls() {
        byte[] bytes = ("notes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MediaRef notes = stored(bytes, "text/plain", "notes.txt");
        AtomicInteger reads = new AtomicInteger();

        List<Content> first = userContents(bytes, notes, reads);
        List<Content> second = userContents(bytes, notes, reads);

        assertEquals(1, reads.get(), "the second conversion must come from the cache, not the store");
        String part = "--- notes.txt ---\n" + new String(bytes, StandardCharsets.UTF_8);
        assertTrue(containsText(first, part), "first conversion inlines the decoded file");
        assertTrue(containsText(second, part), "second conversion inlines the same text");
    }

    @Test
    void theSameDigestUnderTwoEncodingsIsCachedSeparately() {
        byte[] bytes = ("dual-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MediaRef asImage = stored(bytes, "image/png", "dual.png");
        MediaRef asText = new MediaRef(asImage.mediaId(), "text/plain", "dual.txt", bytes.length, null);
        AtomicInteger reads = new AtomicInteger();
        LlmCallContext context = new LlmCallContext.Builder()
                .mediaResolver(counting(bytes, reads))
                .build();

        List<Content> first = convert(asImage, asText, context);
        List<Content> second = convert(asImage, asText, context);

        assertEquals(2, reads.get(), "two encodings of the same digest are two entries, both read once");
        String expected = Base64.getEncoder().encodeToString(bytes);
        assertEquals(expected, base64In(first));
        assertEquals(expected, base64In(second));
        assertTrue(containsText(first, new String(bytes, StandardCharsets.UTF_8)));
    }

    private static List<Content> convert(MediaRef a, MediaRef b, LlmCallContext context) {
        List<ChatMessage> converted = ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("compare them", List.of(a, b))), context, CLIENT);
        return assertInstanceOf(UserMessage.class, converted.get(0)).contents();
    }

    // ── The budget, driven directly ──────────────────────────────────────────

    @Test
    void aHitRecomputesNothingAndChangesNothing() {
        var cache = new MediaEncodingCache(64);
        AtomicInteger reads = new AtomicInteger();
        String value = "m".repeat(40);

        assertEquals(value, cache.getOrCompute("b64:m", () -> { reads.incrementAndGet(); return value; }));
        assertEquals(value, cache.getOrCompute("b64:m", () -> { reads.incrementAndGet(); return value; }));

        assertEquals(1, reads.get());
        assertEquals(40, cache.cachedBytes());
    }

    @Test
    void theLeastRecentlyUsedEncodingGivesRoomToANewOne() {
        var cache = new MediaEncodingCache(64);
        AtomicInteger aReads = new AtomicInteger();
        AtomicInteger bReads = new AtomicInteger();

        cache.getOrCompute("b64:a", () -> { aReads.incrementAndGet(); return "a".repeat(40); });
        cache.getOrCompute("b64:b", () -> { bReads.incrementAndGet(); return "b".repeat(40); });
        assertEquals(40, cache.cachedBytes(), "a made room when b came in");
        cache.getOrCompute("b64:b", () -> { bReads.incrementAndGet(); return "b".repeat(40); });
        cache.getOrCompute("b64:a", () -> { aReads.incrementAndGet(); return "a".repeat(40); });

        assertEquals(1, bReads.get(), "b was still cached when it was asked again");
        assertEquals(2, aReads.get(), "a was evicted and had to be computed again");
        assertEquals(40, cache.cachedBytes(), "only a is held");
    }

    @Test
    void anEncodingThatAloneExceedsTheBudgetIsNotHeld() {
        var cache = new MediaEncodingCache(10);
        AtomicInteger reads = new AtomicInteger();
        String big = "x".repeat(20);

        assertEquals(big, cache.getOrCompute("b64:big", () -> { reads.incrementAndGet(); return big; }));
        assertEquals(big, cache.getOrCompute("b64:big", () -> { reads.incrementAndGet(); return big; }));

        assertEquals(2, reads.get(), "it is encoded each time");
        assertEquals(0, cache.cachedBytes());
    }

    // ── Content picking ──────────────────────────────────────────────────────

    private static String base64In(List<Content> contents) {
        return contents.stream()
                .filter(c -> c instanceof ImageContent)
                .map(c -> ((ImageContent) c).image().base64Data())
                .findFirst()
                .orElseThrow(() -> new AssertionError("no ImageContent in " + contents));
    }

    private static boolean containsText(List<Content> contents, String part) {
        return contents.stream()
                .anyMatch(c -> c instanceof TextContent t && t.text().contains(part));
    }
}
