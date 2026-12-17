package io.ara.runtime.media;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.filter.MissingImageReaderException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;

/**
 * A {@link PDFRenderer} that fails a page when one of its images cannot be decoded.
 *
 * <p>PDFBox on its own logs such a failure and keeps drawing, so the page comes back without the picture. For a scan the picture
 * <em>is</em> the page: a vision model would be handed a blank sheet and could answer from nothing, with no sign to the caller
 * that anything went wrong. Every image counts, a logo as much as a scan, because from here there is no telling which one
 * carries the content. Scanning the page for blankness after the fact was discarded for the same reason: a page with a printed
 * header and a missing scan is not blank.
 *
 * <p>The failure is remembered and thrown after the page is drawn: an exception thrown from inside the drawer is caught by
 * PDFBox's own handling of the operator that draws the image, which is exactly the swallowing this class exists to undo.
 *
 * <p>Not thread-safe, like the {@code PDFRenderer} it extends: one instance per document being drawn.
 */
final class StrictPdfRenderer extends PDFRenderer {

    private Exception imageFailure;

    StrictPdfRenderer(PDDocument document) {
        super(document);
    }

    /**
     * Draws one page in RGB.
     *
     * @throws MissingImageReaderException if the page holds an image in a format with no decoder installed
     * @throws IOException if the page cannot be drawn, or holds an image that cannot be decoded
     */
    BufferedImage drawRgb(int page, float scale) throws IOException {
        imageFailure = null;
        BufferedImage image = renderImage(page, scale, ImageType.RGB);
        if (imageFailure instanceof MissingImageReaderException missing) {
            throw missing;
        }
        if (imageFailure != null) {
            throw new IOException("an image in it could not be read, the file may be damaged: " + imageFailure, imageFailure);
        }
        return image;
    }

    private void remember(Exception failure) {
        if (imageFailure == null) {
            imageFailure = failure;
        }
    }

    @Override
    protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
        return new PageDrawer(parameters) {
            @Override
            public void drawImage(PDImage image) throws IOException {
                try {
                    super.drawImage(image);
                } catch (IOException | RuntimeException e) {
                    remember(e);
                    throw e;
                }
            }

            // Some images fail before drawImage is reached (a JPEG 2000 image without a colour space is decoded while its
            // object is being built), and only surface here.
            @Override
            protected void operatorException(Operator operator, List<COSBase> operands, IOException e) throws IOException {
                if (e instanceof MissingImageReaderException) {
                    remember(e);
                }
                super.operatorException(operator, operands, e);
            }
        };
    }
}
