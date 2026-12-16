package io.ara.core.skill;

import java.util.List;
import java.util.Optional;

/**
 * Where skills, and the bytes of their files, are kept.
 *
 * <p>Read-only on purpose. Putting a skill in a catalog is an import with its own rules (reading a
 * folder leniently, scanning it, a person approving it) that belong to whoever runs the catalog; an
 * agent only resolves references and reads files. Same null-object / in-memory idiom as the prompt
 * catalog: {@link #inMemory()} is the reference implementation, durable stores implement the same
 * interface.
 *
 * <p>Implementations must be thread-safe: one catalog serves every agent of a runtime.
 */
public interface SkillCatalog {

    /**
     * The skill {@code ref} names. {@code id@version} is that exact version whatever its status, so
     * the caller can say "not approved" instead of "not found"; a bare {@code id} is the latest
     * {@code Approved} version, and empty when no version of it is approved.
     *
     * @throws IllegalArgumentException if {@code ref} is not a valid {@link SkillRef}
     */
    Optional<Skill> find(String ref);

    /** Every version of every skill, whatever its status. */
    List<Skill> list();

    /**
     * The bytes of the file at {@code path} in the skill {@code ref} resolves to, as {@link #find}
     * resolves it; empty when the skill does not exist or does not list that path. Bytes, not text:
     * a script, a {@code .docx} template and an image are all files a command must find in the
     * skill's folder. The array is the caller's own copy.
     *
     * @throws IllegalArgumentException if {@code ref} is not a valid {@link SkillRef}
     */
    Optional<byte[]> readResource(String ref, String path);

    /** A process-local catalog, empty until skills are put in it; not durable across a JVM restart. */
    static InMemorySkillCatalog inMemory() {
        return new InMemorySkillCatalog();
    }
}
