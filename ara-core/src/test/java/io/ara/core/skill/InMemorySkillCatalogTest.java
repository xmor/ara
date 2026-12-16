package io.ara.core.skill;

import io.ara.core.prompt.EntryStatus;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.ara.core.skill.SkillTest.skill;
import static org.junit.jupiter.api.Assertions.*;

/** How the reference catalog resolves a reference and returns a skill's files. */
class InMemorySkillCatalogTest {

    private static final byte[] SCRIPT = "print('unpack')".getBytes(StandardCharsets.UTF_8);
    private static final SkillResource SCRIPT_RESOURCE = new SkillResource("scripts/unpack.py", "text/x-python",
            SCRIPT.length);

    @Test
    void aBareId_isTheLatestApprovedVersion() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory()
                .put(skill("docx", "1", new EntryStatus.Approved()), Map.of())
                .put(skill("docx", "2", new EntryStatus.Approved()), Map.of())
                .put(skill("docx", "3", new EntryStatus.Draft()), Map.of());

        assertEquals("2", catalog.find("docx").orElseThrow().version(), "a draft is never the one a bare id means");
    }

    @Test
    void aBareId_withNoApprovedVersion_findsNothing() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory().put(skill("docx", "1", new EntryStatus.Draft()), Map.of());

        assertEquals(Optional.empty(), catalog.find("docx"));
        assertEquals(Optional.empty(), catalog.find("pptx"));
    }

    @Test
    void anExactReference_findsThatVersion_whateverItsStatus() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory().put(skill("docx", "1", new EntryStatus.Draft()), Map.of());

        assertInstanceOf(EntryStatus.Draft.class, catalog.find("docx@1").orElseThrow().status(),
                "so the caller can say 'not approved' rather than 'not found'");
        assertEquals(Optional.empty(), catalog.find("docx@2"));
    }

    @Test
    void approvingAnOldVersion_doesNotMakeItTheLatest() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory()
                .put(skill("docx", "1", new EntryStatus.Draft()), Map.of())
                .put(skill("docx", "2", new EntryStatus.Approved()), Map.of())
                .put(skill("docx", "1", new EntryStatus.Approved()), Map.of());

        assertEquals("2", catalog.find("docx").orElseThrow().version());
        assertEquals(2, catalog.list().size(), "putting a version again replaces it");
    }

    @Test
    void list_holdsEveryVersion_inTheOrderTheyWereFirstPut() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory()
                .put(skill("pdf", "1", new EntryStatus.Approved()), Map.of())
                .put(skill("docx", "1", new EntryStatus.Draft()), Map.of());

        assertEquals(List.of("pdf@1", "docx@1"), catalog.list().stream().map(Skill::ref).toList());
    }

    @Test
    void readResource_returnsTheFilesBytes_asTheCallersOwnCopy() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory()
                .put(skill("docx", "1", new EntryStatus.Approved(), SCRIPT_RESOURCE), Map.of("scripts/unpack.py", SCRIPT));

        byte[] read = catalog.readResource("docx", "scripts/unpack.py").orElseThrow();
        read[0] = 'X';

        assertArrayEquals(SCRIPT, catalog.readResource("docx@1", "scripts/unpack.py").orElseThrow());
        assertEquals(Optional.empty(), catalog.readResource("docx", "scripts/other.py"));
        assertEquals(Optional.empty(), catalog.readResource("pptx", "scripts/unpack.py"));
    }

    @Test
    void theBytesPut_areCopied() {
        byte[] script = SCRIPT.clone();
        InMemorySkillCatalog catalog = SkillCatalog.inMemory()
                .put(skill("docx", "1", new EntryStatus.Approved(), SCRIPT_RESOURCE), Map.of("scripts/unpack.py", script));

        script[0] = 'X';

        assertArrayEquals(SCRIPT, catalog.readResource("docx", "scripts/unpack.py").orElseThrow());
    }

    @Test
    void theFilesMustBeExactlyTheOnesTheSkillLists() {
        Skill withScript = skill("docx", "1", new EntryStatus.Approved(), SCRIPT_RESOURCE);
        InMemorySkillCatalog catalog = SkillCatalog.inMemory();

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> catalog.put(withScript, Map.of()));
        assertTrue(missing.getMessage().contains("scripts/unpack.py"), missing.getMessage());
        assertThrows(IllegalArgumentException.class, () -> catalog.put(skill("docx", "1", new EntryStatus.Approved()),
                Map.of("scripts/unpack.py", SCRIPT)), "a file the skill does not list");
        assertThrows(IllegalArgumentException.class, () -> catalog.put(withScript,
                Map.of("scripts/unpack.py", new byte[1])), "a size other than the declared one");
    }

    @Test
    void aMalformedReference_isAnError() {
        InMemorySkillCatalog catalog = SkillCatalog.inMemory();

        assertThrows(IllegalArgumentException.class, () -> catalog.find("Docx"));
        assertThrows(IllegalArgumentException.class, () -> catalog.readResource("docx@", "a"));
    }
}
