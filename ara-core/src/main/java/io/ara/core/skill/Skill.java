package io.ara.core.skill;

import io.ara.core.prompt.EntryStatus;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A named package of instructions and files an agent loads when a task needs it: the unit the
 * Agent Skills format ({@code SKILL.md} in a folder) describes, and the one Claude Code, Codex and
 * OpenCode load and run. An agent lists the skills it may use in {@code AgentSpec.skillRefs}; the
 * model sees each one's {@link #description()} in an index and reads {@link #instructions()} only
 * when it decides the skill applies, so a long instruction set costs nothing until it is used.
 *
 * <p><b>The rules on {@code id} and {@code description} are the format's own</b>: lower-case
 * letters, digits and single hyphens, at most 64 characters, equal to the folder name; a description
 * of at most 1024 characters. Enforcing them here means every skill built in ARA can be written out
 * as a folder the other tools read, and a folder they wrote reads back with the same id.
 *
 * <p><b>{@code contentHash} is a component, not computed here.</b> It must cover the bytes of every
 * resource, and this record carries only their paths and sizes ({@link SkillResource}): whoever reads
 * the folder has the bytes and computes it. It pins what an agent used, in a trace, and what a person
 * approved: a skill whose files changed has a different hash even when its author did not change
 * {@code version}. It excludes {@code status}, which moves without the content changing.
 *
 * <p><b>{@code invocation}</b> says whether the model may pick the skill by itself
 * ({@link Invocation#MODEL}: it appears in the index) or only an operator assigns it
 * ({@link Invocation#EXPLICIT}: the format's {@code disable-model-invocation: true}). An explicit
 * skill an agent lists has its instructions in the prompt from the start, since ARA has no slash
 * command a user could type to load it.
 *
 * <p>{@code metadata} keeps the frontmatter keys this record has no component for, including the
 * other tools' extensions, so reading a folder and writing it back loses nothing.
 *
 * <p>Immutable.
 */
public record Skill(
        String              id,
        String              version,
        String              description,
        String              instructions,
        List<SkillResource> resources,
        SkillRequirements   requires,
        Invocation          invocation,
        Map<String, String> metadata,
        EntryStatus         status,
        String              contentHash
) {

    /** Lower-case letters and digits in groups joined by single hyphens: no leading, trailing or double hyphen. */
    static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    static final int MAX_ID_LENGTH = 64;
    static final int MAX_DESCRIPTION_LENGTH = 1024;

    /** Who may load a skill: the model, from the index, or only an operator who assigns it. */
    public enum Invocation { MODEL, EXPLICIT }

    public Skill {
        requireId(id);
        requireVersion(version);
        Objects.requireNonNull(description, "description must not be null");
        if (description.isBlank() || description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("skill '" + id + "': description must be non-blank and at most "
                    + MAX_DESCRIPTION_LENGTH + " characters, was " + description.length());
        }
        Objects.requireNonNull(instructions, "instructions must not be null");
        resources = List.copyOf(Objects.requireNonNullElse(resources, List.of()));
        requireDistinctPaths(id, resources);
        requires = Objects.requireNonNullElse(requires, SkillRequirements.NONE);
        invocation = Objects.requireNonNullElse(invocation, Invocation.MODEL);
        metadata = Map.copyOf(Objects.requireNonNullElse(metadata, Map.of()));
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(contentHash, "contentHash must not be null");
        if (contentHash.isBlank()) {
            throw new IllegalArgumentException("skill '" + id + "': contentHash must not be blank");
        }
    }

    /** {@code id@version}: the reference that names exactly this skill. */
    public String ref() {
        return id + "@" + version;
    }

    /**
     * @throws IllegalArgumentException if {@code id} breaks the format's naming rule; the message
     *                                  states the rule, since it is the one a person has to fix
     */
    static void requireId(String id) {
        Objects.requireNonNull(id, "id must not be null");
        if (id.length() > MAX_ID_LENGTH || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("skill id '" + id + "' must be lower-case letters, digits and single "
                    + "hyphens, at most " + MAX_ID_LENGTH + " characters");
        }
    }

    /**
     * A version is free text chosen by the author, but it is written after {@code @} in a reference
     * and as a path segment by the readers that store skills, so whitespace, {@code @} and
     * {@code /} are refused.
     */
    static void requireVersion(String version) {
        Objects.requireNonNull(version, "version must not be null");
        if (version.isBlank() || version.chars().anyMatch(c -> Character.isWhitespace(c) || c == '@' || c == '/')) {
            throw new IllegalArgumentException("skill version '" + version
                    + "' must be non-blank, with no whitespace, '@' or '/'");
        }
    }

    private static void requireDistinctPaths(String id, List<SkillResource> resources) {
        Set<String> seen = new HashSet<>();
        for (SkillResource resource : resources) {
            if (!seen.add(resource.path())) {
                throw new IllegalArgumentException("skill '" + id + "' lists resource '" + resource.path()
                        + "' twice");
            }
        }
    }
}
