package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member and validation invariant of {@link Verification}.
 */
final class VerificationContractTest {
    /** Creates the {@link Verification} contract test suite. */
    VerificationContractTest() {}

    /**
     * Verifies valid construction, accessors, equality, hashCode, and toString.
     */
    @Test
    void supportsValidVerificationSnapshot() {
        Verification a = new Verification(SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, 63L, 1);
        Verification b = new Verification(SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, 63L, 1);

        assertEquals(SkillFixtures.MATH_A_ID, a.id());
        assertEquals(SkillFixtures.SK_D01_LF_MANIFEST_SHA, a.digest());
        assertEquals(63L, a.verifiedBytes());
        assertEquals(1, a.verifiedFiles());
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains("63"));
    }

    /**
     * Verifies null, invalid digest, and negative counts are rejected synchronously.
     */
    @Test
    void rejectsNullInvalidDigestAndNegativeCounts() {
        String digest = SkillFixtures.SK_D01_LF_MANIFEST_SHA;
        assertThrows(NullPointerException.class, () -> new Verification(null, digest, 1L, 1));
        assertThrows(NullPointerException.class, () -> new Verification(SkillFixtures.MATH_A_ID, null, 1L, 1));
        assertThrows(IllegalArgumentException.class, () -> new Verification(SkillFixtures.MATH_A_ID, "bad", 1L, 1));
        assertThrows(IllegalArgumentException.class, () -> new Verification(SkillFixtures.MATH_A_ID, digest, -1L, 1));
        assertThrows(IllegalArgumentException.class, () -> new Verification(SkillFixtures.MATH_A_ID, digest, 1L, -1));
    }
}
