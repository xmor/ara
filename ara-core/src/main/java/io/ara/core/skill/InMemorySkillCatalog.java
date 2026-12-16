package io.ara.core.skill;

import io.ara.core.prompt.EntryStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Process-local {@link SkillCatalog}: a reference implementation for tests and single-process use.
 *
 * <p><b>"Latest" is the order versions were first put.</b> A version string is the author's free
 * text ({@code 1.2}, {@code 2026-03}, a content digest), so it has no order this class could trust.
 * Putting a version again, for instance to move it from {@code Draft} to {@code Approved}, replaces
 * it in place: approving an old version does not make it the latest.
 *
 * <p>Thread-safe: every method holds this object's monitor, and none does I/O while holding it.
 * File bytes are copied on the way in and on the way out, so no caller can change what another
 * reads.
 */
public final class InMemorySkillCatalog implements SkillCatalog {

    private record Stored(Skill skill, Map<String, byte[]> files) {}

    /** Keyed by {@link Skill#ref()}, in the order each version was first put. Guarded by {@code this}. */
    private final LinkedHashMap<String, Stored> byRef = new LinkedHashMap<>();

    /**
     * Puts {@code skill} with the bytes of its files, replacing the same {@code id@version} if present.
     *
     * @param files the bytes of each file, keyed by the paths {@code skill.resources()} lists: exactly
     *              those paths, each with the size its resource declares
     * @return this catalog, so several skills can be put in one expression
     * @throws IllegalArgumentException if {@code files} does not match {@code skill.resources()}
     */
    public synchronized InMemorySkillCatalog put(Skill skill, Map<String, byte[]> files) {
        Objects.requireNonNull(skill, "skill must not be null");
        byRef.put(skill.ref(), new Stored(skill, copyChecked(skill, Objects.requireNonNull(files, "files must not be null"))));
        return this;
    }

    @Override
    public synchronized Optional<Skill> find(String ref) {
        return resolve(SkillRef.parse(ref)).map(Stored::skill);
    }

    @Override
    public synchronized List<Skill> list() {
        return byRef.values().stream().map(Stored::skill).toList();
    }

    @Override
    public synchronized Optional<byte[]> readResource(String ref, String path) {
        Objects.requireNonNull(path, "path must not be null");
        return resolve(SkillRef.parse(ref))
                .map(stored -> stored.files().get(path))
                .map(byte[]::clone);
    }

    private Optional<Stored> resolve(SkillRef ref) {
        if (ref.version() != null) {
            return Optional.ofNullable(byRef.get(ref.id() + "@" + ref.version()));
        }
        Stored latest = null;
        for (Stored stored : byRef.values()) {
            if (stored.skill().id().equals(ref.id()) && stored.skill().status() instanceof EntryStatus.Approved) {
                latest = stored;
            }
        }
        return Optional.ofNullable(latest);
    }

    /**
     * A copy of {@code files}, after checking it holds exactly the files the skill lists, at their
     * declared sizes. A mismatch would leave a skill whose listing promises a file the catalog
     * cannot return, which the model would only find out by failing to run it.
     */
    private static Map<String, byte[]> copyChecked(Skill skill, Map<String, byte[]> files) {
        Map<String, SkillResource> listed = new HashMap<>();
        skill.resources().forEach(resource -> listed.put(resource.path(), resource));
        if (!listed.keySet().equals(Set.copyOf(files.keySet()))) {
            List<String> missing = new ArrayList<>(listed.keySet());
            missing.removeAll(files.keySet());
            List<String> unlisted = new ArrayList<>(files.keySet());
            unlisted.removeAll(listed.keySet());
            throw new IllegalArgumentException("skill " + skill.ref() + ": files must match its resources; missing "
                    + missing.stream().sorted().toList() + ", not listed " + unlisted.stream().sorted().toList());
        }
        Map<String, byte[]> copy = new HashMap<>();
        files.forEach((path, bytes) -> {
            long declared = listed.get(path).sizeBytes();
            if (bytes.length != declared) {
                throw new IllegalArgumentException("skill " + skill.ref() + ": file '" + path + "' has "
                        + bytes.length + " bytes, its resource declares " + declared);
            }
            copy.put(path, bytes.clone());
        });
        return Map.copyOf(copy);
    }
}
