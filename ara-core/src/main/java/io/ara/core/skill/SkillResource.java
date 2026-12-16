package io.ara.core.skill;

import java.util.Objects;

/**
 * A file inside a skill's folder other than {@code SKILL.md}: a script, a reference document, a
 * template. It names the file; the bytes stay in the {@link SkillCatalog}, read with
 * {@link SkillCatalog#readResource}, so a skill with a large template costs nothing to list.
 *
 * <p><b>{@code path} is relative and stays inside the folder</b>: forward slashes, no leading
 * {@code /}, no {@code .} or {@code ..} segment, no backslash. A skill's files are copied to disk to
 * be run, and a path such as {@code ../../etc/cron.d/x} would otherwise be written outside the
 * folder. Refusing it here means no reader, store or copier has to remember the check.
 *
 * <p>Immutable.
 *
 * @param path      the file's path inside the skill's folder, e.g. {@code scripts/unpack.py}
 * @param mediaType the file's media type as the reader decided it, e.g. {@code text/x-python}
 * @param sizeBytes the file's size
 */
public record SkillResource(String path, String mediaType, long sizeBytes) {

    public SkillResource {
        requireSafePath(path);
        Objects.requireNonNull(mediaType, "mediaType must not be null");
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("resource '" + path + "': sizeBytes must be >= 0, was " + sizeBytes);
        }
    }

    private static void requireSafePath(String path) {
        Objects.requireNonNull(path, "path must not be null");
        boolean safe = !path.isEmpty() && !path.startsWith("/") && !path.contains("\\") && !path.endsWith("/");
        if (safe) {
            for (String segment : path.split("/", -1)) {
                if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                    safe = false;
                    break;
                }
            }
        }
        if (!safe) {
            throw new IllegalArgumentException("resource path '" + path + "' must be relative to the skill's folder: "
                    + "forward slashes, no leading '/', no empty, '.' or '..' segment");
        }
    }
}
