package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member and validation invariant of {@link SkillFile}.
 */
final class SkillFileContractTest {
    /** Creates the {@link SkillFile} contract test suite. */
    SkillFileContractTest() {}

    /**
     * Verifies canonical path construction, accessors, equality, hashCode, and toString.
     */
    @Test
    void supportsCanonicalPathAndValueSemantics() {
        SkillFile a = new SkillFile("SKILL.md", 63L, SkillFixtures.SK_D01_LF_FILE_SHA);
        SkillFile b = new SkillFile("SKILL.md", 63L, SkillFixtures.SK_D01_LF_FILE_SHA);

        assertEquals("SKILL.md", a.path());
        assertEquals(63L, a.length());
        assertEquals(SkillFixtures.SK_D01_LF_FILE_SHA, a.sha256());
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains("SKILL.md"));
    }

    /**
     * Verifies null, noncanonical path, negative length, and invalid SHA-256 hex rejections.
     */
    @Test
    void rejectsNullNoncanonicalNegativeLengthAndInvalidSha() {
        String validSha = SkillFixtures.SK_D01_LF_FILE_SHA;
        assertThrows(NullPointerException.class, () -> new SkillFile(null, 1L, validSha));
        assertThrows(NullPointerException.class, () -> new SkillFile("SKILL.md", 1L, null));

        assertThrows(IllegalArgumentException.class, () -> new SkillFile("../SKILL.md", 1L, validSha));
        assertThrows(IllegalArgumentException.class, () -> new SkillFile("/SKILL.md", 1L, validSha));
        assertThrows(IllegalArgumentException.class, () -> new SkillFile("SKILL.md", -1L, validSha));
        assertThrows(IllegalArgumentException.class, () -> new SkillFile("SKILL.md", 1L, validSha.toUpperCase(java.util.Locale.ROOT)));
        assertThrows(IllegalArgumentException.class, () -> new SkillFile("SKILL.md", 1L, "abcd"));
    }
}
