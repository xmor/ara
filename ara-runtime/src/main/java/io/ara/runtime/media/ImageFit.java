package io.ara.runtime.media;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

/**
 * Shrinks an image whose longest side exceeds a ceiling, for the copy a vision model is sent.
 *
 * <h2>Why</h2>
 * A vision model pays for an image by its pixels, before it writes a word: on a self-hosted endpoint a 300 DPI A4 scan
 * (2480 x 3508, about 9 megapixels) took tens of seconds per call, and a run that sends the document again at every turn ran
 * out of time on a few turns. The same page at the ceiling the PDF pages already use ({@link PdfPages#DEFAULT_MAX_SIDE_PX})
 * is about a third of the pixels and still well above what a model needs to read printed text. Most models shrink a large
 * image on their side anyway: shrinking it here decides how, and spares the upload and the wait.
 *
 * <h2>What it leaves alone</h2>
 * An image that already fits is not touched, not even re-encoded: its bytes go to the model exactly as they came. Only the
 * copy for the model is shrunk; the stored original stays as it is, so a tool that crops it (zoom_region) still has every
 * pixel to give.
 *
 * <h2>What it does not do</h2>
 * It does not turn the image by its EXIF orientation: the shrunk copy keeps the pixels in the order they are stored, the same
 * order zoom_region crops them in, so a region the model names on the copy is the same region on the original.
 */
public final class ImageFit {

    private ImageFit() { }

    /**
     * The image shrunk so that no side exceeds {@code maxSidePx}, encoded in the smaller of the formats asked.
     *
     * @param png  whether PNG may be produced
     * @param jpeg whether JPEG may be produced; at least one of the two
     * @return the shrunk image, or empty when it already fits or is not an image this installation reads (left to whoever
     *         sends it, as it would have been without this step)
     * @throws IOException if the image is readable but cannot be decoded or encoded
     */
    public static Optional<PdfPages.Page> toFit(byte[] image, int maxSidePx, boolean png, boolean jpeg) throws IOException {
        if (!png && !jpeg) {
            throw new IllegalArgumentException("png or jpeg must be allowed");
        }
        if (maxSidePx < 100) {
            throw new IllegalArgumentException("maxSidePx must be at least 100: " + maxSidePx);
        }
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(image))) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                return Optional.empty();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                // The size is in the header: an image that fits is never decoded.
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                int longest = Math.max(width, height);
                if (longest <= maxSidePx) {
                    return Optional.empty();
                }
                ImageReadParam param = reader.getDefaultReadParam();
                // A huge image decoded whole can take gigabytes. Reading every k-th pixel keeps the decoded image at most about
                // four times the ceiling, still at least twice it, which the smooth shrink below then brings down cleanly.
                int step = Math.max(1, longest / (2 * maxSidePx));
                param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage decoded = reader.read(0, param);
                double scale = (double) maxSidePx / longest;
                int targetWidth = Math.max(1, (int) Math.round(width * scale));
                int targetHeight = Math.max(1, (int) Math.round(height * scale));
                return Optional.of(PdfPages.smallest(shrink(decoded, targetWidth, targetHeight), png, jpeg, "the image"));
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("the image cannot be shrunk: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    /**
     * Halves the image until one more halving would pass the target, then draws it at the target. A single bilinear
     * step from a much larger image skips most of its pixels and leaves thin strokes broken; halving each time averages them.
     * The result is RGB on white, so a transparent PNG becomes the page a person would see, and JPEG has no alpha to refuse.
     */
    private static BufferedImage shrink(BufferedImage source, int targetWidth, int targetHeight) {
        BufferedImage current = source;
        int width = source.getWidth();
        int height = source.getHeight();
        do {
            width = Math.max(targetWidth, width / 2);
            height = Math.max(targetHeight, height / 2);
            BufferedImage next = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = next.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, width, height);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(current, 0, 0, width, height, null);
            } finally {
                g.dispose();
            }
            current = next;
        } while (width != targetWidth || height != targetHeight);
        return current;
    }
}
