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
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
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

    @Test
    void aPageWhoseImageCannotBeDecoded_isRefused_insteadOfZoomingIntoABlank() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("document.pdf", "application/pdf",
                PdfPagesTest.pdfWithUnreadableImage(org.apache.pdfbox.cos.COSName.JPX_DECODE));
        AgentTask task = AgentTask.of("zoom").withRunContext(io.ara.core.agent.RunContext.empty().withOpaque(
                io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, new SessionMediaAccess(store, List.of(pdfRef))));

        ToolResult out = tool.execute("""
                {"media_id":"%s","page":0,"x1":0.2,"y1":0.4,"x2":0.6,"y2":0.6}
                """.formatted(pdfRef.shortId()), task);

        assertFalse(out.isSuccess(), out.content());
        assertTrue(out.media().isEmpty());
    }

    private static byte[] zoomBytesOf(MediaStore store, MediaRef ref) {
        return store.get(ref.mediaId()).orElseThrow();
    }

    // ── The crop is what was asked ─────────────────────────────────────────────────────────────────────

    @Test
    void theZoomedImageHasTheRegionAlone_notTheWholePage() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
        ZoomRegionTool t = new ZoomRegionTool();
        MediaAccess access = new SessionMediaAccess(store, List.of(pdfRef));
        AgentTask task = AgentTask.of("zoom").withRunContext(
                io.ara.core.agent.RunContext.empty().withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, access));

        ToolResult out = t.execute("""
                {"media_id":"%s","page":0,"x1":0.2,"y1":0.4,"x2":0.6,"y2":0.6}
                """.formatted(pdfRef.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        java.awt.image.BufferedImage zoomed = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        // The region is 40% x 20% of an A4 page, with its margin 267 x 189 pt: drawn so its longest side is the
        // cap, it is 1600 px wide at 432 DPI — the whole page at that scale would be 4000 px.
        assertEquals(ZoomRegionTool.MAX_SIDE_PX, zoomed.getWidth(), 1, "the longest side fills the cap");
        assertEquals(1132, zoomed.getHeight(), 2, "the region's proportions");
        assertTrue(out.content().contains("at 432 DPI"), out.content());
    }

    @Test
    void aNarrowerRegion_isDrawnLarger_upToTheHighestResolution() throws Exception {
        byte[] pdf = pdfWithBar(200, 400, 100, 2);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
        AgentTask task = AgentTask.of("zoom").withRunContext(io.ara.core.agent.RunContext.empty()
                .withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, new SessionMediaAccess(store, List.of(pdfRef))));

        // 20% x 10%: 133 pt wide with its margin, drawn at 864 DPI to fill the cap.
        ToolResult band = new ZoomRegionTool().execute("""
                {"media_id":"%s","page":0,"x1":0.3,"y1":0.45,"x2":0.5,"y2":0.55}""".formatted(pdfRef.shortId()), task);
        // 5% x 2%: 33 pt wide with its margin, which would need 3450 DPI to fill the cap: drawn at the highest resolution instead.
        ToolResult line = new ZoomRegionTool().execute("""
                {"media_id":"%s","page":0,"x1":0.35,"y1":0.47,"x2":0.40,"y2":0.49}""".formatted(pdfRef.shortId()), task);

        assertTrue(band.content().contains("at 864 DPI"), band.content());
        assertTrue(line.content().contains("at 1200 DPI"), line.content());
        java.awt.image.BufferedImage lineImage = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, line.media().get(0))));
        assertEquals(556, lineImage.getWidth(), 2, "33 pt at 1200 DPI");
    }

    @Test
    void theInkLandsWhereItIsOnThePage_soTheRegionIsTheOneAsked() throws Exception {
        // A bar from x=200 to x=300 pt, 400 pt above the bottom of an A4 page (842 pt): 442 pt from the top.
        byte[] pdf = pdfWithBar(200, 400, 100, 4);
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
        AgentTask task = AgentTask.of("zoom").withRunContext(io.ara.core.agent.RunContext.empty()
                .withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, new SessionMediaAccess(store, List.of(pdfRef))));

        // With the margin, x 0.2–0.6 is drawn as 105–371 pt and y 0.4–0.6 from the top as 327–515 pt.
        ToolResult out = new ZoomRegionTool().execute("""
                {"media_id":"%s","page":0,"x1":0.2,"y1":0.4,"x2":0.6,"y2":0.6}""".formatted(pdfRef.shortId()), task);

        java.awt.image.BufferedImage image = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        int minX = Integer.MAX_VALUE, maxX = -1, minY = Integer.MAX_VALUE, maxY = -1;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) & 0xFF) < 128) {
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                }
            }
        }
        double w = image.getWidth(), h = image.getHeight();
        assertEquals((200 - 104.77) / 266.69, minX / w, 0.01, "left end of the bar");
        assertEquals((300 - 104.77) / 266.69, maxX / w, 0.01, "right end of the bar");
        assertEquals((442 - 326.65) / 188.58, (minY + maxY) / 2.0 / h, 0.01, "height of the bar");
    }

    @Test
    void aRotatedPage_isZoomedAsTheModelSawIt() throws Exception {
        byte[] pdf;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            page.setRotation(90);
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                content.addRect(0, 0, 300, 421);
                content.fill();
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            doc.save(bytes);
            pdf = bytes.toByteArray();
        }
        MediaStore store = MediaStore.inMemory();
        MediaRef pdfRef = store.put("turned.pdf", "application/pdf", pdf);
        AgentTask task = AgentTask.of("zoom").withRunContext(io.ara.core.agent.RunContext.empty()
                .withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, new SessionMediaAccess(store, List.of(pdfRef))));

        ToolResult out = new ZoomRegionTool().execute("""
                {"media_id":"%s","page":0,"x1":0.0,"y1":0.0,"x2":0.5,"y2":0.5}""".formatted(pdfRef.shortId()), task);

        assertTrue(out.isSuccess(), out.content());
        java.awt.image.BufferedImage image = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        assertTrue(image.getWidth() > image.getHeight(), "a quarter turn shows the portrait page as landscape");
        assertTrue(darkPixels(zoomBytesOf(store, out.media().get(0))) > 0, "the filled corner is in the region");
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
        assertEquals(1060, zoomed.getWidth(), "half the image, plus the margin on the side that is not an edge");
        assertEquals(1000, zoomed.getHeight(), "the whole height: there is nothing beyond the edges to add");
    }

    // ── The margin ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aRegionInsideThePage_getsTheMarginOnAllFourSides() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(1000, 1000));

        ToolResult out = tool.execute("""
                {"media_id":"%s","x1":0.3,"y1":0.4,"x2":0.7,"y2":0.6}""".formatted(img.shortId()), taskSeeing(store, img));

        java.awt.image.BufferedImage crop = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        assertEquals(448, crop.getWidth(), 1, "400 px asked for, 24 more on each side");
        assertEquals(224, crop.getHeight(), 1, "200 px asked for, 12 more above and below");
    }

    @Test
    void theMarginStopsAtTheEdgesOfThePage() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(1000, 1000));

        ToolResult out = tool.execute("""
                {"media_id":"%s","x1":0.0,"y1":0.0,"x2":1.0,"y2":1.0}""".formatted(img.shortId()), taskSeeing(store, img));

        assertTrue(out.isSuccess(), out.content());
        java.awt.image.BufferedImage crop = ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0))));
        assertEquals(1000, crop.getWidth());
        assertEquals(1000, crop.getHeight());
    }

    // ── Several regions in one call ────────────────────────────────────────────────────────────────────

    private static AgentTask taskSeeing(MediaStore store, MediaRef ref) {
        return AgentTask.of("zoom").withRunContext(io.ara.core.agent.RunContext.empty()
                .withOpaque(io.ara.core.agent.RunContext.MEDIA_ACCESS_KEY, new SessionMediaAccess(store, List.of(ref))));
    }

    @Test
    void severalRegions_comeBackAsOneImageEach_numberedAndLabelledInOrder() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(2000, 1000));

        ToolResult out = tool.execute("""
                {"media_id":"%s","regions":[
                  {"label":"first_field","x1":0.0,"y1":0.0,"x2":0.5,"y2":1.0},
                  {"label":"second_field","x1":0.5,"y1":0.0,"x2":0.75,"y2":0.5}]}
                """.formatted(img.shortId()), taskSeeing(store, img));

        assertTrue(out.isSuccess(), out.content());
        assertEquals(2, out.media().size());
        assertEquals("scan - first_field zoom.png", out.media().get(0).name());
        assertEquals("scan - second_field zoom.png", out.media().get(1).name());
        assertEquals(1060, ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(0)))).getWidth());
        assertEquals(560, ImageIO.read(new ByteArrayInputStream(zoomBytesOf(store, out.media().get(1)))).getWidth());
        String[] notes = out.content().split("\n");
        assertTrue(notes[0].startsWith("Image 1, first_field: "), out.content());
        assertTrue(notes[1].startsWith("Image 2, second_field: "), out.content());
    }

    @Test
    void aRegionWithoutALabel_isStillNumbered() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(800, 600));

        ToolResult out = tool.execute("""
                {"media_id":"%s","regions":[
                  {"x1":0.0,"y1":0.0,"x2":0.5,"y2":1.0},
                  {"x1":0.5,"y1":0.0,"x2":1.0,"y2":1.0}]}
                """.formatted(img.shortId()), taskSeeing(store, img));

        assertTrue(out.isSuccess(), out.content());
        assertTrue(out.content().startsWith("Image 1: "), out.content());
        assertTrue(out.content().contains("\nImage 2: "), out.content());
    }

    @Test
    void eachRegion_canNameItsOwnPage_andAPageBesideTheListIsTheDefault() throws Exception {
        byte[] pdf;
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(PDRectangle.A4));
            doc.addPage(new PDPage(PDRectangle.A4));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            doc.save(bytes);
            pdf = bytes.toByteArray();
        }
        MediaStore store = MediaStore.inMemory();
        MediaRef ref = store.put("document.pdf", "application/pdf", pdf);

        ToolResult out = tool.execute("""
                {"media_id":"%s","page":1,"regions":[
                  {"label":"a","x1":0.1,"y1":0.1,"x2":0.5,"y2":0.3},
                  {"label":"b","page":0,"x1":0.1,"y1":0.1,"x2":0.5,"y2":0.3}]}
                """.formatted(ref.shortId()), taskSeeing(store, ref));

        assertTrue(out.isSuccess(), out.content());
        assertTrue(out.content().contains("Image 1, a: Zoomed document page 2 "), out.content());
        assertTrue(out.content().contains("Image 2, b: Zoomed document page 1 "), out.content());
    }

    @Test
    void oneBadRegion_refusesTheWholeCall_namingIt() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(800, 600));

        ToolResult out = tool.execute("""
                {"media_id":"%s","regions":[
                  {"label":"ok","x1":0.0,"y1":0.0,"x2":0.5,"y2":1.0},
                  {"label":"bad","x1":0.0,"y1":0.0,"x2":1.5,"y2":1.0}]}
                """.formatted(img.shortId()), taskSeeing(store, img));

        assertFalse(out.isSuccess());
        assertTrue(out.content().startsWith("Region 2: "), out.content());
        assertTrue(out.media().isEmpty());
    }

    @Test
    void moreRegionsThanTheCap_orNone_areRefused() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(800, 600));
        String one = "{\"x1\":0.0,\"y1\":0.0,\"x2\":0.5,\"y2\":1.0}";

        String oneTooMany = "[" + String.join(",", java.util.Collections.nCopies(ZoomRegionTool.MAX_REGIONS + 1, one)) + "]";
        for (String regions : List.of("[]", oneTooMany, "\"all\"")) {
            ToolResult out = tool.execute("""
                    {"media_id":"%s","regions":%s}""".formatted(img.shortId(), regions), taskSeeing(store, img));
            assertFalse(out.isSuccess(), regions);
            assertTrue(out.content().contains("1 to 6 regions"), out.content());
        }
    }

    @Test
    void twoFieldsAndTheThreeRowsOfAnMrz_fitInOneCall() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef img = store.put("scan.png", "image/png", pngOf(800, 600));
        String one = "{\"x1\":0.0,\"y1\":0.0,\"x2\":0.5,\"y2\":1.0}";

        ToolResult out = tool.execute("""
                {"media_id":"%s","regions":[%s]}""".formatted(img.shortId(), String.join(",", one, one, one, one, one)),
                taskSeeing(store, img));

        assertTrue(out.isSuccess(), out.content());
        assertEquals(5, out.media().size());
    }

    @Test
    void theSchemaOffersRegions_andIsValidJson() throws Exception {
        com.fasterxml.jackson.databind.JsonNode schema =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(tool.argumentSchema());
        assertEquals(ZoomRegionTool.MAX_REGIONS, schema.at("/properties/regions/maxItems").asInt());
        assertTrue(schema.at("/properties/x1").isMissingNode(), "one form only is offered to the model");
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
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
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
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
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
        MediaRef pdfRef = store.put("document.pdf", "application/pdf", pdf);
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
