package io.ara.runtime.llm;

import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.media.MediaAdaptation;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaResolver;
import io.ara.runtime.media.ImageFit;
import io.ara.runtime.media.PdfPages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Flow;

/**
 * Sends the model a shrunk copy of every PNG or JPEG image whose longest side exceeds a ceiling ({@link ImageFit} says why).
 *
 * <p>The runtime puts it on every agent's client, where the media store's resolver is attached, so it holds for whatever brings
 * an image in: an upload, a tool result, a page a client drew from a PDF is already within the ceiling and passes untouched.
 * A client that wants a lower ceiling for its model wraps itself in one more of these: the lower ceiling wins, since an image
 * that fits the higher one is shrunk again by the lower.
 *
 * <p>The copy keeps the original's id with a suffix, as the pages of a PDF do: the short id a model is shown is the same, so a
 * tool the model hands that id to (zoom_region) finds the stored original, with all its pixels. The copy never enters the
 * store: it is a detail of the call.
 *
 * <p>A ReAct run sends the same image at every turn, so the copies are kept, a few at a time ({@link #CACHE_ENTRIES}), keyed
 * by the image's id, a digest of its bytes: the same image always lands on the same entry. The verdict that an image already
 * fits is kept as well, so an image is read at most once.
 */
public final class ImageFitLlmClient extends DelegatingLlmClient {

    private static final Logger log = LoggerFactory.getLogger(ImageFitLlmClient.class);

    /** The ceiling the runtime applies to every agent: the same as for the pages of a PDF. */
    public static final int DEFAULT_MAX_SIDE_PX = PdfPages.DEFAULT_MAX_SIDE_PX;
    /** How many images are remembered; a shrunk copy is a few hundred KB, so a few dozen stay well under the size of one scan. */
    static final int CACHE_ENTRIES = 32;
    private static final String SUFFIX = "#fit";

    private final int maxSidePx;
    /** Access-ordered, least recently used first out. Empty means "fits as it is". Guarded by itself. */
    private final Map<String, Optional<PdfPages.Page>> fitted = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Optional<PdfPages.Page>> eldest) {
            return size() > CACHE_ENTRIES;
        }
    };

    /** @param maxSidePx the longest side, in pixels, of an image sent to the model; at least 100 */
    public ImageFitLlmClient(LlmClient delegate, int maxSidePx) {
        super(delegate);
        if (maxSidePx < 100) {
            throw new IllegalArgumentException("maxSidePx must be at least 100: " + maxSidePx);
        }
        this.maxSidePx = maxSidePx;
    }

    @Override
    public List<MediaAdaptation> mediaAdaptations() {
        List<MediaAdaptation> all = new ArrayList<>(delegate.mediaAdaptations());
        Set<String> types = delegate.supportedMediaTypes();
        for (String type : List.of(PdfPages.PNG, PdfPages.JPEG)) {
            if (types.contains(type)) {
                all.add(new MediaAdaptation(type, "image/*", "shrunk so that no side is over " + maxSidePx
                        + " px (the original is kept for zoom_region)"));
            }
        }
        return List.copyOf(all);
    }

    @Override
    public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) throws LlmException {
        Adapted adapted = adapt(messages, context);
        return delegate.complete(adapted.messages, adapted.context);
    }

    @Override
    public Flow.Publisher<String> stream(List<LlmMessage> messages, LlmCallContext context) {
        Adapted adapted = adapt(messages, context);
        return delegate.stream(adapted.messages, adapted.context);
    }

    private record Adapted(List<LlmMessage> messages, LlmCallContext context) { }

    /** Replaces each image over the ceiling by its shrunk copy; everything else, and a call with none, is left as it came. */
    private Adapted adapt(List<LlmMessage> messages, LlmCallContext context) {
        // A null context is a deprecated call path that carries no media either.
        if (context == null || messages.stream().noneMatch(m -> m.media().stream().anyMatch(ImageFitLlmClient::isImage))) {
            return new Adapted(messages, context);
        }
        Set<String> types = delegate.supportedMediaTypes();
        boolean png = types.contains(PdfPages.PNG);
        boolean jpeg = types.contains(PdfPages.JPEG);
        if (!png && !jpeg) {
            return new Adapted(messages, context);   // the client sends no image at all: it refuses them, not this step
        }
        MediaResolver base = context.mediaResolver();
        Map<String, byte[]> copies = new HashMap<>();
        List<LlmMessage> out = new ArrayList<>(messages.size());
        boolean changed = false;
        for (LlmMessage m : messages) {
            List<MediaRef> media = new ArrayList<>(m.media().size());
            boolean changedHere = false;
            for (MediaRef ref : m.media()) {
                Optional<PdfPages.Page> copy = isImage(ref) ? fitOf(ref, base, png, jpeg) : Optional.empty();
                if (copy.isEmpty()) {
                    media.add(ref);
                    continue;
                }
                PdfPages.Page page = copy.get();
                MediaRef shrunk = new MediaRef(ref.mediaId() + SUFFIX, page.mimeType(), nameFor(ref.name(), page.mimeType()),
                        page.bytes().length, null);
                copies.put(shrunk.mediaId(), page.bytes());
                media.add(shrunk);
                changedHere = true;
            }
            out.add(changedHere ? new LlmMessage(m.role(), m.content(), m.toolCallId(), m.toolName(), media, m.reasoning()) : m);
            changed |= changedHere;
        }
        if (!changed) {
            return new Adapted(messages, context);
        }
        MediaResolver chained = ref -> {
            byte[] copy = copies.get(ref.mediaId());
            return copy != null ? copy : base.bytesOf(ref);
        };
        return new Adapted(out, context.withMediaResolver(chained));
    }

    private static boolean isImage(MediaRef ref) {
        return (PdfPages.PNG.equals(ref.mimeType()) || PdfPages.JPEG.equals(ref.mimeType())) && !ref.isExternal();
    }

    private Optional<PdfPages.Page> fitOf(MediaRef image, MediaResolver resolver, boolean png, boolean jpeg) {
        // The key carries the formats too: a copy made as JPEG must not reach a client that now reads PNG only.
        String key = image.mediaId() + "|" + png + jpeg;
        synchronized (fitted) {
            Optional<PdfPages.Page> known = fitted.get(key);
            if (known != null) {
                return known;
            }
        }
        Optional<PdfPages.Page> copy;
        try {
            copy = ImageFit.toFit(resolver.bytesOf(image), maxSidePx, png, jpeg);
        } catch (IOException e) {
            // Java cannot decode every image a model reads (a CMYK JPEG, for one). Such an image goes as it came, as it did
            // before this step existed: refusing it would turn a slow call into a failed one. The warning says why it is large.
            log.warn("'{}' is sent at its own size: {}", image.name(), e.getMessage());
            copy = Optional.empty();
        }
        synchronized (fitted) {
            fitted.put(key, copy);
        }
        return copy;
    }

    /** The original name, its extension changed when the copy's format is not the original's ("scan.png" sent as JPEG). */
    static String nameFor(String original, String mimeType) {
        String extension = PdfPages.JPEG.equals(mimeType) ? ".jpg" : ".png";
        String lower = original.toLowerCase(java.util.Locale.ROOT);
        boolean same = PdfPages.JPEG.equals(mimeType)
                ? lower.endsWith(".jpg") || lower.endsWith(".jpeg") : lower.endsWith(".png");
        if (same) {
            return original;
        }
        // Only an image extension is replaced: any other dot is part of the name ("scan 2026.12.17").
        String base = lower.endsWith(".jpeg") ? original.substring(0, original.length() - 5)
                : lower.endsWith(".jpg") || lower.endsWith(".png") ? original.substring(0, original.length() - 4) : original;
        return base + extension;
    }
}
