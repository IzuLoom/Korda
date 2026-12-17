package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member, immutability, and consistency validation of
 * {@link ResolvedSkill}.
 */
final class ResolvedSkillContractTest {
    /** Creates the {@link ResolvedSkill} contract test suite. */
    ResolvedSkillContractTest() {}

    /**
     * Verifies valid construction, defensive permission copying, equality, hashCode, and toString.
     */
    @Test
    void supportsValidResolvedSkillSnapshot() {
        SkillHeader header = new SkillHeader(
                SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, "Add", Optional.empty(), Map.of(), 0L, false);
        Verification verification = new Verification(
                SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, 63L, 1);
        Set<String> mutable = new HashSet<>(Set.of("p:b", "p:a"));
        ResolvedSkill a = new ResolvedSkill(header, mutable, verification);
        mutable.add("p:mut");

        assertEquals(header, a.header());
        assertEquals(verification, a.verification());
        assertEquals(Set.of("p:a", "p:b"), a.requiredPermissions());
        assertThrows(UnsupportedOperationException.class, () -> a.requiredPermissions().clear());

        ResolvedSkill b = new ResolvedSkill(header, Set.of("p:a", "p:b"), verification);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains("math-a"));
    }

    /**
     * Verifies null inputs and mismatched header/verification identities or digests are rejected.
     */
    @Test
    void rejectsNullsAndMismatchedHeaderVerification() {
        SkillHeader header = new SkillHeader(
                SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_LF_MANIFEST_SHA, "Add", Optional.empty(), Map.of(), 0L, false);
        Verification mismatchDigest = new Verification(
                SkillFixtures.MATH_A_ID, SkillFixtures.SK_D01_CRLF_MANIFEST_SHA, 69L, 1);

        assertThrows(NullPointerException.class, () -> new ResolvedSkill(null, Set.of(), mismatchDigest));
        assertThrows(NullPointerException.class, () -> new ResolvedSkill(header, null, mismatchDigest));
        assertThrows(NullPointerException.class, () -> new ResolvedSkill(header, Set.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new ResolvedSkill(header, Set.of(), mismatchDigest));
    }
}
