package lab.vectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import lab.bootstrap.DigestSets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Untagged fast JVM unit tests for the frozen SR-P01 vector inventory under {@code tests/signalr/vectors/}.
 * Executes inside {@code :signalr-lab:test} and {@code :signalr-lab:check} without requiring {@code UPSTREAM}
 * or {@code dotnet} on {@code PATH} per SR-B02.
 */
public final class VectorInventoryTest {
    /** Creates the untagged fast JVM vector inventory test suite. */
    public VectorInventoryTest() {}

    /**
     * Validates the live vector inventory schema, F01-F16 exact encodings, 666 JSON and 141 binary
     * proper prefix counts, W01-W12 gates, fixture deviations, and deterministic set digests.
     *
     * @param tempDir temporary directory for testing Git-tracked {@link DigestSets#computeFixturesDigest}
     * @throws Exception if reading files or executing Git fails
     */
    @Test
    void inventoryMatchesSchemaCountsAndDigests(@TempDir Path tempDir) throws Exception {
        Path kordaRoot = VectorInventoryValidator.locateKordaRoot();
        Path vectorsDir = kordaRoot.resolve("tests/signalr/vectors");

        VectorInventoryValidator.ValidationSummary summary = VectorInventoryValidator.validateInventory(vectorsDir);
        assertEquals(32, summary.fEncodingCount());
        assertEquals(666, summary.jsonProperPrefixes());
        assertEquals(141, summary.binaryProperPrefixes());
        assertEquals(12, summary.gateCount());
        assertTrue(summary.deviationCount() >= 6);
        assertTrue(summary.sourceBlobCount() >= 28);
        assertEquals(579, summary.rosterRowCount());

        // Verify DigestSets.computeSetDigest over the live vectors directory
        List<String> relPaths;
        try (var stream = Files.walk(vectorsDir)) {
            relPaths = stream.filter(Files::isRegularFile)
                .map(p -> kordaRoot.relativize(p).toString().replace('\\', '/'))
                .toList();
        }
        String workingDigest = DigestSets.computeSetDigest(kordaRoot, relPaths, false);
        assertEquals(64, workingDigest.length());

        // Verify DigestSets.computeFixturesDigest on a clean temporary Git repository containing exact copies
        Path repo = tempDir.resolve("repo");
        Path repoVectors = repo.resolve("tests/signalr/vectors");
        copyDirectory(vectorsDir, repoVectors);
        runGit(repo, "init", "-q");
        runGit(repo, "config", "user.email", "oracle@korda.local");
        runGit(repo, "config", "user.name", "Korda Oracle");
        runGit(repo, "add", "tests/signalr/vectors");
        runGit(repo, "commit", "-q", "-m", "Freeze vectors");

        String fixturesDigest = DigestSets.computeFixturesDigest(repo);
        assertEquals(workingDigest, fixturesDigest);
    }

    /**
     * Verifies that removing a single row from {@code upstream-roster.jsonl} is rejected.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsMissingRowMutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Path roster = copy.resolve("upstream-roster.jsonl");
        List<String> lines = Files.readAllLines(roster, StandardCharsets.UTF_8);
        lines.remove(lines.size() - 1);
        Files.write(roster, lines, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, "upstream-roster.jsonl");

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * Verifies that duplicating an existing {@code sourceKey} in {@code upstream-roster.jsonl} is rejected.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsDuplicateSourceKeyMutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Path roster = copy.resolve("upstream-roster.jsonl");
        List<String> lines = Files.readAllLines(roster, StandardCharsets.UTF_8);
        lines.add(lines.getFirst());
        Files.write(roster, lines, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, "upstream-roster.jsonl");

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * Verifies that altering a recorded SHA-256 digest in {@code wire-f-cases.json} is rejected.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsAlteredSha256Mutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Path wire = copy.resolve("wire-f-cases.json");
        String content = Files.readString(wire, StandardCharsets.UTF_8);
        String mutated = content.replaceFirst("\"framedSha256\": \"[0-9a-f]{64}\"",
            "\"framedSha256\": \"0000000000000000000000000000000000000000000000000000000000000000\"");
        Files.writeString(wire, mutated, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, "wire-f-cases.json");

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * Verifies that shifting a framing separator byte in {@code wire-f-cases.json} is rejected even when
     * its manifest file digest is recalculated.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsAlteredFramingOffsetMutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Path wire = copy.resolve("wire-f-cases.json");
        String content = Files.readString(wire, StandardCharsets.UTF_8);
        // Corrupt the binary prefix of F12 (029106 -> 039106) and update its framedSha256 to isolate framing check
        byte[] badFramed = new byte[] { 0x03, (byte) 0x91, 0x06 };
        String badSha = DigestSets.sha256Hex(badFramed);
        String goodSha = DigestSets.sha256Hex(new byte[] { 0x02, (byte) 0x91, 0x06 });
        String mutated = content
            .replace("\"framedHex\": \"029106\"", "\"framedHex\": \"039106\"")
            .replace("\"framedBase64\": \"ApEG\"", "\"framedBase64\": \"A5EG\"")
            .replace("\"framedSha256\": \"" + goodSha + "\"", "\"framedSha256\": \"" + badSha + "\"");
        Files.writeString(wire, mutated, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, "wire-f-cases.json");

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * Verifies that substituting an unrecognized disposition value is rejected.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsInvalidDispositionMutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Path gates = copy.resolve("sr-wire-gates.json");
        String content = Files.readString(gates, StandardCharsets.UTF_8);
        String mutated = content.replaceFirst("\"disposition\": \"execute\"", "\"disposition\": \"skipped\"");
        Files.writeString(gates, mutated, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, "sr-wire-gates.json");

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * A recognized disposition on the wrong row must fail even after regenerating all dependent hashes.
     *
     * @param tempDir isolated parent of the modified inventory
     * @throws IOException if the fixture cannot be copied or updated
     */
    @Test
    void rejectsRehashedDispositionChange(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        replaceRosterField(copy, "disposition", "execute", "upstream-internal");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> VectorInventoryValidator.validateInventory(copy));
        assertTrue(failure.getMessage().contains("frozen manifest"), failure.getMessage());
    }

    /**
     * Changes a single string field in the first matching row and recomputes the clone's local hashes.
     *
     * @param copy writable inventory clone owned by this test
     * @param field exact string key in the compact roster
     * @param from original value
     * @param to replacement value
     * @throws IOException if reading or updating the clone fails
     */
    static void replaceRosterField(Path copy, String field, String from, String to) throws IOException {
        Path roster = copy.resolve("upstream-roster.jsonl");
        String before = Files.readString(roster, StandardCharsets.UTF_8);
        String pair = "\"%s\":\"%s\"";
        String after = before.replaceFirst(java.util.regex.Pattern.quote(pair.formatted(field, from)),
            java.util.regex.Matcher.quoteReplacement(pair.formatted(field, to)));
        assertNotEquals(before, after, "Missing expected value for " + field);
        Files.writeString(roster, after, StandardCharsets.UTF_8);
        recomputeManifestFileHash(copy, roster.getFileName().toString());
    }

    /**
     * Verifies that dropping an uninventoried extra file into the vectors directory is rejected.
     *
     * @param tempDir isolated temporary directory for mutation testing
     * @throws IOException if file mutation fails
     */
    @Test
    void rejectsExtraUninventoriedFileMutation(@TempDir Path tempDir) throws IOException {
        Path copy = copyVectors(tempDir);
        Files.writeString(copy.resolve("rogue.json"), "{}\n", StandardCharsets.UTF_8);

        assertThrows(IllegalStateException.class, () -> VectorInventoryValidator.validateInventory(copy));
    }

    /**
     * Copies the repository's {@code tests/signalr/vectors} directory into an isolated temp directory.
     *
     * @param tempDir parent temporary directory
     * @return path to the copied vectors directory
     * @throws IOException if copying fails
     */
    private static Path copyVectors(Path tempDir) throws IOException {
        Path src = VectorInventoryValidator.locateKordaRoot().resolve("tests/signalr/vectors");
        Path dst = tempDir.resolve("vectors");
        copyDirectory(src, dst);
        return dst;
    }

    /**
     * Recursively copies regular files from {@code src} into {@code dst}.
     *
     * @param src source directory
     * @param dst destination directory
     * @throws IOException if copying fails
     */
    private static void copyDirectory(Path src, Path dst) throws IOException {
        try (var stream = Files.walk(src)) {
            for (Path p : stream.toList()) {
                Path target = dst.resolve(src.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }

    /**
     * Updates a mutated copy's {@code manifest.json} file entry and {@code inventoryDigest} so negative tests
     * specifically exercise downstream schema, framing, disposition, and row-count checks.
     *
     * @param vectorsCopy mutated copy of the vectors directory
     * @param changedFile filename inside {@code vectorsCopy} that was mutated
     * @throws IOException if reading or writing files fails
     */
    static void recomputeManifestFileHash(Path vectorsCopy, String changedFile) throws IOException {
        Path manifestPath = vectorsCopy.resolve("manifest.json");
        String manifestText = Files.readString(manifestPath, StandardCharsets.UTF_8);
        List<String> files = List.of("fixture-deviations.json", "sr-wire-gates.json", "upstream-roster.jsonl", "wire-f-cases.json");
        StringBuilder digestLines = new StringBuilder();
        String updated = manifestText;
        for (String f : files) {
            byte[] raw = Files.readAllBytes(vectorsCopy.resolve(f));
            String sha = DigestSets.sha256Hex(raw);
            digestLines.append(sha).append(' ').append(f).append('\n');
            if (f.equals(changedFile)) {
                updated = updated.replaceAll(
                    "(\"file\": \"" + java.util.regex.Pattern.quote(f) + "\",\\s*\"bytes\": )\\d+(,\\s*\"sha256\": \")[0-9a-f]{64}(\")",
                    "$1" + raw.length + "$2" + sha + "$3"
                );
            }
        }
        String newInvDigest = DigestSets.sha256Hex(digestLines.toString().getBytes(StandardCharsets.UTF_8));
        updated = updated.replaceAll("(\"inventoryDigest\": \")[0-9a-f]{64}(\")", "$1" + newInvDigest + "$2");
        Files.writeString(manifestPath, updated, StandardCharsets.UTF_8);
    }

    /**
     * Executes a Git command in a temporary test repository and requires exit code zero.
     *
     * @param workingDir repository directory
     * @param args Git arguments
     * @throws Exception if execution fails or returns nonzero
     */
    private static void runGit(Path workingDir, String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd)
            .directory(workingDir.toFile())
            .redirectErrorStream(true)
            .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("git failed (" + rc + "): " + out);
        }
    }
}
