package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member and validation invariant of {@link SkillId}.
 */
final class SkillIdContractTest {
    /** Creates the {@link SkillId} contract test suite. */
    SkillIdContractTest() {}

    /**
     * Verifies valid construction, accessors, equality, hashCode, and toString semantics.
     */
    @Test
    void supportsValidConstructionAndValueSemantics() {
        SkillId a = new SkillId("fixture", "math-a", "1");
        SkillId b = new SkillId("fixture", "math-a", "1");
        SkillId c = new SkillId("fixture", "math-b", "1");

        assertEquals("fixture", a.origin());
        assertEquals("math-a", a.name());
        assertEquals("1", a.version());
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertTrue(a.toString().contains("math-a"));

        SkillId maxName = new SkillId("org", "a".repeat(64), "v2.0");
        assertEquals(64, maxName.name().length());
    }

    /**
     * Verifies null, blank, control character, and invalid HNS-01 skill name rejections.
     */
    @Test
    void rejectsNullBlankControlAndInvalidNames() {
        assertThrows(NullPointerException.class, () -> new SkillId(null, "math-a", "1"));
        assertThrows(NullPointerException.class, () -> new SkillId("fixture", null, "1"));
        assertThrows(NullPointerException.class, () -> new SkillId("fixture", "math-a", null));

        assertThrows(IllegalArgumentException.class, () -> new SkillId("   ", "math-a", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "math-a", " "));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("bad\norigin", "math-a", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "Math-a", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "-math", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "math-", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "math--a", "1"));
        assertThrows(IllegalArgumentException.class, () -> new SkillId("fixture", "a".repeat(65), "1"));
    }
}
