package io.ara.runtime.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ara.core.agent.AgentTask;
import io.ara.core.media.MediaAccess;
import io.ara.core.media.MediaRef;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolResult;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.imageio.ImageIO;

/**
 * {@code zoom_region}: re-renders a region of a document the session has already seen, at a much higher
 * resolution than the page the model was shown, and returns the zoomed crop for it to read again.
 *
 * <h2>Why a tool and not a repair step</h2>
 * <p>A page rendered for a vision model is drawn at {@link PdfPages#DEFAULT_DPI}: small printed characters
 * can be misread at that scale, and asking the model to read the same image again changes nothing — at
 * temperature 0 it gives the same reading. What does change the reading is a <em>different image</em>: the
 * same region drawn from the original PDF at several times the resolution. This tool produces that image on
 * demand, inside the agent's own loop: the model — or a rule of the agent's contract that rejected an answer —
 * decides when a part of the document deserves a closer look, calls the tool, and reads the crop it gets back.
 * What it then reports still comes from the document, read better: the tool returns an image, never a value.
 *
 * <h2>How it renders</h2>
 * <p>For a PDF the region is drawn from the original bytes with PDFBox — not cropped out of the page the model
 * saw, which would enlarge pixels without adding information — at the scale that makes the crop's longest side
 * {@link #MAX_SIDE_PX}, up to {@link #MAX_ZOOM_DPI}. So a narrower region is drawn larger: a model that narrows
 * its region after a first zoom gets bigger characters, which is the point of narrowing. An image placed small
 * on its page holds more detail than a fixed resolution would draw: an image of 600 ppi rendered at 400 DPI loses
 * a third of its pixels exactly where the characters are smallest. For an
 * image there is no original to re-render: the region is cropped from the bitmap itself, which frames it
 * (the model sees it alone, larger on screen) but adds no detail; the result says so. Regions are fractions
 * of the page as the model saw it (0 the left or top edge, 1 the right or bottom), matching the coordinate
 * system of the page images the adapter produced, so the model can aim from what it already looked at.
 *
 * <p>The zoomed crop is stored with {@link MediaAccess#put}, so it enters the session's visible media — a
 * later {@code view_media} or another zoom can reach it — and is returned as result media, which the adapter
 * places in front of the model like any tool-produced image ({@code ToolReturnsImageExample} shows the whole
 * flow).
 *
 * <h2>Several regions in one call</h2>
 * <p>A call takes up to {@link #MAX_REGIONS} regions, each with a label. Every tool call is a turn with the
 * model, which pays for the whole conversation again, so re-reading two fields in two calls costs about twice
 * what re-reading them in one does. The label exists for the way back: with several crops in one result the
 * model has to know which image is which field, so each crop carries its number and label in its note and its
 * label in its name. The cap is there because the more crops come back together, the easier they are to mix up.
 * It is not lower because a single re-read can need them all: two or three doubtful fields plus the rows of an
 * MRZ, each in its own crop, and a call refused for one region too many is a turn lost.
 * A call with the coordinates at the top level, the form the tool had before, is read as one unlabelled region.
 *
 * <h2>A margin around what was asked</h2>
 * <p>A model places its region by eye on a downscaled page, and a region a little short cuts the last characters
 * of what it wanted to read: the next turn is spent asking for the same thing again, wider. So every region is
 * drawn with {@link #MARGIN} of its own width added on the left and on the right and as much of its height above
 * and below, stopping at the edges of the page. It is a share of the region and not of the page, so a thin band
 * around one line of text stays a thin band and does not take in the lines next to it.
 *
 * <h2>Limits are refused, not applied</h2>
 * <p>Same rule as {@link PdfPages}: coordinates outside 0–1 or an empty region are refused with the reason
 * rather than clamped; a page that does not exist is refused; the longest side of the crop is capped at
 * {@link #MAX_SIDE_PX} by lowering the scale (a crop larger than a model keeps of an image costs tokens for
 * nothing); the render runs under a {@link #TIMEOUT} like a full-page render, so a pathological document
 * fails instead of hanging the run.
 *
 * <p>It follows {@code view_media} in every structural choice: it needs the run ({@link #execute(String)}
 * fails, only the task-aware form works), reads through the run's {@link MediaAccess} so an id outside the
 * session is refused as for every other tool, and is added by {@link MediaToolRegistry} only when the agent
 * lists it — an agent that never listed it keeps the prompt it always had.
 *
 * <p>Stateless; thread-safe.
 */
public final class ZoomRegionTool implements AraTool {

    public static final String TOOL_ID = "zoom_region";

    /**
     * The highest resolution a crop is drawn at: twice the 600 ppi a high-resolution image placed in a page can
     * carry, so its characters come out large; beyond it a smaller region would only enlarge pixels that carry
     * nothing more.
     */
    public static final float MAX_ZOOM_DPI = 1200f;
    /** The longest side of the crop, in pixels: above what a vision model keeps of an image, bounded tokens. */
    public static final int MAX_SIDE_PX = 1600;
    /** How much of its own width, and height, a region is extended by on each side. */
    static final double MARGIN = 0.06;
    /** The most regions one call may ask for. */
    public static final int MAX_REGIONS = 6;
    /** A label is a field name, not a sentence: it goes into the crop's file name and its note. */
    private static final int MAX_LABEL_CHARS = 40;
    /** How long the render of one page may take — the same per-document budget as {@link PdfPages#DEFAULT_TIMEOUT}. */
    public static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** The longest side of the page drawn while zooming, in pixels: bounds the transient buffer of a huge page. */
    private static final int MAX_PAGE_SIDE_PX = 10_000;
    /** A crop smaller than this in pixels is a coordinates mistake, not a readable image. */
    private static final int MIN_SIDE_PX = 16;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override public String toolId() { return TOOL_ID; }

    @Override
    public String description() {
        return "Re-renders regions of a document you have already seen, at a much higher resolution, and shows "
                + "you the zoomed crops. Use it when a small printed detail is hard to read or a check reported a "
                + "possible misreading. Give the id printed next to the document's name and up to " + MAX_REGIONS
                + " regions, each with a label naming what you want to read and its position as fractions of the "
                + "page (0 the left or top edge, 1 the right or bottom). If you need to re-read several fields, ask "
                + "for all of them in one call. You get one image per region, numbered and labelled in the same "
                + "order. A crop replaces no value: read it and report what it prints.";
    }

    @Override
    public String argumentSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "media_id": { "type": "string", "description": "Id of the document, as printed in \\"(id xxxxxxxxxxxx)\\"" },
                    "regions": {
                      "type": "array",
                      "minItems": 1,
                      "maxItems": %d,
                      "description": "The regions to zoom, one image each",
                      "items": {
                        "type": "object",
                        "properties": {
                          "label": { "type": "string", "description": "What you want to read there, e.g. the name of the field" },
                          "page":  { "type": "integer", "description": "Page of the region, 0-based (PDF only; omit for an image)" },
                          "x1":    { "type": "number", "description": "Left edge of the region, 0 to 1" },
                          "y1":    { "type": "number", "description": "Top edge of the region, 0 to 1" },
                          "x2":    { "type": "number", "description": "Right edge of the region, 0 to 1 (must exceed x1)" },
                          "y2":    { "type": "number", "description": "Bottom edge of the region, 0 to 1 (must exceed y1)" }
                        },
                        "required": ["label", "x1", "y1", "x2", "y2"]
                      }
                    }
                  },
                  "required": ["media_id", "regions"]
                }""".formatted(MAX_REGIONS);
    }

    @Override
    public ToolResult execute(String argumentJson) {
        return ToolResult.failure(TOOL_ID, "zoom_region needs the run it is called from");
    }

    @Override
    public ToolResult execute(String argumentJson, AgentTask task) {
        MediaAccess access = task.runContext().mediaAccess().orElse(null);
        if (access == null) {
            return ToolResult.failure(TOOL_ID, "This run has no media store, so there is nothing to zoom.");
        }
        JsonNode args;
        try {
            args = MAPPER.readTree(argumentJson);
        } catch (Exception e) {
            return ToolResult.failure(TOOL_ID, "Invalid arguments: " + e.getMessage());
        }
        JsonNode id = args.get("media_id");
        if (id == null || !id.isTextual() || id.asText().isBlank()) {
            return ToolResult.failure(TOOL_ID, "Invalid arguments: missing required text field 'media_id'");
        }
        List<Request> requests;
        try {
            requests = Request.allOf(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.failure(TOOL_ID, e.getMessage());
        }
        try {
            MediaRef source = access.resolve(id.asText().trim()).orElse(null);
            if (source == null) {
                return ToolResult.failure(TOOL_ID, "No media with id '" + id.asText().trim()
                        + "' in this conversation. Use an id printed next to a media name.");
            }
            byte[] bytes = access.read(source);   // a uri-backed reference says here that its bytes are not ours
            String mime = source.mimeType();
            boolean image = PdfPages.PNG.equals(mime) || PdfPages.JPEG.equals(mime);
            // Every crop is made before any is stored: a region that cannot be drawn fails the call
            // without leaving the crops of the others in the session.
            List<Crop> crops = new ArrayList<>();
            for (Request request : requests) {
                crops.add(image
                        ? cropImage(source.name(), bytes, request.region())
                        : renderPdf(source.name(), bytes, request.region(), request.page()));
            }
            List<MediaRef> zoomed = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            for (int i = 0; i < crops.size(); i++) {
                Crop crop = crops.get(i);
                String label = requests.get(i).label();
                zoomed.add(access.put(nameFor(crop.name(), label), PdfPages.PNG, crop.bytes()));
                notes.add(label == null && crops.size() == 1
                        ? crop.note()
                        : "Image " + (i + 1) + (label == null ? "" : ", " + label) + ": " + crop.note());
            }
            return ToolResult.success(TOOL_ID, String.join("\n", notes), zoomed);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ToolResult.failure(TOOL_ID, e.getMessage());
        } catch (Exception e) {
            return ToolResult.failure(TOOL_ID, "Could not zoom: " + e.getMessage());
        }
    }

    private static String nameFor(String cropName, String label) {
        if (label == null) {
            return cropName;
        }
        String safe = label.replaceAll("[^\\p{L}\\p{N}_. -]", "_");
        return cropName.replaceFirst(" ?zoom\\.png$", "") + " - " + safe + " zoom.png";
    }

    /** One region asked for: where it is, on which page, and what the caller called it ({@code null} if nothing). */
    private record Request(String label, JsonNode page, Region region) {

        static List<Request> allOf(JsonNode args) {
            JsonNode regions = args.get("regions");
            if (regions == null || regions.isNull()) {
                return List.of(new Request(null, args.get("page"), Region.of(args)));
            }
            if (!regions.isArray() || regions.isEmpty() || regions.size() > MAX_REGIONS) {
                throw new IllegalArgumentException("Invalid arguments: 'regions' must be a list of 1 to "
                        + MAX_REGIONS + " regions");
            }
            List<Request> requests = new ArrayList<>();
            for (int i = 0; i < regions.size(); i++) {
                JsonNode item = regions.get(i);
                Region region;
                try {
                    region = Region.of(item);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Region " + (i + 1) + ": " + e.getMessage());
                }
                // A page given once, beside the list, is the page of every region that names none.
                requests.add(new Request(labelOf(item), item.has("page") ? item.get("page") : args.get("page"), region));
            }
            return requests;
        }

        private static String labelOf(JsonNode item) {
            String label = item.path("label").asText("").strip();
            if (label.isEmpty()) {
                return null;
            }
            return label.length() > MAX_LABEL_CHARS ? label.substring(0, MAX_LABEL_CHARS) : label;
        }
    }

    /** The region arguments, validated where the caller's mistake is: refused with the reason, never clamped. */
    private record Region(double x1, double y1, double x2, double y2) {

        static Region of(JsonNode args) {
            double[] c = new double[4];
            String[] names = {"x1", "y1", "x2", "y2"};
            for (int i = 0; i < 4; i++) {
                JsonNode v = args.get(names[i]);
                if (v == null || !v.isNumber()) {
                    throw new IllegalArgumentException("Invalid arguments: '" + names[i]
                            + "' must be a number between 0 and 1 (a fraction of the page)");
                }
                c[i] = v.asDouble();
                if (c[i] < 0 || c[i] > 1) {
                    throw new IllegalArgumentException("Invalid arguments: '" + names[i] + "' is " + c[i]
                            + " but the region is given in fractions of the page, each between 0 and 1");
                }
            }
            if (c[2] - c[0] <= 0 || c[3] - c[1] <= 0) {
                throw new IllegalArgumentException("Invalid arguments: the region is empty; x2 must exceed x1 and y2 exceed y1");
            }
            // After the checks: they are about what the caller asked for, and the margin is ours.
            return new Region(c[0], c[1], c[2], c[3]).withMargin();
        }

        private Region withMargin() {
            double dx = (x2 - x1) * MARGIN;
            double dy = (y2 - y1) * MARGIN;
            return new Region(Math.max(0, x1 - dx), Math.max(0, y1 - dy), Math.min(1, x2 + dx), Math.min(1, y2 + dy));
        }
    }

    /** One zoomed crop: its encoded PNG bytes, its name and what the result line says about it. */
    private record Crop(String name, byte[] bytes, String note) { }

    /** A drawn region and the resolution it was drawn at. */
    private record Drawn(byte[] png, int dpi) { }

    /** Draws the region of page {@code pageArg} (0-based) of a PDF, at up to {@link #MAX_ZOOM_DPI}. */
    private Crop renderPdf(String documentName, byte[] pdf, Region region, JsonNode pageArg) throws IOException {
        if (pageArg != null && !pageArg.isNull() && (!pageArg.isInt() || pageArg.asInt() < 0)) {
            throw new IllegalArgumentException("Invalid arguments: 'page' must be a page number starting at 0");
        }
        int page = pageArg == null || pageArg.isNull() ? 0 : pageArg.asInt();
        String base = baseName(documentName);
        String label = base + " - page " + (page + 1) + " zoom.png";
        Drawn drawn;
        try {
            drawn = render(pdf, page, region);
        } catch (IOException e) {
            throw new IOException(e.getMessage().startsWith("page ") ? "cannot zoom " + base + ": " + e.getMessage() : e.getMessage(), e);
        }
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(drawn.png()));
        String note = "Zoomed " + base + " page " + (page + 1) + " at " + drawn.dpi() + " DPI: "
                + image.getWidth() + "x" + image.getHeight() + " px. Read it and report what it prints.";
        return new Crop(label, drawn.png(), note);
    }

    /**
     * Draws the region of one page of a PDF, under {@link #TIMEOUT} like a full-document render, at the scale that
     * brings the crop's longest side to {@link #MAX_SIDE_PX}, bounded by {@link #MAX_ZOOM_DPI}: a smaller region is
     * drawn at a higher resolution, never at a lower one.
     */
    private static Drawn render(byte[] pdf, int page, Region region) throws IOException {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Drawn> job = executor.submit(() -> draw(pdf, page, region));
            try {
                return job.get(TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                job.cancel(true);
                throw new IOException("drawing the page took longer than " + TIMEOUT.toSeconds()
                        + " seconds: it is too complex to zoom");
            } catch (InterruptedException e) {
                job.cancel(true);
                Thread.currentThread().interrupt();
                throw new IOException("drawing the page was interrupted");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                throw cause instanceof IOException io ? io : new IOException(explain(cause), cause);
            }
        }
    }

    private static Drawn draw(byte[] pdf, int page, Region region) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            if (doc.getNumberOfPages() == 0) {
                throw new IOException("the PDF has no pages");
            }
            if (page >= doc.getNumberOfPages()) {
                throw new IOException("page " + (page + 1) + ": the PDF has " + doc.getNumberOfPages() + " pages");
            }
            PDFRenderer renderer = new PDFRenderer(doc);
            // Subsampling like PdfPages: a scan is a big image drawn small, decode it at the size it is drawn.
            renderer.setSubsamplingAllowed(true);
            PDPage pdPage = doc.getPage(page);
            PDRectangle box = pdPage.getCropBox();
            int rotation = Math.floorMod(pdPage.getRotation(), 360);
            boolean upright = rotation == 0;
            // The region's sides in points, in the orientation the model saw the page (a quarter turn swaps them).
            float shownWidthPt = rotation % 180 == 0 ? box.getWidth() : box.getHeight();
            float shownHeightPt = rotation % 180 == 0 ? box.getHeight() : box.getWidth();
            float longestRegionPt = Math.max(shownWidthPt * (float) (region.x2() - region.x1()),
                    shownHeightPt * (float) (region.y2() - region.y1()));
            float scale = longestRegionPt > 0
                    ? Math.min(MAX_ZOOM_DPI / 72f, MAX_SIDE_PX / longestRegionPt) : MAX_ZOOM_DPI / 72f;
            BufferedImage crop;
            if (upright) {
                // Only the region is drawn: the crop box narrowed to it (PDFBox draws the crop box), so the scale
                // costs the region's pixels, not a whole page's — a whole page at the highest resolution is hundreds of MB.
                float left = box.getLowerLeftX() + box.getWidth() * (float) region.x1();
                float right = box.getLowerLeftX() + box.getWidth() * (float) region.x2();
                float top = box.getUpperRightY() - box.getHeight() * (float) region.y1();
                float bottom = box.getUpperRightY() - box.getHeight() * (float) region.y2();
                pdPage.setCropBox(new PDRectangle(left, bottom, right - left, top - bottom));
                crop = drawPage(renderer, page, scale);
                checkSize(page, crop.getWidth(), crop.getHeight());
            } else {
                // A rotated page: the region is cut out of the whole page drawn as the model saw it, the scale
                // lowered so that page stays bounded.
                float longestPagePt = Math.max(box.getWidth(), box.getHeight());
                if (longestPagePt > 0) {
                    scale = Math.min(scale, MAX_PAGE_SIDE_PX / longestPagePt);
                }
                BufferedImage full = drawPage(renderer, page, scale);
                int x1 = pixel(region.x1(), full.getWidth());
                int y1 = pixel(region.y1(), full.getHeight());
                int x2 = pixel(region.x2(), full.getWidth());
                int y2 = pixel(region.y2(), full.getHeight());
                checkSize(page, x2 - x1, y2 - y1);
                crop = full.getSubimage(x1, y1, x2 - x1, y2 - y1);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(crop, "png", out)) {
                throw new IOException("no PNG writer is available to zoom page " + (page + 1));
            }
            return new Drawn(out.toByteArray(), Math.round(scale * 72f));
        }
    }

    private static BufferedImage drawPage(PDFRenderer renderer, int page, float scale) throws IOException {
        try {
            return renderer.renderImage(page, scale, ImageType.RGB);
        } catch (IOException | RuntimeException e) {
            throw new IOException("page " + (page + 1) + ": " + explain(e), e);
        }
    }

    private static void checkSize(int page, int width, int height) throws IOException {
        if (width < MIN_SIDE_PX || height < MIN_SIDE_PX) {
            throw new IOException("page " + (page + 1) + ": the region is " + width + "x" + height
                    + " px at this scale; widen it");
        }
    }

    /** Cuts the region out of an image: framing only — the note says no detail is added beyond what the model saw. */
    private Crop cropImage(String fileName, byte[] bytes, Region region) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        if (image == null) {
            throw new IOException("the image cannot be read: " + baseName(fileName));
        }
        int x1 = pixel(region.x1(), image.getWidth());
        int y1 = pixel(region.y1(), image.getHeight());
        int x2 = pixel(region.x2(), image.getWidth());
        int y2 = pixel(region.y2(), image.getHeight());
        if (x2 - x1 < MIN_SIDE_PX || y2 - y1 < MIN_SIDE_PX) {
            throw new IOException("the region is " + (x2 - x1) + "x" + (y2 - y1) + " px; widen it");
        }
        BufferedImage crop = image.getSubimage(x1, y1, x2 - x1, y2 - y1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(crop, "png", out)) {
            throw new IOException("no PNG writer is available to crop " + baseName(fileName));
        }
        String base = baseName(fileName);
        String name = base + " zoom.png";
        return new Crop(name, out.toByteArray(), "Cropped " + base + " to " + crop.getWidth() + "x" + crop.getHeight()
                + " px. An image has no higher resolution behind it: this frames the region, it adds no detail.");
    }

    private static String baseName(String name) {
        String base = name.toLowerCase(Locale.ROOT).endsWith(".pdf") || name.toLowerCase(Locale.ROOT).endsWith(".jpg")
                || name.toLowerCase(Locale.ROOT).endsWith(".jpeg") || name.toLowerCase(Locale.ROOT).endsWith(".png")
                ? name.substring(0, name.length() - 4) : name;
        return base.isBlank() ? "document" : base;
    }

    private static int pixel(double fraction, int size) {
        return (int) Math.max(0, Math.min(size, Math.round(fraction * size)));
    }

    /** What went wrong, in words a person can act on — the same explanations as {@link PdfPages}. */
    private static String explain(Throwable e) {
        if (e instanceof org.apache.pdfbox.filter.MissingImageReaderException) {
            return "the PDF contains images in a format this installation cannot read (JPEG 2000 or JBIG2, usually a scan): "
                    + "it needs the jai-imageio or jbig2-imageio library. " + e.getMessage();
        }
        if (e instanceof OutOfMemoryError) {
            return "the page is too large to draw at the zoom resolution";
        }
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
