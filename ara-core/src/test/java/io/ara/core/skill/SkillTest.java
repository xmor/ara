package io.ara.core.skill;

import io.ara.core.prompt.EntryStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The rules a skill, its files and a reference to it obey, whoever builds them. */
class SkillTest {

    static Skill skill(String id, String version, EntryStatus status, SkillResource... resources) {
        return new Skill(id, version, "Fills in an expense report and checks its totals.", "# Expenses\nDo this.",
                List.of(resources), null, null, null, status, "hash-" + id + "-" + version);
    }

    @Test
    void absentOptionalParts_takeTheirDefaults() {
        Skill skill = skill("expense-report", "1", new EntryStatus.Approved());

        assertEquals(List.of(), skill.resources());
        assertEquals(SkillRequirements.NONE, skill.requires());
        assertEquals(Skill.Invocation.MODEL, skill.invocation(), "the model may pick a skill unless it says otherwise");
        assertEquals(Map.of(), skill.metadata());
        assertEquals("expense-report@1", skill.ref());
    }

    @Test
    void theIdFollowsTheFormatsNamingRule() {
        for (String bad : List.of("Expense", "expense_report", "-expense", "expense-", "expense--report", "",
                "a".repeat(65), "expense report")) {
            assertThrows(IllegalArgumentException.class, () -> skill(bad, "1", new EntryStatus.Draft()), bad);
        }
        assertDoesNotThrow(() -> skill("a".repeat(64), "1", new EntryStatus.Draft()));
        assertDoesNotThrow(() -> skill("pdf2-tools", "1", new EntryStatus.Draft()));
    }

    @Test
    void theVersionCannotBreakAReferenceOrAPath() {
        for (String bad : List.of("", " ", "1 0", "1@2", "1/2")) {
            assertThrows(IllegalArgumentException.class, () -> skill("docx", bad, new EntryStatus.Draft()), bad);
        }
    }

    @Test
    void theDescriptionIsRequired_andBounded() {
        assertThrows(IllegalArgumentException.class, () -> new Skill("docx", "1", " ", "body", null, null, null, null,
                new EntryStatus.Draft(), "h"));
        assertThrows(IllegalArgumentException.class, () -> new Skill("docx", "1", "d".repeat(1025), "body", null,
                null, null, null, new EntryStatus.Draft(), "h"));
    }

    @Test
    void aBlankContentHash_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Skill("docx", "1", "Edits Word files.", "body", null,
                null, null, null, new EntryStatus.Draft(), " "));
    }

    @Test
    void aFileListedTwice_isRefused() {
        SkillResource script = new SkillResource("scripts/unpack.py", "text/x-python", 10);

        assertThrows(IllegalArgumentException.class,
                () -> skill("docx", "1", new EntryStatus.Draft(), script, script));
    }

    @Test
    void aResourcePath_staysInsideTheSkillsFolder() {
        for (String bad : List.of("", "/etc/passwd", "../x", "scripts/../../x", "scripts//x", "./x", "scripts\\x",
                "scripts/")) {
            assertThrows(IllegalArgumentException.class, () -> new SkillResource(bad, "text/plain", 1), bad);
        }
        assertDoesNotThrow(() -> new SkillResource("reference/forms.md", "text/markdown", 0));
        assertDoesNotThrow(() -> new SkillResource("scripts/..hidden", "text/plain", 0),
                "a name that starts with dots is a name, not a step out");
    }

    @Test
    void aNegativeSize_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> new SkillResource("a.txt", "text/plain", -1));
    }

    @Test
    void requirementsTreatNullAsNone() {
        SkillRequirements requirements = new SkillRequirements(null, null, null);

        assertEquals(SkillRequirements.NONE, requirements);
    }

    @Test
    void aReference_isAnIdOrAnIdAndAVersion() {
        assertEquals(new SkillRef("docx", null), SkillRef.parse("docx"));
        assertEquals(new SkillRef("docx", "3f2a91c0"), SkillRef.parse("docx@3f2a91c0"));
        assertEquals("docx", SkillRef.parse("docx").toString());
        assertEquals("docx@3f2a91c0", SkillRef.parse("docx@3f2a91c0").toString());

        for (String bad : List.of("docx@", "@1", "Docx", "docx@1@2", "docx@1 2")) {
            assertThrows(IllegalArgumentException.class, () -> SkillRef.parse(bad), bad);
        }
    }
}
