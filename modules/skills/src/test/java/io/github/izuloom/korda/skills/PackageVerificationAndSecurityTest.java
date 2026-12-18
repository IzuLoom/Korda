package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies SK-D01, SK-D03, SK-T01, SK-T03, and SK-R01 exact byte hashing, manifest boundaries,
 * path rejection, descriptor-safe symlink checks, and compatibility validation.
 */
final class PackageVerificationAndSecurityTest {
    /** Creates the package verification and security test suite. */
    PackageVerificationAndSecurityTest() {}

    /**
     * Verifies SK-D01 and SK-T01 exact LF/CRLF byte lengths (63/69), file SHA-256 hashes, manifest
     * canonical hashes, full lifecycle activation and read-only buffer delivery, and rejection when
     * only the final line ending changes.
     */
    @Test
    void verifiesSkD01ExactHashesAndRejectsLineEndingMutation() {
        byte[] lfBytes = SkillFixtures.skD01SkillMdBytes(false);
        byte[] crlfBytes = SkillFixtures.skD01SkillMdBytes(true);
        assertEquals(63, lfBytes.length);
        assertEquals(69, crlfBytes.length);
        assertEquals(SkillFixtures.SK_D01_LF_FILE_SHA, SkillValidation.sha256Hex(lfBytes));
        assertEquals(SkillFixtures.SK_D01_CRLF_FILE_SHA, SkillValidation.sha256Hex(crlfBytes));

        Manifest lfManifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", lfBytes),
                Set.of(),
                Optional.empty(),
                "sig-lf");
        Manifest crlfManifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", crlfBytes),
                Set.of(),
                Optional.empty(),
                "sig-crlf");
        assertEquals(SkillFixtures.SK_D01_LF_MANIFEST_SHA, lfManifest.digest());
        assertEquals(SkillFixtures.SK_D01_CRLF_MANIFEST_SHA, crlfManifest.digest());

        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            // LF full lifecycle
            SkillFixtures.MemorySkillSource lfSource = new SkillFixtures.MemorySkillSource(lfManifest, Map.of("SKILL.md", lfBytes));
            try (SkillCatalog catalog = SkillCatalogs.open(lfSource, SkillFixtures.ALLOW_ALL, io)) {
                Verification v = SkillFixtures.await(catalog.verify(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE));
                assertEquals(63L, v.verifiedBytes());
                assertEquals(1, v.verifiedFiles());
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, lfManifest.digest(), SkillFixtures.DEFAULT_SCOPE));
                Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
                assertEquals(1L, act.revision());

                ByteBuffer buf = SkillFixtures.await(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
                assertTrue(buf.isReadOnly());
                byte[] readBytes = new byte[buf.remaining()];
                buf.get(readBytes);
                assertArrayEquals(lfBytes, readBytes);

                // Mutate ONLY the final line ending from LF to CRLF -> verification must reject prior digest.
                byte[] mutatedEnding = new byte[lfBytes.length + 1];
                System.arraycopy(lfBytes, 0, mutatedEnding, 0, lfBytes.length - 1);
                mutatedEnding[lfBytes.length - 1] = '\r';
                mutatedEnding[lfBytes.length] = '\n';
                lfSource.putRawBytes(SkillFixtures.MATH_A_ID, "SKILL.md", mutatedEnding);
                SkillFixtures.expectSkillError(catalog.verify(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE), SkillError.DIGEST_CHANGED);
                SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.DIGEST_CHANGED);
                lfSource.assertEveryStreamClosedOnce();
            }

            // CRLF full lifecycle
            SkillFixtures.MemorySkillSource crlfSource = new SkillFixtures.MemorySkillSource(crlfManifest, Map.of("SKILL.md", crlfBytes));
            try (SkillCatalog catalog = SkillCatalogs.open(crlfSource, SkillFixtures.ALLOW_ALL, io)) {
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, crlfManifest.digest(), SkillFixtures.DEFAULT_SCOPE));
                Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
                ByteBuffer buf = SkillFixtures.await(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
                assertTrue(buf.isReadOnly());
                assertEquals(69, buf.remaining());
                crlfSource.assertEveryStreamClosedOnce();
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-T03 path rejection, case-fold collision rejection, undeclared file denial,
     * unexpected manifest digest, and the 512/513 file count boundary.
     */
    @Test
    void enforcesPathCaseFoldUndeclaredAndFileCountBoundaries() {
        List<String> invalidPaths = List.of(
                "",
                "/etc/passwd",
                "../escape.txt",
                "a/../b.txt",
                "./SKILL.md",
                "C:/windows/win.ini",
                "\\\\server\\share\\file",
                "dir\\file.txt",
                "dir//file.txt",
                "file.",
                "sub/CON.txt",
                "sub/nul",
                "sub/file%2e%2e",
                "a".repeat(256)
        );
        String zeroSha = "0".repeat(64);
        for (String bad : invalidPaths) {
            assertThrows(IllegalArgumentException.class, () -> new SkillFile(bad, 1L, zeroSha));
        }

        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        byte[] extra = "hello".getBytes(StandardCharsets.UTF_8);

        // Duplicate ASCII case variant -> UNSAFE_SOURCE
        Manifest caseCollision = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", skillMd, "refs/Data.txt", extra, "refs/data.txt", extra),
                Set.of(),
                Optional.empty(),
                "sig-case");
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            SkillFixtures.MemorySkillSource caseSrc = new SkillFixtures.MemorySkillSource(
                    caseCollision, Map.of("SKILL.md", skillMd, "refs/Data.txt", extra, "refs/data.txt", extra));
            try (SkillCatalog catalog = SkillCatalogs.open(caseSrc, SkillFixtures.ALLOW_ALL, io)) {
                SkillFixtures.expectSkillError(catalog.verify(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE), SkillError.UNSAFE_SOURCE);
                assertEquals(0, caseSrc.openCount());
            }

            // 513th entry -> LIMIT before opening any stream
            Map<String, byte[]> files513 = new LinkedHashMap<>();
            files513.put("SKILL.md", skillMd);
            for (int i = 0; i < 512; i++) {
                files513.put("f/file-" + i + ".txt", extra);
            }
            Manifest tooManyFiles = SkillFixtures.buildManifest(
                    SkillFixtures.MATH_A_ID, files513, Set.of(), Optional.empty(), "sig-513");
            SkillFixtures.MemorySkillSource src513 = new SkillFixtures.MemorySkillSource(tooManyFiles, files513);
            try (SkillCatalog catalog = SkillCatalogs.open(src513, SkillFixtures.ALLOW_ALL, io)) {
                SkillFixtures.expectSkillError(catalog.verify(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE), SkillError.LIMIT);
                assertEquals(0, src513.openCount());
            }

            // 129 packages -> LIMIT before opening any stream
            List<Manifest> manifests129 = new ArrayList<>(129);
            Map<SkillId, Map<String, byte[]>> byId = new LinkedHashMap<>();
            for (int i = 0; i < 129; i++) {
                SkillId id = new SkillId("fixture", "skill-" + i, "1");
                manifests129.add(SkillFixtures.buildManifest(id, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-" + i));
                byId.put(id, Map.of("SKILL.md", skillMd));
            }
            SkillFixtures.MemorySkillSource src129 = new SkillFixtures.MemorySkillSource(manifests129, byId);
            try (SkillCatalog catalog = SkillCatalogs.open(src129, SkillFixtures.ALLOW_ALL, io)) {
                SkillFixtures.expectSkillError(catalog.discover(SkillFixtures.DEFAULT_SCOPE), SkillError.LIMIT);
                assertEquals(0, src129.openCount());
            }

            // Undeclared file request + unexpected manifest digest + forged activation
            Manifest valid = SkillFixtures.buildManifest(
                    SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-ok");
            SkillFixtures.MemorySkillSource validSrc = new SkillFixtures.MemorySkillSource(valid, Map.of("SKILL.md", skillMd));
            try (SkillCatalog catalog = SkillCatalogs.open(validSrc, SkillFixtures.ALLOW_ALL, io)) {
                SkillFixtures.expectSkillError(
                        catalog.resolve(SkillFixtures.MATH_A_ID, "a".repeat(64), SkillFixtures.DEFAULT_SCOPE),
                        SkillError.DIGEST_CHANGED);
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, valid.digest(), SkillFixtures.DEFAULT_SCOPE));
                Activation real = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));

                // Forged activation with identical record fields must be rejected with DENIED.
                Activation forged = new Activation(real.id(), real.digest(), real.revision(), real.scopeDigest());
                assertEquals(real, forged);
                SkillFixtures.expectSkillError(catalog.read(forged, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.DENIED);

                // Undeclared canonical file request must fail with DENIED and open zero streams.
                int opensBefore = validSrc.openCount();
                SkillFixtures.expectSkillError(catalog.read(real, "refs/secret.txt", SkillFixtures.DEFAULT_SCOPE), SkillError.DENIED);
                assertEquals(opensBefore, validSrc.openCount());

                // Noncanonical read paths fail synchronously with IllegalArgumentException.
                assertThrows(IllegalArgumentException.class, () -> catalog.read(real, "../secret.txt", SkillFixtures.DEFAULT_SCOPE));
                assertThrows(IllegalArgumentException.class, () -> catalog.read(real, "C:/secret.txt", SkillFixtures.DEFAULT_SCOPE));
                validSrc.assertEveryStreamClosedOnce();
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-D03 descriptor-safe file-backed source: rejects symlink directory swap, rejects
     * unavailable descriptor mode with {@link SkillError#UNSAFE_SOURCE}, and rejects one-byte
     * mutation with {@link SkillError#DIGEST_CHANGED}.
     *
     * @param tempDir JUnit temporary directory
     * @throws IOException if fixture file setup fails
     */
    @Test
    void descriptorSafeFileSourceRejectsSymlinkSwapUnavailableModeAndMutation(@TempDir Path tempDir) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("skills-root"));
        Path pkgDir = Files.createDirectories(root.resolve("math-a"));
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Files.write(pkgDir.resolve("SKILL.md"), skillMd);

        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-fs");
        SkillFixtures.DescriptorSafeFileSource fsSource = new SkillFixtures.DescriptorSafeFileSource(root);
        fsSource.registerSkill(manifest);

        ExecutorService io = Executors.newFixedThreadPool(2);
        try (SkillCatalog catalog = SkillCatalogs.open(fsSource, SkillFixtures.ALLOW_ALL, io)) {
            ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                    SkillFixtures.MATH_A_ID, manifest.digest(), SkillFixtures.DEFAULT_SCOPE));
            Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
            ByteBuffer initial = SkillFixtures.await(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
            assertEquals(63, initial.remaining());

            // Force unavailable descriptor mode -> UNSAFE_SOURCE without fallback
            fsSource.setDescriptorModeAvailable(false);
            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.UNSAFE_SOURCE);
            fsSource.setDescriptorModeAvailable(true);

            // Mutate file length by 1 byte -> DIGEST_CHANGED
            byte[] mutated = new byte[skillMd.length + 1];
            System.arraycopy(skillMd, 0, mutated, 0, skillMd.length);
            mutated[skillMd.length] = '!';
            Files.write(pkgDir.resolve("SKILL.md"), mutated);
            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.DIGEST_CHANGED);
            Files.write(pkgDir.resolve("SKILL.md"), skillMd);

            // Swap validated directory with a symlink -> UNSAFE_SOURCE
            Path decoy = Files.createDirectories(tempDir.resolve("decoy"));
            Files.write(decoy.resolve("SKILL.md"), skillMd);
            Files.delete(pkgDir.resolve("SKILL.md"));
            Files.delete(pkgDir);
            Files.createSymbolicLink(pkgDir, decoy);

            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.UNSAFE_SOURCE);
            fsSource.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-R01 compatibility mismatch rejection ({@link SkillError#INCOMPATIBLE}), matching
     * compatibility activation, and old activation rejection after {@code grantRevision} changes.
     */
    @Test
    void enforcesCompatibilityMatchAndGrantRevisionBinding() {
        byte[] skillMdWithCompat = ("---\nname: math-a\ndescription: Add\ncompatibility: java-25\n---\ntwo\n")
                .getBytes(StandardCharsets.UTF_8);

        // Header declares compatibility=java-25 while manifest omits compatibility -> INCOMPATIBLE on activate.
        Manifest mismatchedManifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", skillMdWithCompat),
                Set.of(),
                Optional.empty(),
                "sig-mismatch");
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            SkillFixtures.MemorySkillSource mismatchSrc = new SkillFixtures.MemorySkillSource(
                    mismatchedManifest, Map.of("SKILL.md", skillMdWithCompat));
            try (SkillCatalog catalog = SkillCatalogs.open(mismatchSrc, SkillFixtures.ALLOW_ALL, io)) {
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, mismatchedManifest.digest(), SkillFixtures.DEFAULT_SCOPE));
                SkillFixtures.expectSkillError(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE), SkillError.INCOMPATIBLE);
                mismatchSrc.assertEveryStreamClosedOnce();
            }

            // Matching compatibility in both header and manifest succeeds, then grantRevision change rejects old handle.
            Manifest matchingManifest = SkillFixtures.buildManifest(
                    SkillFixtures.MATH_A_ID,
                    Map.of("SKILL.md", skillMdWithCompat),
                    Set.of(),
                    Optional.of("java-25"),
                    "sig-match");
            SkillFixtures.MemorySkillSource matchSrc = new SkillFixtures.MemorySkillSource(
                    matchingManifest, Map.of("SKILL.md", skillMdWithCompat));
            try (SkillCatalog catalog = SkillCatalogs.open(matchSrc, SkillFixtures.ALLOW_ALL, io)) {
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, matchingManifest.digest(), SkillFixtures.DEFAULT_SCOPE));
                Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
                ByteBuffer ok = SkillFixtures.await(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
                assertEquals(skillMdWithCompat.length, ok.remaining());

                Scope newerGrant = new Scope("alice", "ns", Set.of(), 2L);
                SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", newerGrant), SkillError.DENIED);
                SkillHeader inactive = SkillFixtures.await(catalog.inspect(act.id(), newerGrant));
                assertFalse(inactive.active());
                assertEquals(act.revision(), inactive.revision());
                Scope differentPermissions = new Scope("alice", "ns", Set.of("extra"), 1L);
                assertFalse(SkillFixtures.await(catalog.discover(differentPermissions)).getFirst().active());
                SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", differentPermissions), SkillError.DENIED);
                Activation next = SkillFixtures.await(catalog.activate(resolved, act.revision(), SkillFixtures.DEFAULT_SCOPE));
                assertNotEquals(act.scopeDigest(), next.scopeDigest());
                matchSrc.assertEveryStreamClosedOnce();
            }
        } finally {
            io.shutdownNow();
        }
    }

    /** Checks the activation array with sorted permissions and a lossless 64-bit grant revision. */
    @Test
    void hashesCanonicalActivationArray() {
        Scope scope = new Scope("alice", "ns", Set.of("z", "a"), Long.MAX_VALUE);
        assertEquals("6a6b5e763716af54398eeebdb6fbbf3bcfe68fd62a2016a62ceb0449b906f400",
                SkillValidation.computeScopeDigest(scope, SkillFixtures.SK_D01_LF_MANIFEST_SHA, new byte[16]));
    }

    /** A source retaining the buffer passed to read cannot alter bytes after verification. */
    @Test
    void keepsVerifiedBytesPrivateAcrossStreamClose() {
        byte[] bytes = SkillFixtures.skD01SkillMdBytes(false);
        var files = Map.of("SKILL.md", bytes);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, files, Set.of(), Optional.empty(), "sig-private");
        var source = new SkillFixtures.MemorySkillSource(manifest, files);
        Scope scope = SkillFixtures.DEFAULT_SCOPE;
        try (var io = Executors.newSingleThreadExecutor();
                SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
            ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(manifest.id(), manifest.digest(), scope));
            Activation handle = SkillFixtures.await(catalog.activate(resolved, 0L, scope));
            source.setCustomStreamFactory(path -> new ByteArrayInputStream(bytes) {
                private byte[] retained;

                /**
                 * Remembers the caller's buffer while serving the original bytes.
                 *
                 * @param target destination buffer
                 * @param offset first destination index
                 * @param length maximum transfer size
                 * @return transferred count or -1 at end of stream
                 */
                @Override
                public int read(byte[] target, int offset, int length) {
                    retained = target;
                    return super.read(target, offset, length);
                }

                /** Overwrites the retained buffer after the final digest check. */
                @Override
                public void close() {
                    java.util.Arrays.fill(retained, (byte) 0);
                }
            });
            assertEquals(ByteBuffer.wrap(bytes), SkillFixtures.await(catalog.read(handle, "SKILL.md", scope)));
            source.assertEveryStreamClosedOnce();
        }
    }
}
