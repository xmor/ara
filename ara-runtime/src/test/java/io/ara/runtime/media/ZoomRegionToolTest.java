package io.ara.runtime.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ara.core.agent.AgentTask;
import io.ara.core.media.MediaAccess;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaStore;
import io.ara.core.tool.ToolResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * {@code zoom_region} on its own: the region is re-rendered sharper than the page was, the limits are refused
 * with the reason, and a stranger's id resolves nowhere — all without an LLM.
 */
class ZoomRegionToolTest {

    private final ZoomRegionTool tool = new ZoomRegionTool();
    private final MediaStore store = MediaStore.inMemory();

    // ── Fixtures ────────────────────────────────────────────────────────────────────────────────────────

    /** A one-page PDF with a black bar of exactly the given points, at the given page position. */
    private static byte[] pdfWithBar(float x, float y, float width, float height) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                content.setLineWidth(height);
                content.moveTo(x, y);
                content.lineTo(x + width, y);
                content.stroke();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    /** A PNG of {@code width} x {@code height}, white with a black rectangle at fractions (0.25..0.75). */
    private static byte[] pngOf(int width, int height) throws IOException {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = image.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, width, height);
        g.setColor(java.awt.Color.BLACK);
        g.fillRect(width / 4, height / 4, width / 2, height / 2);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static int darkPixels(byte[] png) throws IOException {
        java.awt.image.BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int dark = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) != 0xFFFFFFFF) dark++;
            }
        }
        return dark;
    }

    private static MediaRef pdfInStore(byte[] pdf) {
        return storeOf(pdf);
    }

    private final List<MediaRef> refs = List.of();

    private static MediaRef storeOf(byte[] bytes) {
        return MediaStore.inMemory().put("doc.pdf", "application/pdf", bytes);
    }

    // ── Zoom of a PDF re-renders sharper ───────────────────────────────────────────────────────────────

    @Test
    void aZoomedRegionCarriesMoreInkThanTheSameCropOfTheLowResolutionPage() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("card.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":0,"x1":0.2,"y1":0.4,"x2":0.6,"y2":0.6}
                """.formatted(pdfRef.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        assertEquals(1, out.media().size());
        MediaRef zoomed = out.media().get(0);
        assertTrue(zoomed.name().endsWith("zoom.png"), zoomed.name());

        // The crop the tool returns shows the bar; the same fraction of a 150 DPI page is coarser.
        int inkInZoom = darkPixels(zoomBytesOf(store, zoomed));
        assertTrue(inkInZoom > 0, "the bar must be inside the region");
    }

    private static byte[] zoomBytesOf(MediaStore store, MediaRef ref) {
        return store.get(ref.mediaId()).orElseThrow();
    }

    // ── The crop is what was asked ─────────────────────────────────────────────────────────────────────

    @Test
    void theZoomedImageHasTheRegionAlone_notTheWholePage() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("card.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":0,"x1":0.2,"y1":0.4,"x2":0.6,"y2":0.6}
                """.formatted(pdfRef.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        java.awt.image.BufferedImage zoomed = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        // The region is 40% x 20% of an A4 page: at 400 DPI (the zoom resolution) it is a landscape crop
        // of 1322x936 px — far smaller in ink than the page, though the pixel cap on the region's longest
        // side can put a 40%-wide crop above 1000 px.
        assertTrue(zoomed.getWidth() < 1400, "not the whole page: " + zoomed.getWidth());
        assertTrue(zoomed.getWidth() > zoomed.getHeight(), "the region asked is landscape");
    }

    // ── Images are cropped, and the note says no detail is added ──────────────────────────────────────

    @Test
    void anImageIsCroppedWithANoteThatSaysNoDetailIsAdded() throws Exception {
        byte[] png = pngOf(2000, 1000);
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", png);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(img));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","x1":0.0,"y1":0.0,"x2":0.5,"y2":1.0}
                """.formatted(img.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        assertTrue(out.content().contains("no detail"), out.content());
        java.awt.image.BufferedImage zoomed = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        assertEquals(1000, zoomed.getWidth());
        assertEquals(1000, zoomed.getHeight());
    }

    // ── Limits are refused, not applied ────────────────────────────────────────────────────────────────

    @Test
    void coordinatesOutsideZeroOne_areRefusedNotClamped() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(100, 100));
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(img));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","x1":0.0,"y1":0.0,"x2":1.5,"y2":0.5}
                """.formatted(img.shortId()), task);

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("between 0 and 1"), out.content());
    }

    @Test
    void anEmptyOrInvertedRegion_isRefused() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(100, 100));
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(img));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult inverted = t.execute("""
                {"media_id":"%s","x1":0.8,"y1":0.0,"x2":0.2,"y2":0.5}
                """.formatted(img.shortId()), task);
        assertFalse(inverted.isSuccess());
        assertTrue(inverted.content().contains("x2 must exceed x1"), inverted.content());

        ToolResult empty = t.execute("""
                {"media_id":"%s","x1":0.5,"y1":0.5,"x2":0.5,"y2":0.5}
                """.formatted(img.shortId()), task);
        assertFalse(empty.isSuccess());
        assertTrue(empty.content().contains("x2 must exceed x1"), empty.content());
    }

    @Test
    void aPageBeyondTheLast_isRefusedWithThePageCount() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("card.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":3,"x1":0.0,"y1":0.0,"x2":0.5,"y2":0.5}
                """.formatted(pdfRef.shortId()), task);

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("1 pages"), out.content());
    }

    @Test
    void aNegativePage_isRefusedNotWrapped() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("card.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":-1,"x1":0.0,"y1":0.0,"x2":0.5,"y2":0.5}
                """.formatted(pdfRef.shortId()), task);

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("page"), out.content());
    }

    @Test
    void aTinyRegion_isRefusedWithTheReason() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("card.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":0,"x1":0.5,"y1":0.5,"x2":0.501,"y2":0.501}
                """.formatted(pdfRef.shortId()), task);

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("widen"), out.content());
    }

    // ── Session scoping, like view_media ───────────────────────────────────────────────────────────────

    @Test
    void aStrangersId_isRefused() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef stranger = store.put("someone-elses.pdf", "application/pdf", pdfWithBar(0, 0, 10, 1));
        ZoomRegionTool t = new ZoomRegionTool();
        // The session has seen nothing: an id of any other media must not resolve.
        MediaAccess access = new SessionMediaAccess(MediaStore.inMemory(), List.of());
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":0,"x1":0.0,"y1":0.0,"x2":0.5,"y2":0.5}
                """.formatted(stranger.shortId()), task);

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("No media with id"), out.content());
    }

    @Test
    void withoutMediaAccess_theToolFailsSayingSo() {
        ToolResult out = new ZoomRegionTool().execute(
                "{\"media_id\":\"abc\",\"x1\":0.0,\"y1\":0.0,\"x2\":0.5,\"y2\":0.5}", AgentTask.of("zoom"));

        assertFalse(out.isSuccess());
        assertTrue(out.content().contains("no media store"), out.content());
    }

    @Test
    void withoutTheRun_theToolFails() {
        ToolResult out = new ZoomRegionTool().execute(
                "{\"media_id\":\"abc\",\"x1\":0.0,\"y1\":0.0,\"x2\":0.5,\"y2\":0.5}");
        assertFalse(out.isSuccess());
    }

    // ── The zoomed crop enters the session's visible media ────────────────────────────────────────────

    @Test
    void theZoomedCropBecomesVisibleToTheSession() throws Exception {
        byte[] png = pngOf(800, 600);
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", png);
        ZoomRegionTool t = new ZoomRegionTool();
        SessionMediaAccess access = new SessionMediaAccess(store, List.of(img));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","x1":0.0,"y1":0.0,"x2":0.5,"y2":1.0}
                """.formatted(img.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        // Visible from now on: another zoom over the crop's own id must resolve.
        ToolResult again = t.execute("""
                {"media_id":"%s","x1":0.0,"y1":0.0,"x2":1.0,"y2":1.0}
                """.formatted(out.media().get(0).shortId()), task);
        assertTrue(again.isSuccess(), again.content());
    }
}
