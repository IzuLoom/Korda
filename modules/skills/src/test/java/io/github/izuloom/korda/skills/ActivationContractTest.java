package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member and validation invariant of {@link Activation}.
 */
final class ActivationContractTest {
    /** Creates the {@link Activation} contract test suite. */
    ActivationContractTest() {}

    /**
     * Verifies valid construction, accessors, equality, hashCode, and toString.
     */
    @Test
    void supportsValidActivationRecord() {
        String scopeDigest = "1".repeat(64);
        Activation a = new Activation(SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, 1L, scopeDigest);
        Activation b = new Activation(SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, 1L, scopeDigest);

        assertEquals(SkillFixtures.MATH_A_ID, a.id());
        assertEquals(SkillFixtures.SK_D01_LF_MANIFEST_SHA, a.digest());
        assertEquals(1L, a.revision());
        assertEquals(scopeDigest, a.scopeDigest());
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains(scopeDigest));
    }

    /**
     * Verifies null components, invalid digests, and negative revisions are rejected synchronously.
     */
    @Test
    void rejectsNullInvalidDigestsAndNegativeRevision() {
        String digest = SkillFixtures.SK_D01_LF_MANIFEST_SHA;
        String scopeDigest = "1".repeat(64);
        assertThrows(NullPointerException.class, () -> new Activation(null, digest, 1L, scopeDigest));
        assertThrows(NullPointerException.class, () -> new Activation(SkillFixtures.MATH_A_ID, null, 1L, scopeDigest));
        assertThrows(NullPointerException.class, () -> new Activation(SkillFixtures.MATH_A_ID, digest, 1L, null));
        assertThrows(IllegalArgumentException.class, () -> new Activation(SkillFixtures.MATH_A_ID, "bad", 1L, scopeDigest));
        assertThrows(IllegalArgumentException.class, () -> new Activation(SkillFixtures.MATH_A_ID, digest, -1L, scopeDigest));
        assertThrows(IllegalArgumentException.class, () -> new Activation(SkillFixtures.MATH_A_ID, digest, 1L, "BAD"));
    }
}
