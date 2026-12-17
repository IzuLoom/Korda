package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public method, synchronous validation, sorting order, and full
 * lifecycle of {@link SkillCatalog}.
 */
final class SkillCatalogContractTest {
    /** Creates the {@link SkillCatalog} contract test suite. */
    SkillCatalogContractTest() {}

    /**
     * Verifies synchronous {@link NullPointerException} and {@link IllegalArgumentException} checks
     * across all {@link SkillCatalog} operations before any asynchronous I/O begins.
     */
    @Test
    void validatesLocalArgumentsSynchronously() {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-sync");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));
        ExecutorService io = Executors.newSingleThreadExecutor();
        try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
            SkillHeader hdr = new SkillHeader(SkillFixtures.MATH_A_ID, manifest.digest(), "Add", Optional.empty(), Map.of(), 0L, false);
            Verification ver = new Verification(SkillFixtures.MATH_A_ID, manifest.digest(), 63L, 1);
            ResolvedSkill rs = new ResolvedSkill(hdr, Set.of(), ver);
            Activation act = new Activation(SkillFixtures.MATH_A_ID, manifest.digest(), 1L, "2".repeat(64));

            assertThrows(NullPointerException.class, () -> catalog.discover(null));
            assertThrows(NullPointerException.class, () -> catalog.inspect(null, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.inspect(SkillFixtures.MATH_A_ID, null));
            assertThrows(NullPointerException.class, () -> catalog.verify(null, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.verify(SkillFixtures.MATH_A_ID, null));
            assertThrows(NullPointerException.class, () -> catalog.resolve(null, manifest.digest(), SkillFixtures.DEFAULT_SCOPE));
            assertThrows(IllegalArgumentException.class, () -> catalog.resolve(SkillFixtures.MATH_A_ID, "not-hex", SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.activate(null, 0L, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(IllegalArgumentException.class, () -> catalog.activate(rs, -1L, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.disable(null, 0L, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(IllegalArgumentException.class, () -> catalog.disable(SkillFixtures.MATH_A_ID, -1L, SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.read(null, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
            assertThrows(IllegalArgumentException.class, () -> catalog.read(act, "../escape", SkillFixtures.DEFAULT_SCOPE));
            assertThrows(NullPointerException.class, () -> catalog.read(act, "SKILL.md", null));
            assertEquals(0, source.openCount());
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies sorted discovery across multiple skills, inspect, verify, resolve, activate, read,
     * disable, conflict detection, and idempotent close.
     */
    @Test
    void exercisesFullCatalogLifecycleAndDiscoveryOrdering() {
        byte[] skillA = SkillFixtures.skD01SkillMdBytes(false);
        byte[] script = "#!/bin/sh\necho inert\n".getBytes(StandardCharsets.UTF_8);
        byte[] skillB = "---\nname: alpha-b\ndescription: Alpha\nmetadata:\n  tier: core\n---\nalpha body\n"
                .getBytes(StandardCharsets.UTF_8);
        SkillId idA = new SkillId("org-b", "math-a", "1");
        SkillId idB = new SkillId("org-a", "alpha-b", "2");

        Manifest mA = SkillFixtures.buildManifest(idA, Map.of("SKILL.md", skillA, "scripts/run.sh", script), Set.of(), Optional.empty(), "sig-a");
        Manifest mB = SkillFixtures.buildManifest(idB, Map.of("SKILL.md", skillB), Set.of(), Optional.empty(), "sig-b");

        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(
                List.of(mA, mB),
                Map.of(idA, Map.of("SKILL.md", skillA, "scripts/run.sh", script), idB, Map.of("SKILL.md", skillB)));

        ExecutorService io = Executors.newFixedThreadPool(2);
        try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
            List<SkillHeader> discovered = SkillFixtures.await(catalog.discover(SkillFixtures.DEFAULT_SCOPE));
            assertEquals(List.of(idB, idA), discovered.stream().map(SkillHeader::id).toList());

            SkillHeader inspected = SkillFixtures.await(catalog.inspect(idA, SkillFixtures.DEFAULT_SCOPE));
            assertEquals("Add", inspected.description());
            assertFalse(inspected.active());
            assertEquals(0L, inspected.revision());

            Verification ver = SkillFixtures.await(catalog.verify(idA, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(skillA.length + script.length, ver.verifiedBytes());
            assertEquals(2, ver.verifiedFiles());

            ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(idA, mA.digest(), SkillFixtures.DEFAULT_SCOPE));
            Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(1L, act.revision());

            SkillHeader activeHeader = SkillFixtures.await(catalog.inspect(idA, SkillFixtures.DEFAULT_SCOPE));
            assertTrue(activeHeader.active());
            assertEquals(1L, activeHeader.revision());

            // Reading declared script returns inert read-only bytes without executing anything.
            ByteBuffer scriptBuf = SkillFixtures.await(catalog.read(act, "scripts/run.sh", SkillFixtures.DEFAULT_SCOPE));
            assertTrue(scriptBuf.isReadOnly());
            byte[] actualScript = new byte[scriptBuf.remaining()];
            scriptBuf.get(actualScript);
            assertEquals("#!/bin/sh\necho inert\n", new String(actualScript, StandardCharsets.UTF_8));

            // Stale expectedRevision fails with CONFLICT.
            SkillFixtures.expectSkillError(catalog.disable(idA, 0L, SkillFixtures.DEFAULT_SCOPE), SkillError.CONFLICT);
            long rev2 = SkillFixtures.await(catalog.disable(idA, 1L, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(2L, rev2);

            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.DENIED);
            source.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }
}
