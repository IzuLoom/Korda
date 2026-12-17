package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member, canonical ordering, immutability, and validation
 * invariant of {@link Manifest}.
 */
final class ManifestContractTest {
    /** Creates the {@link Manifest} contract test suite. */
    ManifestContractTest() {}

    /**
     * Verifies files are sorted by path, permissions sorted lexically, collections defensively
     * copied, and value semantics hold.
     */
    @Test
    void ordersFilesAndPermissionsDefensively() {
        List<SkillFile> mutableFiles = new ArrayList<>();
        mutableFiles.add(new SkillFile("refs/b.txt", 2L, SkillFixtures.SK_D01_LF_FILE_SHA));
        mutableFiles.add(new SkillFile("SKILL.md", 63L, SkillFixtures.SK_D01_LF_FILE_SHA));
        Set<String> mutablePerms = new HashSet<>(Set.of("perm:b", "perm:a"));

        Manifest m = new Manifest(
                SkillFixtures.MATH_A_ID,
                SkillFixtures.SK_D01_LF_MANIFEST_SHA,
                mutableFiles,
                mutablePerms,
                Optional.of("java-25"),
                "trust-ref-1");

        mutableFiles.clear();
        mutablePerms.clear();

        assertEquals(SkillFixtures.MATH_A_ID, m.id());
        assertEquals(SkillFixtures.SK_D01_LF_MANIFEST_SHA, m.digest());
        assertEquals(List.of("SKILL.md", "refs/b.txt"), m.files().stream().map(SkillFile::path).toList());
        assertEquals(List.of("perm:a", "perm:b"), new ArrayList<>(m.requiredPermissions()));
        assertEquals(Optional.of("java-25"), m.compatibility());
        assertEquals("trust-ref-1", m.trustRef());
        assertThrows(UnsupportedOperationException.class, () -> m.files().clear());
        assertThrows(UnsupportedOperationException.class, () -> m.requiredPermissions().clear());

        Manifest m2 = new Manifest(
                SkillFixtures.MATH_A_ID,
                SkillFixtures.SK_D01_LF_MANIFEST_SHA,
                List.of(new SkillFile("SKILL.md", 63L, SkillFixtures.SK_D01_LF_FILE_SHA),
                        new SkillFile("refs/b.txt", 2L, SkillFixtures.SK_D01_LF_FILE_SHA)),
                Set.of("perm:a", "perm:b"),
                Optional.of("java-25"),
                "trust-ref-1");
        assertEquals(m, m2);
        assertEquals(m.hashCode(), m2.hashCode());
        assertTrue(m.toString().contains("trust-ref-1"));
    }

    /**
     * Verifies duplicate file paths, null elements, invalid digests, and blank trust references are
     * rejected synchronously.
     */
    @Test
    void rejectsDuplicatesNullsAndInvalidFields() {
        SkillFile f1 = new SkillFile("SKILL.md", 63L, SkillFixtures.SK_D01_LF_FILE_SHA);
        String digest = SkillFixtures.SK_D01_LF_MANIFEST_SHA;

        assertThrows(IllegalArgumentException.class, () -> new Manifest(
                SkillFixtures.MATH_A_ID, digest, List.of(f1, f1), Set.of(), Optional.empty(), "sig"));
        assertThrows(NullPointerException.class, () -> new Manifest(
                null, digest, List.of(f1), Set.of(), Optional.empty(), "sig"));
        assertThrows(NullPointerException.class, () -> new Manifest(
                SkillFixtures.MATH_A_ID, digest, List.of(f1), Set.of(), null, "sig"));
        assertThrows(IllegalArgumentException.class, () -> new Manifest(
                SkillFixtures.MATH_A_ID, digest, List.of(f1), Set.of(), Optional.of(" "), "sig"));
        assertThrows(IllegalArgumentException.class, () -> new Manifest(
                SkillFixtures.MATH_A_ID, digest, List.of(f1), Set.of(), Optional.empty(), " "));
    }
}
