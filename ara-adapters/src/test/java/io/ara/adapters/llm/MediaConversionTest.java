package io.ara.adapters.llm;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaResolver;
import io.ara.core.media.MediaStore;
import io.ara.core.media.MediaTypes;
import io.ara.core.media.MediaTypes.MediaKind;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the one place media becomes provider content: {@link
 * ToolConversionUtils#toNativeAwareChatMessages}.
 *
 * <p>Assertions are on the produced {@link Content} list, in order — not merely on which
 * types are present. Order is the part a caller cannot see and cannot recover: an adapter
 * that emitted the attachments before the question would still "work", and would quietly
 * change what the model was asked.
 */
class MediaConversionTest {

    private static final byte[] PDF_BYTES = "%PDF-1.4 contract".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PNG_BYTES = {(byte) 0x89, 'P', 'N', 'G'};

    /** A client declaring exactly the media types the case under test needs. */
    private record FakeClient(String providerId, Set<String> supportedMediaTypes) implements LlmClient {
        @Override
        public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            throw new AssertionError("conversion tests must never reach the provider");
        }
    }

    private static LlmClient fullyCapable() {
        return new FakeClient("fake-full",
                MediaTypes.ofKinds(MediaKind.IMAGE, MediaKind.DOCUMENT, MediaKind.TEXT));
    }

    private static LlmCallContext contextWith(MediaStore store) {
        return new LlmCallContext.Builder().mediaResolver(MediaResolver.backedBy(store)).build();
    }

    // ── The text-only path must not change ────────────────────────────────────

    @Test
    void message_without_media_produces_the_same_single_text_user_message_as_before() {
        List<ChatMessage> converted = ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("just words")), contextWith(MediaStore.inMemory()), fullyCapable());

        UserMessage user = assertInstanceOf(UserMessage.class, converted.get(0));
        assertEquals(UserMessage.from("just words"), user);
        assertTrue(user.hasSingleText());
    }

    // ── Flattening order ─────────────────────────────────────────────────────

    @Test
    void text_comes_first_then_the_frame_then_media_in_list_order() {
        MediaStore store = MediaStore.inMemory();
        MediaRef pdf   = store.put("contract.pdf", "application/pdf", PDF_BYTES);
        MediaRef image = store.put("scan.png", "image/png", PNG_BYTES);

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("check the recess clause", List.of(pdf, image))),
                contextWith(store), fullyCapable()));

        assertEquals(6, contents.size());
        assertEquals("check the recess clause", assertInstanceOf(TextContent.class, contents.get(0)).text());
        assertEquals(ToolConversionUtils.MEDIA_FRAME, assertInstanceOf(TextContent.class, contents.get(1)).text());
        // Each media sits right behind its own label, so the model can name it by id.
        assertEquals("[" + pdf.describe() + "]", assertInstanceOf(TextContent.class, contents.get(2)).text());
        assertInstanceOf(PdfFileContent.class, contents.get(3));
        assertEquals("[" + image.describe() + "]", assertInstanceOf(TextContent.class, contents.get(4)).text());
        assertInstanceOf(ImageContent.class, contents.get(5));
    }

    @Test
    void blank_text_yields_the_frame_and_the_media_only() {
        MediaStore store = MediaStore.inMemory();
        MediaRef pdf = store.put("contract.pdf", "application/pdf", PDF_BYTES);

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("", List.of(pdf))), contextWith(store), fullyCapable()));

        assertEquals(3, contents.size(), "no user text part when the task had no words");
        assertEquals(ToolConversionUtils.MEDIA_FRAME, assertInstanceOf(TextContent.class, contents.get(0)).text());
        assertEquals("[" + pdf.describe() + "]", assertInstanceOf(TextContent.class, contents.get(1)).text());
        assertInstanceOf(PdfFileContent.class, contents.get(2));
    }

    @Test
    void the_non_authoritative_frame_appears_only_when_there_is_media() {
        UserMessage plain = assertInstanceOf(UserMessage.class, ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("just words")), contextWith(MediaStore.inMemory()), fullyCapable()).get(0));

        assertFalse(plain.singleText().contains(ToolConversionUtils.MEDIA_FRAME),
                "a text-only message must carry no framing about attachments it does not have");
    }

    // ── Byte resolution ──────────────────────────────────────────────────────

    @Test
    void stored_media_is_sent_as_base64_of_the_stored_bytes() {
        MediaStore store = MediaStore.inMemory();
        MediaRef pdf = store.put("contract.pdf", "application/pdf", PDF_BYTES);

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("read it", List.of(pdf))), contextWith(store), fullyCapable()));

        PdfFileContent sent = assertInstanceOf(PdfFileContent.class, contents.get(3));
        assertEquals(Base64.getEncoder().encodeToString(PDF_BYTES), sent.pdfFile().base64Data());
    }

    /**
     * A derived id ({@code <digest>#fit}, {@code <digest>#p1}) is named after its original, but each client makes its own
     * bytes for it (PNG or JPEG, its resolution): the encoding must not be shared between them as if it were a digest.
     */
    @Test
    void a_derived_id_is_encoded_from_the_bytes_of_this_call_not_from_an_earlier_one() {
        String derived = "a".repeat(64) + "#fit";
        MediaRef asPng = new MediaRef(derived, "image/png", "scan.png", 4, null);
        MediaRef asJpeg = new MediaRef(derived, "image/jpeg", "scan.jpg", 3, null);
        byte[] png = PNG_BYTES;
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

        ImageContent first = imageSent(asPng, ref -> png);
        ImageContent second = imageSent(asJpeg, ref -> jpeg);

        assertEquals(Base64.getEncoder().encodeToString(png), first.image().base64Data());
        assertEquals(Base64.getEncoder().encodeToString(jpeg), second.image().base64Data(),
                "the second client sends its own bytes, not the first one's under the same id");
    }

    @Test
    void only_a_content_digest_counts_as_one() {
        assertTrue(ToolConversionUtils.isDigest(MediaStore.digestOf(PNG_BYTES)));
        assertFalse(ToolConversionUtils.isDigest(MediaStore.digestOf(PNG_BYTES) + "#p1"));
        assertFalse(ToolConversionUtils.isDigest("pdf-1"));
        assertFalse(ToolConversionUtils.isDigest(null));
    }

    private static ImageContent imageSent(MediaRef image, MediaResolver resolver) {
        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("read it", List.of(image))),
                new LlmCallContext.Builder().mediaResolver(resolver).build(), fullyCapable()));
        return assertInstanceOf(ImageContent.class, contents.get(contents.size() - 1));
    }

    @Test
    void uri_backed_media_needs_no_store() {
        MediaRef remote = MediaRef.remote(
                URI.create("https://example.test/contract.pdf"), "application/pdf", "contract.pdf");

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("read it", List.of(remote))),
                contextWith(MediaStore.noop()), fullyCapable()));

        PdfFileContent sent = assertInstanceOf(PdfFileContent.class, contents.get(3));
        assertEquals("https://example.test/contract.pdf", sent.pdfFile().url().toString());
    }

    @Test
    void stored_media_with_no_store_fails_naming_the_mediaId() {
        MediaRef orphan = new MediaRef("deadbeef", "application/pdf", "contract.pdf", 10, null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ToolConversionUtils.toNativeAwareChatMessages(
                        List.of(LlmMessage.user("read it", List.of(orphan))),
                        contextWith(MediaStore.noop()), fullyCapable()));

        assertTrue(ex.getMessage().contains("deadbeef"), ex.getMessage());
        assertTrue(ex.getMessage().contains("contract.pdf"), ex.getMessage());
    }

    @Test
    void text_media_is_inlined_as_a_named_text_part() {
        MediaStore store = MediaStore.inMemory();
        MediaRef csv = store.put("rows.csv", "text/csv", "a,b\n1,2".getBytes(StandardCharsets.UTF_8));

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("summarise", List.of(csv))), contextWith(store), fullyCapable()));

        String inlined = assertInstanceOf(TextContent.class, contents.get(2)).text();
        assertTrue(inlined.contains("rows.csv"), inlined);
        assertTrue(inlined.contains("a,b\n1,2"), inlined);
    }

    // ── Capability check, before the provider is touched ─────────────────────

    @Test
    void unsupported_media_fails_non_retryably_naming_type_and_provider() {
        MediaStore store = MediaStore.inMemory();
        MediaRef pdf = store.put("contract.pdf", "application/pdf", PDF_BYTES);
        LlmClient imagesOnly = new FakeClient("fake-images-only", MediaTypes.ofKinds(MediaKind.IMAGE));

        LlmException ex = assertThrows(LlmException.class,
                () -> ToolConversionUtils.toNativeAwareChatMessages(
                        List.of(LlmMessage.user("read it", List.of(pdf))), contextWith(store), imagesOnly));

        assertFalse(ex.isRetryable(), "a downgrade-free failure must not invite a retry or a failover");
        assertTrue(ex.getMessage().contains("application/pdf"), ex.getMessage());
        assertTrue(ex.getMessage().contains("fake-images-only"), ex.getMessage());
    }

    @Test
    void capability_is_checked_before_any_byte_is_resolved() {
        // The resolver fails the test if consulted: the check must precede everything, so a
        // client that cannot take the media never even reads it, let alone sends a request.
        MediaRef pdf = new MediaRef("digest", "application/pdf", "contract.pdf", 10, null);
        LlmCallContext ctx = new LlmCallContext.Builder()
                .mediaResolver(ref -> { throw new AssertionError("must not resolve bytes"); })
                .build();

        assertThrows(LlmException.class, () -> ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("read it", List.of(pdf))), ctx,
                new FakeClient("fake-text-only", Set.of())));
    }

    @Test
    void the_single_message_entry_point_refuses_stored_media_instead_of_dropping_it() {
        MediaRef pdf = new MediaRef("digest", "application/pdf", "contract.pdf", 10, null);
        assertThrows(IllegalStateException.class, () -> ToolConversionUtils.toNativeAwareChatMessage(
                LlmMessage.user("read it", List.of(pdf))));
    }

    // ── Files: named, never sent, never refused ──────────────────────────────

    @Test
    void an_attached_file_is_named_in_place_of_its_content_and_the_call_goes_on() {
        MediaStore store = MediaStore.inMemory();
        MediaRef docx = store.put("letter.docx", MediaTypes.forFileName("letter.docx"), new byte[] {'P', 'K'});

        List<Content> contents = userContents(ToolConversionUtils.toNativeAwareChatMessages(
                List.of(LlmMessage.user("convert it", List.of(docx))), contextWith(store),
                new FakeClient("text-only", MediaTypes.ofKinds(MediaKind.TEXT))));

        assertEquals(3, contents.size());
        String note = assertInstanceOf(TextContent.class, contents.get(2)).text();
        assertEquals("[" + docx.describe() + " is a file (" + docx.mimeType()
                + "); its content is not shown to you]", note);
    }

    @Test
    void a_file_a_tool_returned_is_a_line_of_the_tool_result_not_media() {
        MediaStore store = MediaStore.inMemory();
        MediaRef xlsx = store.put("out.xlsx", MediaTypes.forFileName("out.xlsx"), new byte[] {'P', 'K'});

        List<ChatMessage> converted = ToolConversionUtils.toNativeAwareChatMessages(List.of(
                        LlmMessage.user("make the sheet"),
                        LlmMessage.tool("call_1", "workspace_shell", "exit code 0", List.of(xlsx))),
                contextWith(store), fullyCapable());

        assertEquals(2, converted.size(), "no user message of tool media follows: there is nothing to show");
        var result = assertInstanceOf(dev.langchain4j.data.message.ToolExecutionResultMessage.class, converted.get(1));
        assertTrue(result.text().contains(xlsx.describe() + " is a file"), result.text());
    }

    private static List<Content> userContents(List<ChatMessage> converted) {
        return assertInstanceOf(UserMessage.class, converted.get(0)).contents();
    }
}
