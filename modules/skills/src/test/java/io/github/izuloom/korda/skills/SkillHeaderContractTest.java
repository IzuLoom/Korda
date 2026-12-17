package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member, defensive copy, and validation bound of
 * {@link SkillHeader}.
 */
final class SkillHeaderContractTest {
    /** Creates the {@link SkillHeader} contract test suite. */
    SkillHeaderContractTest() {}

    /**
     * Verifies defensive metadata copying, accessors, equality, hashCode, and toString.
     */
    @Test
    void supportsImmutableHeaderAndValueSemantics() {
        Map<String, String> mutable = new HashMap<>();
        mutable.put("author", "korda");
        SkillHeader a = new SkillHeader(
                SkillFixtures.MATH_A_ID,
                SkillFixtures.SK_D01_LF_MANIFEST_SHA,
                "Add",
                Optional.empty(),
                mutable,
                0L,
                false);
        mutable.put("injected", "bad");

        assertEquals(SkillFixtures.MATH_A_ID, a.id());
        assertEquals(SkillFixtures.SK_D01_LF_MANIFEST_SHA, a.digest());
        assertEquals("Add", a.description());
        assertEquals(Optional.empty(), a.compatibility());
        assertEquals(Map.of("author", "korda"), a.metadata());
        assertEquals(0L, a.revision());
        assertFalse(a.active());
        assertThrows(UnsupportedOperationException.class, () -> a.metadata().put("x", "y"));

        SkillHeader b = new SkillHeader(
                SkillFixtures.MATH_A_ID,
                SkillFixtures.SK_D01_LF_MANIFEST_SHA,
                "Add",
                Optional.empty(),
                Map.of("author", "korda"),
                0L,
                false);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains("Add"));
    }

    /**
     * Verifies null, blank description, negative revision, and metadata bound rejections.
     */
    @Test
    void rejectsInvalidHeaderFields() {
        String digest = SkillFixtures.SK_D01_LF_MANIFEST_SHA;
        assertThrows(NullPointerException.class, () -> new SkillHeader(null, digest, "Add", Optional.empty(), Map.of(), 0L, false));
        assertThrows(IllegalArgumentException.class, () -> new SkillHeader(SkillFixtures.MATH_A_ID, digest, " ", Optional.empty(), Map.of(), 0L, false));
        assertThrows(IllegalArgumentException.class, () -> new SkillHeader(SkillFixtures.MATH_A_ID, digest, "a".repeat(1025), Optional.empty(), Map.of(), 0L, false));
        assertThrows(IllegalArgumentException.class, () -> new SkillHeader(SkillFixtures.MATH_A_ID, digest, "Add", Optional.empty(), Map.of("", "v"), 0L, false));
        assertThrows(IllegalArgumentException.class, () -> new SkillHeader(SkillFixtures.MATH_A_ID, digest, "Add", Optional.empty(), Map.of(), -1L, false));
    }
}
