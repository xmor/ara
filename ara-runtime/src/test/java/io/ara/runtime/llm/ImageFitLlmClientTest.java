package io.ara.runtime.llm;

import io.ara.core.agent.AgentConfig;
import io.ara.core.common.AgentId;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaResolver;
import io.ara.core.media.MediaStore;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An image over the ceiling reaches the model shrunk, under the same short id; anything that fits goes exactly as it came. */
class ImageFitLlmClientTest {

    /** A provider that reads the given image types, and records what it was sent and how it could resolve the bytes. */
    private static final class Reader implements LlmClient {
        final Set<String> types;
        final List<List<LlmMessage>> sent = new ArrayList<>();
        final List<LlmCallContext> contexts = new ArrayList<>();
        Reader(String... types) { this.types = Set.of(types); }
        @Override public LlmCompletion complete(List<LlmMessage> m, LlmCallContext c) {
            sent.add(m);
            contexts.add(c);
            return new LlmCompletion("ok", 1, 1, "stop", null);
        }
        @Override public Flow.Publisher<String> stream(List<LlmMessage> m, LlmCallContext c) {
            complete(m, c);
            return subscriber -> { };
        }
        @Override public String providerId() { return "reader"; }
        @Override public Set<String> supportedMediaTypes() { return types; }

        MediaRef firstMedia() { return sent.get(sent.size() - 1).get(0).media().get(0); }
        BufferedImage firstImage() throws IOException {
            LlmCallContext c = contexts.get(contexts.size() - 1);
            return ImageIO.read(new ByteArrayInputStream(c.mediaResolver().bytesOf(firstMedia())));
        }
    }

    private final MediaStore store = MediaStore.inMemory();
    private final AtomicInteger reads = new AtomicInteger();

    private LlmCallContext context() {
        MediaResolver counting = ref -> {
            reads.incrementAndGet();
            return store.get(ref.mediaId()).orElseThrow();
        };
        return LlmCallContext.from(AgentConfig.defaults().agentId(AgentId.of("a")).agentType("t").build()).withMediaResolver(counting);
    }

    /** A noisy photograph-like image, the kind JPEG is made for. */
    private static byte[] photo(int width, int height, String format) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        java.util.Random random = new java.util.Random(3);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int v = Math.min(255, (x + y) * 200 / (width + height) + random.nextInt(40));
                image.setRGB(x, y, (v << 16) | (v << 8) | v);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    private static LlmMessage with(MediaRef image) {
        return LlmMessage.user("read it", List.of(image));
    }

    @Test
    void aLargeScan_reachesTheModelShrunk_underTheSameShortId() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        byte[] original = photo(1240, 1754, "jpeg");
        MediaRef scan = store.put("scan.jpg", "image/jpeg", original);

        new ImageFitLlmClient(provider, 1000).complete(List.of(with(scan)), context());

        MediaRef sent = provider.firstMedia();
        assertNotEquals(scan.mediaId(), sent.mediaId(), "a copy, not the stored original");
        assertEquals(scan.shortId(), sent.shortId(), "the id the model is shown, and hands to zoom_region, is the original's");
        BufferedImage image = provider.firstImage();
        assertEquals(1000, image.getHeight(), "the longest side is the ceiling");
        assertEquals(707, image.getWidth(), 1, "and the proportions are kept");
        assertEquals("image/jpeg", sent.mimeType(), "a photograph is lighter as JPEG");
        assertEquals("scan.jpg", sent.name());
        assertTrue(Arrays.equals(original, store.get(scan.mediaId()).orElseThrow()), "the stored original is untouched, for zoom_region");
    }

    @Test
    void anImageThatFits_andAnythingElse_goExactlyAsTheyCame() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        MediaRef small = store.put("small.png", "image/png", photo(400, 300, "png"));
        MediaRef text = store.put("notes.txt", "text/plain", "hello".getBytes());
        List<LlmMessage> messages = List.of(LlmMessage.system("s"), with(small), LlmMessage.user("and", List.of(text)));
        LlmCallContext ctx = context();

        new ImageFitLlmClient(provider, 1000).complete(messages, ctx);

        assertSame(messages, provider.sent.get(0), "nothing over the ceiling: the very same messages");
        assertSame(ctx, provider.contexts.get(0), "and the very same context");
    }

    @Test
    void aModelThatReadsPngOnly_getsAPngCopy() throws Exception {
        Reader provider = new Reader("image/png");
        MediaRef scan = store.put("scan.jpeg", "image/jpeg", photo(1600, 1200, "jpeg"));

        new ImageFitLlmClient(provider, 800).complete(List.of(with(scan)), context());

        assertEquals("image/png", provider.firstMedia().mimeType());
        assertEquals("scan.png", provider.firstMedia().name(), "the extension follows the format");
        assertEquals(800, provider.firstImage().getWidth());
    }

    @Test
    void aLowerCeilingWrappedInside_wins() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        MediaRef scan = store.put("scan.png", "image/png", photo(1800, 900, "png"));

        new ImageFitLlmClient(new ImageFitLlmClient(provider, 600), 1500).complete(List.of(with(scan)), context());

        assertEquals(600, provider.firstImage().getWidth());
    }

    @Test
    void theSameImageIsReadOnce_however_manyTurnsSendItAgain() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        MediaRef scan = store.put("scan.jpg", "image/jpeg", photo(1500, 1000, "jpeg"));
        var client = new ImageFitLlmClient(provider, 700);

        client.complete(List.of(with(scan)), context());
        client.complete(List.of(with(scan), LlmMessage.assistant("seen")), context());
        client.stream(List.of(with(scan)), context());

        assertEquals(1, reads.get(), "shrunk once, then served from memory");
        assertEquals(700, provider.firstImage().getWidth(), "the streamed call got the copy too");
    }

    @Test
    void anImageJavaCannotDecode_goesAsItCame_ratherThanFailingTheCall() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        byte[] png = photo(1500, 1000, "png");
        // The header, with the size, is intact; the pixels are cut short.
        MediaRef broken = store.put("broken.png", "image/png", Arrays.copyOf(png, 200));
        MediaRef garbage = store.put("garbage.jpg", "image/jpeg", new byte[] {1, 2, 3, 4});
        List<LlmMessage> messages = List.of(with(broken), with(garbage));

        new ImageFitLlmClient(provider, 700).complete(messages, context());

        assertSame(messages, provider.sent.get(0));
    }

    @Test
    void aTransparentPng_isShrunkOntoWhite() throws Exception {
        BufferedImage clear = new BufferedImage(1200, 400, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(clear, "png", out);
        Reader provider = new Reader("image/png", "image/jpeg");
        MediaRef logo = store.put("logo.png", "image/png", out.toByteArray());

        new ImageFitLlmClient(provider, 600).complete(List.of(with(logo)), context());

        BufferedImage image = provider.firstImage();
        assertEquals(600, image.getWidth());
        assertEquals(Color.WHITE.getRGB(), image.getRGB(300, 100), "what a person sees behind a transparent image");
    }

    @Test
    void aVeryLargeImage_isShrunkAllTheWay() throws Exception {
        Reader provider = new Reader("image/png", "image/jpeg");
        MediaRef wide = store.put("strip.png", "image/png", photo(9000, 300, "png"));

        new ImageFitLlmClient(provider, 1000).complete(List.of(with(wide)), context());

        BufferedImage image = provider.firstImage();
        assertEquals(1000, image.getWidth());
        assertEquals(33, image.getHeight(), 1);
    }

    @Test
    void theShrinkingIsDeclared_forEachImageTypeTheModelReads() {
        var client = new ImageFitLlmClient(new Reader("image/png", "image/jpeg"), 2000);

        assertEquals(2, client.mediaAdaptations().size());
        assertTrue(client.mediaAdaptations().get(0).description().contains("2000 px"), client.mediaAdaptations().get(0).description());
        assertTrue(new ImageFitLlmClient(new Reader(), 2000).mediaAdaptations().isEmpty(), "a model that reads no image: nothing to declare");
    }

    @Test
    void aCeilingTooSmallToRead_isRefusedWhenBuilt() {
        assertThrows(IllegalArgumentException.class, () -> new ImageFitLlmClient(new Reader(), 99));
    }

    @Test
    void theCopysName_followsItsFormat() {
        assertEquals("a.jpg", ImageFitLlmClient.nameFor("a.jpg", "image/jpeg"));
        assertEquals("a.JPEG", ImageFitLlmClient.nameFor("a.JPEG", "image/jpeg"));
        assertEquals("a.jpg", ImageFitLlmClient.nameFor("a.png", "image/jpeg"));
        assertEquals("a.png", ImageFitLlmClient.nameFor("a.jpeg", "image/png"));
        assertEquals("scan 2026.12.17.jpg", ImageFitLlmClient.nameFor("scan 2026.12.17", "image/jpeg"),
                "a dot that is not an extension stays");
        assertEquals("photo.jpg", ImageFitLlmClient.nameFor("photo", "image/jpeg"));
    }
}
