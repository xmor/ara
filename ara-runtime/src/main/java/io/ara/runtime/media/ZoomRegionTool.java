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
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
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
 * (a date in dot-matrix embossing, a serial number) can be misread at that scale, and asking the model to
 * read the same image again changes nothing — at temperature 0 it gives the same reading, which is why the
 * {@code Icao9303MrzValidator} reports a mismatch instead of trying to repair it. What does change the
 * reading is a <em>different image</em>: the same region drawn from the original PDF at several times the
 * resolution. This tool produces that image on demand, inside the agent's own loop: the model — or a prompt
 * rule driven by a validator report — decides when a field deserves a closer look, calls the tool, and reads
 * the crop it gets back. The value it then reports still comes from the printed (visual) zone, read better:
 * nothing is ever corrected from another source, which keeps the rule that a checker compares readings while
 * the answer transcribes the document.
 *
 * <h2>How it renders</h2>
 * <p>For a PDF the region is drawn from the original bytes with PDFBox, at up to {@link #ZOOM_DPI} —
 * not cropped out of the page the model saw, which would enlarge pixels without adding information. For an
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

    /** The resolution the crop is drawn at, unless the side cap lowers it: 4 to 8 times a 50–100 DPI page image. */
    public static final float ZOOM_DPI = 400f;
    /** The longest side of the crop, in pixels: above what a vision model keeps of an image, bounded tokens. */
    public static final int MAX_SIDE_PX = 1600;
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
        return "Re-renders a region of a document you have already seen, at a much higher resolution, and shows "
                + "you the zoomed crop. Use it when a small printed detail is hard to read or a check reported a "
                + "possible misreading: give the id printed next to the document's name, the page (0-based, PDF "
                + "only) and the region as fractions of the page (0 the left or top edge, 1 the right or bottom). "
                + "The crop you get back replaces no value: read it and report what it prints.";
    }

    @Override
    public String argumentSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "media_id": { "type": "string", "description": "Id of the document, as printed in \\"(id xxxxxxxxxxxx)\\"" },
                    "page":     { "type": "integer", "description": "Page to zoom, 0-based (PDF only; omit for an image)" },
                    "x1":       { "type": "number", "description": "Left edge of the region, 0 to 1" },
                    "y1":       { "type": "number", "description": "Top edge of the region, 0 to 1" },
                    "x2":       { "type": "number", "description": "Right edge of the region, 0 to 1 (must exceed x1)" },
                    "y2":       { "type": "number", "description": "Bottom edge of the region, 0 to 1 (must exceed y1)" }
                  },
                  "required": ["media_id", "x1", "y1", "x2", "y2"]
                }""";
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
        Region region;
        try {
            region = Region.of(args);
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
            Crop crop = PdfPages.PNG.equals(mime) || PdfPages.JPEG.equals(mime)
                    ? cropImage(source.name(), bytes, region)
                    : renderPdf(source.name(), bytes, region, args.get("page"));
            MediaRef zoomed = access.put(crop.name(), PdfPages.PNG, crop.bytes());
            return ToolResult.success(TOOL_ID, crop.note(), List.of(zoomed));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ToolResult.failure(TOOL_ID, e.getMessage());
        } catch (Exception e) {
            return ToolResult.failure(TOOL_ID, "Could not zoom: " + e.getMessage());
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
            return new Region(c[0], c[1], c[2], c[3]);
        }
    }

    /** One zoomed crop: its encoded PNG bytes, its name and what the result line says about it. */
    private record Crop(String name, byte[] bytes, String note) { }

    /** Draws the region of page {@code pageArg} (0-based) of a PDF at up to {@link #ZOOM_DPI}. */
    private Crop renderPdf(String documentName, byte[] pdf, Region region, JsonNode pageArg) throws IOException {
        if (pageArg != null && !pageArg.isNull() && (!pageArg.isInt() || pageArg.asInt() < 0)) {
            throw new IllegalArgumentException("Invalid arguments: 'page' must be a page number starting at 0");
        }
        int page = pageArg == null || pageArg.isNull() ? 0 : pageArg.asInt();
        String base = baseName(documentName);
        String label = base + " - page " + (page + 1) + " zoom.png";
        byte[] png;
        try {
            png = render(pdf, page, region);
        } catch (IOException e) {
            throw new IOException(e.getMessage().startsWith("page ") ? "cannot zoom " + base + ": " + e.getMessage() : e.getMessage(), e);
        }
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        String note = "Zoomed " + base + " page " + (page + 1) + " at " + Math.round(ZOOM_DPI) + " DPI: "
                + image.getWidth() + "x" + image.getHeight() + " px. Read it and report what it prints.";
        return new Crop(label, png, note);
    }

    /**
     * Renders one page of a PDF and cuts the region out, under {@link #TIMEOUT} like a full-document render.
     * The page is drawn whole at the region's scale (PDFBox has no region render), the scale chosen so the
     * crop's longest side reaches the cap first: small regions are therefore drawn sharper than the cap alone
     * would suggest, never blurrier.
     */
    private static byte[] render(byte[] pdf, int page, Region region) throws IOException {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<byte[]> job = executor.submit(() -> draw(pdf, page, region));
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

    private static byte[] draw(byte[] pdf, int page, Region region) throws IOException {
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
            PDRectangle box = doc.getPage(page).getCropBox();
            // The scale the zoom DPI wishes, lowered twice: once so the crop's longest side fits the cap
            // (the crop is what the model sees), once so the whole page buffer stays bounded (the page is
            // drawn whole even though only the region is kept).
            float longestRegionPt = Math.max(box.getWidth() * (float) (region.x2() - region.x1()),
                    box.getHeight() * (float) (region.y2() - region.y1()));
            float scale = Math.min(ZOOM_DPI / 72f, longestRegionPt > 0 ? MAX_SIDE_PX / longestRegionPt : ZOOM_DPI / 72f);
            float longestPagePt = Math.max(box.getWidth(), box.getHeight());
            if (longestPagePt > 0) {
                scale = Math.min(scale, MAX_PAGE_SIDE_PX / longestPagePt);
            }
            BufferedImage full;
            try {
                full = renderer.renderImage(page, scale, ImageType.RGB);
            } catch (IOException | RuntimeException e) {
                throw new IOException("page " + (page + 1) + ": " + explain(e), e);
            }
            int x1 = pixel(region.x1(), full.getWidth());
            int y1 = pixel(region.y1(), full.getHeight());
            int x2 = pixel(region.x2(), full.getWidth());
            int y2 = pixel(region.y2(), full.getHeight());
            if (x2 - x1 < MIN_SIDE_PX || y2 - y1 < MIN_SIDE_PX) {
                throw new IOException("page " + (page + 1) + ": the region is " + (x2 - x1) + "x" + (y2 - y1)
                        + " px at this scale; widen it");
            }
            BufferedImage crop = full.getSubimage(x1, y1, x2 - x1, y2 - y1);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(crop, "png", out)) {
                throw new IOException("no PNG writer is available to zoom page " + (page + 1));
            }
            return out.toByteArray();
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
