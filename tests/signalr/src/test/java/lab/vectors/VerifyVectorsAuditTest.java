package lab.vectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.io.TempDir;

/**
 * Full SR-P01 vector audit executed by {@code :signalr-lab:verifyVectors}.
 * Verifies the immutable ASP.NET Core v11.0.1 {@code UPSTREAM} Git tree and blob OIDs, invokes the locked
 * .NET 11 {@code Codec verify} audit, exercises negative tamper clones against {@code Codec verify}, and emits
 * a schema-1 {@code receipt.json} when invoked under {@code -PsrRun=<run.json>}.
 */
@Tag("verifyVectors")
public final class VerifyVectorsAuditTest {
    /** Total number of mandatory audit tests that must succeed before a PASS receipt may be written. */
    private static final int EXPECTED_AUDIT_TESTS = 3;

    /** Tracks how many audit tests succeeded in this JVM run. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();

    /** Tracks whether any audit test failed or aborted in this JVM run. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();

    /** Resolved Korda repository root for this audit invocation. */
    private static Path kordaRoot;

    /** Resolved verified ASP.NET Core v11.0.1 checkout directory. */
    private static Path upstreamRoot;

    /** JUnit test watcher ensuring receipt emission remains strictly fail-closed. */
    @RegisterExtension
    static final TestWatcher OUTCOME_WATCHER = new TestWatcher() {
        /**
         * Increments the passed test count on test success.
         *
         * @param context JUnit extension context
         */
        @Override
        public void testSuccessful(ExtensionContext context) {
            PASSED_COUNT.incrementAndGet();
        }

        /**
         * Marks the suite as failed so no PASS receipt can be emitted.
         *
         * @param context JUnit extension context
         * @param cause test failure cause
         */
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }

        /**
         * Marks the suite as failed if a test is aborted.
         *
         * @param context JUnit extension context
         * @param cause abort cause
         */
        @Override
        public void testAborted(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }
    };

    /** Creates the tagged SR-P01 vector audit test class. */
    public VerifyVectorsAuditTest() {}

    /**
     * Resolves Korda and pinned ASP.NET Core {@code UPSTREAM} roots before running audit tests.
     *
     * @throws IOException if resolving or reading the optional run manifest fails
     */
    @BeforeAll
    static void resolveRoots() throws IOException {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        kordaRoot = VectorInventoryValidator.locateKordaRoot();
        String srRun = System.getProperty("sr.run");
        if (srRun != null && !srRun.isBlank()) {
            RunManifest manifest = RunManifest.readAndVerify(Path.of(srRun), kordaRoot);
            upstreamRoot = Path.of(manifest.upstreamRoot()).toAbsolutePath().normalize();
        } else {
            String envUpstream = System.getenv("UPSTREAM");
            if (envUpstream == null || envUpstream.isBlank()) {
                throw new IllegalStateException("UPSTREAM environment variable is required for :signalr-lab:verifyVectors");
            }
            upstreamRoot = Path.of(envUpstream).toAbsolutePath().normalize();
        }
    }

    /**
     * Verifies the pinned ASP.NET Core v11.0.1 commit, clean {@code src/SignalR} tree, and every Git blob OID
     * recorded in {@code tests/signalr/vectors/manifest.json}.
     *
     * @throws Exception if Git inspection or inventory validation fails
     */
    @Test
    void upstreamGitCheckoutAndPinnedBlobsMatchManifest() throws Exception {
        String head = runProcess(upstreamRoot, List.of("git", "--no-replace-objects", "rev-parse", "HEAD")).output().trim();
        assertEquals(RunManifest.EXPECTED_UPSTREAM_SHA, head);

        String dirty = runProcess(upstreamRoot, List.of("git", "status", "--porcelain", "--untracked-files=all", "--", "src/SignalR")).output().trim();
        assertTrue(dirty.isEmpty(), "UPSTREAM src/SignalR must be clean, got: " + dirty);

        Path vectorsDir = kordaRoot.resolve("tests/signalr/vectors");
        VectorInventoryValidator.validateInventory(vectorsDir);

        Map<String, Object> manifest = JsonStrict.parseObject(Files.readString(vectorsDir.resolve("manifest.json"), StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked")
        Map<String, Object> blobs = (Map<String, Object>) manifest.get("sourceBlobs");
        for (Map.Entry<String, Object> entry : blobs.entrySet()) {
            String rel = entry.getKey();
            String expectedOid = (String) entry.getValue();
            String ls = runProcess(upstreamRoot, List.of(
                "git", "--no-replace-objects", "ls-tree", RunManifest.EXPECTED_UPSTREAM_SHA, "--", "src/SignalR/" + rel
            )).output().trim();
            String[] parts = ls.split("\\s+");
            assertTrue(parts.length >= 3 && "blob".equals(parts[1]), "Missing Git blob for src/SignalR/" + rel);
            assertEquals(expectedOid, parts[2], "Git blob OID mismatch for src/SignalR/" + rel);
        }
    }

    /**
     * Executes the exact SR-P01 locked {@code dotnet restore} and {@code Codec verify} commands against
     * {@code UPSTREAM} and {@code tests/signalr/vectors}.
     *
     * @throws Exception if process execution fails
     */
    @Test
    void dotnetCodecVerifyPassesInLockedMode() throws Exception {
        Path dotnetDir = kordaRoot.resolve("tests/signalr/dotnet");
        ProcessOutcome restore = runProcess(dotnetDir, List.of("dotnet", "restore", "Codec/Codec.csproj", "--locked-mode"));
        assertEquals(0, restore.exitCode(), "dotnet restore --locked-mode failed:\n" + restore.output());

        ProcessOutcome verify = runProcess(dotnetDir, List.of(
            "dotnet", "run", "--project", "Codec/Codec.csproj", "--no-restore", "--",
            "verify", "--source", upstreamRoot.toString(), "--inventory", "../vectors"
        ));
        assertEquals(0, verify.exitCode(), "Codec verify failed:\n" + verify.output());
        assertTrue(verify.output().contains("SR-P01 Codec Verification PASS"), verify.output());
        assertTrue(verify.output().contains("family.wire_f_vectors=32"), verify.output());
        assertTrue(verify.output().contains("family.wire_f_json_proper_prefixes=666"), verify.output());
        assertTrue(verify.output().contains("family.wire_f_binary_proper_prefixes=141"), verify.output());
        assertTrue(verify.output().contains("family.sr_wire_gates=12"), verify.output());
        assertTrue(verify.output().contains("family.upstream_roster_total=579"), verify.output());
        assertTrue(verify.output().lines().anyMatch("codec.roundtrip-exact=113"::equals), verify.output());
        assertTrue(verify.output().lines().anyMatch("codec.parse-exact=6"::equals), verify.output());
        assertTrue(verify.output().lines().anyMatch("codec.raw-result-roundtrip-ok=8"::equals), verify.output());
    }

    /**
     * Exercises negative tamper controls against {@code dotnet Codec verify} using isolated temporary copies
     * of {@code tests/signalr/vectors/}, proving every single tamper exits nonzero.
     *
     * @param tempDir temporary directory for isolated tamper clones
     * @throws Exception if cloning or process execution fails
     */
    @Test
    void dotnetCodecVerifyRejectsTamperedClones(@TempDir Path tempDir) throws Exception {
        Path dotnetDir = kordaRoot.resolve("tests/signalr/dotnet");
        Path vectorsDir = kordaRoot.resolve("tests/signalr/vectors");

        // Ensure Codec is restored in locked mode and built independently of JUnit test order
        ProcessOutcome restore = runProcess(dotnetDir, List.of("dotnet", "restore", "Codec/Codec.csproj", "--locked-mode"));
        assertEquals(0, restore.exitCode(), "Codec locked restore failed:\n" + restore.output());
        ProcessOutcome build = runProcess(dotnetDir, List.of("dotnet", "build", "Codec/Codec.csproj", "--no-restore"));
        assertEquals(0, build.exitCode(), "Codec build failed:\n" + build.output());

        // 1. Missing row tamper
        Path missingRow = copyVectorsTo(vectorsDir, tempDir.resolve("missing-row"));
        Path missingRoster = missingRow.resolve("upstream-roster.jsonl");
        List<String> lines = new ArrayList<>(Files.readAllLines(missingRoster, StandardCharsets.UTF_8));
        lines.remove(lines.size() - 1);
        Files.write(missingRoster, lines, StandardCharsets.UTF_8);
        VectorInventoryTest.recomputeManifestFileHash(missingRow, "upstream-roster.jsonl");
        assertTamperRejected(dotnetDir, missingRow, "familyCounts mismatch");

        // 2. Duplicate sourceKey tamper
        Path dupKey = copyVectorsTo(vectorsDir, tempDir.resolve("dup-key"));
        Path dupRoster = dupKey.resolve("upstream-roster.jsonl");
        List<String> dupLines = new ArrayList<>(Files.readAllLines(dupRoster, StandardCharsets.UTF_8));
        dupLines.add(dupLines.getFirst());
        Files.write(dupRoster, dupLines, StandardCharsets.UTF_8);
        VectorInventoryTest.recomputeManifestFileHash(dupKey, "upstream-roster.jsonl");
        assertTamperRejected(dotnetDir, dupKey, "Duplicate sourceKey");

        // 3. Altered blob OID tamper
        Path badBlob = copyVectorsTo(vectorsDir, tempDir.resolve("bad-blob"));
        Path badManifest = badBlob.resolve("manifest.json");
        String mText = Files.readString(badManifest, StandardCharsets.UTF_8);
        Files.writeString(badManifest,
            mText.replaceFirst("\"0ac92cb6a41d745019f468aaddf3f66929a40a6c\"", "\"ffffffffffffffffffffffffffffffffffffffff\""),
            StandardCharsets.UTF_8);
        assertTamperRejected(dotnetDir, badBlob, "Git blob OID mismatch");

        // 4. Altered SHA-256 tamper
        Path badSha = copyVectorsTo(vectorsDir, tempDir.resolve("bad-sha"));
        Path wirePath = badSha.resolve("wire-f-cases.json");
        Files.writeString(wirePath,
            Files.readString(wirePath, StandardCharsets.UTF_8).replaceFirst("\"framedSha256\": \"[0-9a-f]{64}\"",
                "\"framedSha256\": \"1111111111111111111111111111111111111111111111111111111111111111\""),
            StandardCharsets.UTF_8);
        VectorInventoryTest.recomputeManifestFileHash(badSha, "wire-f-cases.json");
        assertTamperRejected(dotnetDir, badSha, "Framed SHA-256 mismatch");

        // 5. Invalid disposition tamper
        Path badDisp = copyVectorsTo(vectorsDir, tempDir.resolve("bad-disp"));
        Path gatesPath = badDisp.resolve("sr-wire-gates.json");
        Files.writeString(gatesPath,
            Files.readString(gatesPath, StandardCharsets.UTF_8).replaceFirst("\"disposition\": \"execute\"", "\"disposition\": \"ignored\""),
            StandardCharsets.UTF_8);
        VectorInventoryTest.recomputeManifestFileHash(badDisp, "sr-wire-gates.json");
        assertTamperRejected(dotnetDir, badDisp, "Invalid disposition");

        Path reclassified = copyVectorsTo(vectorsDir, tempDir.resolve("reclassified"));
        VectorInventoryTest.replaceRosterField(reclassified, "disposition", "execute", "upstream-internal");
        assertTamperRejected(dotnetDir, reclassified, "frozen manifest");

        // A complete frame can parse to a binding failure. It cannot count as a successful invocation.
        Path wrongArity = copyVectorsTo(vectorsDir, tempDir.resolve("wrong-arity"));
        VectorInventoryTest.replaceRosterField(wrongArity, "rowName",
            "InvocationWithNoHeadersNoIdAndArrayOfCustomObjectArgs", "InvocationWithNoHeadersNoIdAndSingleIntArg");
        assertTamperRejected(dotnetDir, wrongArity, "InvocationBindingFailureMessage");

        Path wrongResult = copyVectorsTo(vectorsDir, tempDir.resolve("wrong-result"));
        VectorInventoryTest.replaceRosterField(wrongResult, "rowName", "SimpleResult", "ComplexResult");
        assertTamperRejected(dotnetDir, wrongResult, "Typed result mismatch");

        Path wrongHandshake = copyVectorsTo(vectorsDir, tempDir.resolve("wrong-handshake"));
        VectorInventoryTest.replaceRosterField(wrongHandshake, "microsoftExpectation", "secondProtocol", "firstProtocol");
        assertTamperRejected(dotnetDir, wrongHandshake, "Handshake request mismatch");
    }

    /**
     * Emits the schema-1 {@code verifyVectors} receipt when running under {@code -PsrRun=<run.json>} and all
     * mandatory audit tests succeeded.
     *
     * @throws IOException if reading the manifest or writing {@code receipt.json} fails
     */
    @AfterAll
    static void writeReceiptIfQualifiedRun() throws IOException {
        String srRun = System.getProperty("sr.run");
        if (srRun == null || srRun.isBlank()) {
            return;
        }
        if (ANY_FAILURE.get() || PASSED_COUNT.get() != EXPECTED_AUDIT_TESTS) {
            return;
        }
        Path manifestPath = Path.of(srRun).toAbsolutePath().normalize();
        RunManifest manifest = RunManifest.readAndVerify(manifestPath, kordaRoot);
        String selector = System.getProperty("sr.selector", "verifyVectors");
        String attemptId = System.getProperty("sr.attemptId");
        String manifestSha = System.getProperty("sr.manifestSha256");
        if (attemptId == null || attemptId.isBlank() || manifestSha == null || manifestSha.isBlank()) {
            throw new IllegalStateException("Missing sr.attemptId or sr.manifestSha256 system property");
        }

        Path attemptDir = manifestPath.getParent().resolve("results").resolve(selector).resolve(attemptId);
        if (!Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing allocated attempt directory: " + attemptDir);
        }

        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema", 1L);
        receipt.put("selector", selector);
        receipt.put("runId", manifest.runId());
        receipt.put("attemptId", attemptId);
        receipt.put("korda", manifest.korda());
        receipt.put("version", manifest.version());
        receipt.put("toolsJava", manifest.tools().java());
        receipt.put("fixtures", manifest.fixtures());
        receipt.put("locks", manifest.locks());
        receipt.put("manifestSha256", manifestSha);
        receipt.put("status", "PASS");

        String json = JsonStrict.stringify(receipt) + "\n";
        Files.writeString(attemptDir.resolve("receipt.json"), json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    /**
     * Asserts that {@code dotnet Codec verify} exits nonzero on a tampered inventory clone.
     *
     * @param dotnetDir working directory containing {@code Codec/Codec.csproj}
     * @param tamperedDir isolated tampered vectors directory
     * @param diagnostic required cause of rejection so unrelated failures cannot pass the test
     * @throws Exception if launching the process fails
     */
    private static void assertTamperRejected(Path dotnetDir, Path tamperedDir, String diagnostic) throws Exception {
        ProcessOutcome outcome = runProcess(dotnetDir, List.of(
            "dotnet", "run", "--project", "Codec/Codec.csproj", "--no-build", "--",
            "verify", "--source", upstreamRoot.toString(), "--inventory", tamperedDir.toString()
        ));
        assertNotEquals(0, outcome.exitCode(), "Codec accepted " + tamperedDir.getFileName() + ":\n" + outcome.output());
        assertTrue(outcome.output().contains(diagnostic), "Expected " + diagnostic + ":\n" + outcome.output());
    }

    /**
     * Copies all regular files from {@code src} to {@code dst}.
     *
     * @param src source vectors directory
     * @param dst destination clone directory
     * @return destination clone directory
     * @throws IOException if copying fails
     */
    private static Path copyVectorsTo(Path src, Path dst) throws IOException {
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
        return dst;
    }

    /**
     * Captures the exit code and combined standard output/error of an external command.
     *
     * @param exitCode process exit status
     * @param output combined UTF-8 stdout and stderr
     */
    private record ProcessOutcome(int exitCode, String output) {}

    /**
     * Executes an external process in {@code workingDir} and captures its exit code and combined output.
     *
     * @param workingDir directory in which to run the command
     * @param command argv list
     * @return captured process outcome
     * @throws Exception if process execution fails
     */
    private static ProcessOutcome runProcess(Path workingDir, List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command)
            .directory(workingDir.toFile())
            .redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        return new ProcessOutcome(rc, output);
    }
}
