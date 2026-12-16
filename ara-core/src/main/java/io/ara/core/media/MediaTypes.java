package io.ara.core.media;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The MIME vocabulary ARA accepts for task media, and the coarse category each of those
 * MIME types belongs to.
 *
 * <h2>Why the allowlist and the classification live in the same type</h2>
 * <p>Both are pure functions of the same {@code mimeType} string. Split across two types —
 * one holding "which MIMEs exist", another answering "what kind is this one" — they become
 * two independent enumerations of the same vocabulary, free to drift the moment one grows
 * an entry the other doesn't: adding {@code image/gif} to the allowlist while the
 * classifier still has no branch for it produces a media reference that constructs fine and
 * then fails, or silently mis-classifies, at the adapter. Here they are a single
 * {@link Map}: its key set <em>is</em> the allowlist, its value <em>is</em> the kind, so a
 * new MIME cannot be added without also declaring its category. {@link MediaKind} is nested
 * for the same reason — it is not meaningful apart from this table.
 *
 * <h2>Why the list is short</h2>
 * <p>It covers what the providers ARA speaks to actually accept today, plus the files a
 * person hands to an agent's tools or gets back from them ({@link MediaKind#FILE}), and
 * nothing else.
 * Audio and video are deliberately absent: langchain4j models them, but no ARA use case
 * needs them yet and an entry here is a contract every adapter has to honour forever.
 * Grow the table when a real case arrives, not in anticipation of one.
 *
 * <h2>Where validation happens</h2>
 * <p>{@link #normalized(String)} is called from {@link MediaRef}'s constructor, so an
 * unsupported MIME fails where the reference is built — next to the caller that supplied
 * it. The alternative, filtering unknown types out somewhere down the pipeline, turns a
 * typo into a document that silently never reaches the model.
 */
public final class MediaTypes {

    /** A file whose type nothing more specific names; also how {@link #forFileName} answers an unknown extension. */
    public static final String OCTET_STREAM = "application/octet-stream";
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    private static final String ODT = "application/vnd.oasis.opendocument.text";
    private static final String ODS = "application/vnd.oasis.opendocument.spreadsheet";
    private static final String ODP = "application/vnd.oasis.opendocument.presentation";

    /**
     * The whole vocabulary: allowlist and classification in one table.
     *
     * <p>Kept as MIME → kind (rather than a set plus a switch) precisely so the two cannot
     * disagree — see the class javadoc.
     */
    private static final Map<String, MediaKind> VOCABULARY = Map.ofEntries(
            Map.entry("image/png",       MediaKind.IMAGE),
            Map.entry("image/jpeg",      MediaKind.IMAGE),
            Map.entry("image/webp",      MediaKind.IMAGE),
            Map.entry("application/pdf", MediaKind.DOCUMENT),
            Map.entry("text/plain",      MediaKind.TEXT),
            Map.entry("text/markdown",   MediaKind.TEXT),
            Map.entry("text/csv",        MediaKind.TEXT),
            Map.entry(DOCX,              MediaKind.FILE),
            Map.entry(XLSX,              MediaKind.FILE),
            Map.entry(PPTX,              MediaKind.FILE),
            Map.entry(ODT,               MediaKind.FILE),
            Map.entry(ODS,               MediaKind.FILE),
            Map.entry(ODP,               MediaKind.FILE),
            Map.entry("application/zip", MediaKind.FILE),
            Map.entry("application/json", MediaKind.FILE),
            Map.entry(OCTET_STREAM,      MediaKind.FILE)
    );

    /**
     * The type of a file by its extension, for the names this vocabulary has a type for. Kept beside
     * {@link #VOCABULARY} so that a type added there is a line away from the extension that names it.
     */
    private static final Map<String, String> BY_EXTENSION = Map.ofEntries(
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("txt", "text/plain"),
            Map.entry("md", "text/markdown"),
            Map.entry("csv", "text/csv"),
            Map.entry("docx", DOCX),
            Map.entry("xlsx", XLSX),
            Map.entry("pptx", PPTX),
            Map.entry("odt", ODT),
            Map.entry("ods", ODS),
            Map.entry("odp", ODP),
            Map.entry("zip", "application/zip"),
            Map.entry("json", "application/json")
    );

    private MediaTypes() {}

    /**
     * The coarse category of a media type. Adapters branch on this — a provider that takes
     * images but not documents needs to tell them apart — while the rest of ARA carries the
     * MIME string and never looks at the category at all.
     */
    public enum MediaKind {
        /** A raster image the model looks at directly. */
        IMAGE,
        /** A binary document (today: PDF) the model reads natively, layout included. */
        DOCUMENT,
        /** Text-bearing content that can be decoded and inlined as plain text. */
        TEXT,
        /**
         * A file that is kept and handed on but <b>never sent to a model</b>: an office document a person
         * attaches for an agent's tools to work on, or one those tools produce for the person to download.
         * No client lists these types among the ones it reads, and the adapters name such a file to the
         * model instead of refusing the call, because there is nothing for the model to read: the bytes are
         * for tools and people.
         *
         * <p>Why a kind and not a flag on the reference: whether a model reads a type is a property of
         * the type, decided once here, like the other kinds. A flag would let the same PDF be "for the
         * model" in one place and not in another.
         */
        FILE
    }

    /** The accepted MIME types, lowercase and without parameters. Immutable. */
    public static Set<String> allowed() {
        return VOCABULARY.keySet();
    }

    /**
     * The accepted MIME types belonging to any of {@code kinds} — how an adapter declares
     * what its provider takes ({@code ofKinds(IMAGE, TEXT)} for one with no document path).
     *
     * <p>Adapters use this instead of listing MIME strings themselves so that a type added
     * to the vocabulary is picked up by every adapter whose provider handles that category,
     * rather than quietly staying unsupported in each hand-written list.
     */
    public static Set<String> ofKinds(MediaKind... kinds) {
        Set<MediaKind> wanted = Set.of(kinds);
        return VOCABULARY.entrySet().stream()
                .filter(e -> wanted.contains(e.getValue()))
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Returns {@code mimeType} in canonical form (trimmed, lowercase), or throws if it is
     * not in {@link #allowed()}.
     *
     * <p>MIME parameters ({@code text/plain; charset=utf-8}) are <em>not</em> stripped: they
     * make the value fail the allowlist. Accepting them would mean deciding which parameters
     * are meaningful — a question no caller has asked yet, and one that ends with two values
     * that mean the same thing hashing differently.
     *
     * @throws IllegalArgumentException if {@code mimeType} is not an accepted type
     */
    public static String normalized(String mimeType) {
        String canonical = canonicalize(mimeType);
        if (!VOCABULARY.containsKey(canonical)) {
            throw new IllegalArgumentException(
                    "Unsupported media type '" + mimeType + "' — accepted types are " + allowed());
        }
        return canonical;
    }

    /**
     * Returns the category of an accepted MIME type.
     *
     * @throws IllegalArgumentException if {@code mimeType} is not an accepted type
     */
    public static MediaKind kindOf(String mimeType) {
        return VOCABULARY.get(normalized(mimeType));
    }

    /**
     * The accepted type a file of this name has, by its extension (case ignored); {@link #OCTET_STREAM}
     * when the extension is missing or names no type of this vocabulary. Never throws for a name: a file
     * produced by a tool has a name, not a declared type.
     */
    public static String forFileName(String fileName) {
        Objects.requireNonNull(fileName, "fileName must not be null");
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return OCTET_STREAM;
        }
        return BY_EXTENSION.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT), OCTET_STREAM);
    }

    private static String canonicalize(String mimeType) {
        Objects.requireNonNull(mimeType, "mimeType must not be null");
        return mimeType.trim().toLowerCase(Locale.ROOT);
    }
}
