package io.ara.core.skill;

import java.util.Objects;

/**
 * A reference to a skill as an agent spec writes it: {@code id}, or {@code id@version}.
 *
 * <p>A bare {@code id} means "the latest approved version", resolved each time the agent is
 * registered; {@code id@version} names one version and stays put. Benchmarks and archived specs
 * that must replay what ran write the second form; an operator who wants the agent to follow the
 * catalog writes the first. A trace records the version and content hash actually resolved either
 * way.
 *
 * <p>Immutable.
 *
 * @param id      the skill's id, under the same naming rule as {@link Skill#id()}
 * @param version the version, or {@code null} for the latest approved one
 */
public record SkillRef(String id, String version) {

    public SkillRef {
        Skill.requireId(id);
        if (version != null) {
            Skill.requireVersion(version);
        }
    }

    /**
     * Reads {@code id} or {@code id@version}.
     *
     * @throws IllegalArgumentException if the id or the version breaks its rule, or {@code ref} is
     *                                  {@code id@} with nothing after the {@code @}
     */
    public static SkillRef parse(String ref) {
        Objects.requireNonNull(ref, "ref must not be null");
        int at = ref.indexOf('@');
        return at < 0 ? new SkillRef(ref, null) : new SkillRef(ref.substring(0, at), ref.substring(at + 1));
    }

    /** The reference as written: {@code id} or {@code id@version}. */
    @Override
    public String toString() {
        return version == null ? id : id + "@" + version;
    }
}
