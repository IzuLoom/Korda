package lab.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.RunManifest;
import lab.bootstrap.StagingVerifier;
import lab.bootstrap.WorkRoots;

/**
 * Independent SR-G03 final acceptance verifier reducing a sealed {@code run.json}, clean Git revision,
 * verified {@code UPSTREAM} checkout, staged publications, all seven mandatory reader receipts, and
 * cross-checked reader evidence JSON files without ever requiring its own output as an input.
 */
public final class AcceptanceRunVerifier {
    /** Mandatory evidence JSON filenames expected inside their owning reader attempt directory. */
    private static final Map<String, String> REQUIRED_EVIDENCE_FILES = Map.of(
        "protocolTest", "protocol-evidence.json",
        "interopTest", "interop-evidence.json",
        "tsInteropTest", "ts-interop-evidence.json",
        "stressTest", "stress-evidence.json",
        "packageTest", "package-evidence.json"
    );

    /** Prevents instantiation of this CLI and utility verifier. */
    private AcceptanceRunVerifier() {}

    /**
     * Immutable final reduction verdict returned by {@link #verify(Path, Path)}.
     *
     * @param passed {@code true} only when every mandatory SR-G03 gate passed with zero errors
     * @param runId verified run UUID, or {@code ""} if manifest failed to load
     * @param korda verified Korda HEAD commit SHA, or {@code ""}
     * @param version verified sealed publication version, or {@code ""}
     * @param errors ordered list of verification failures (empty on pass)
     * @param verifiedEvidenceDigests map from evidence filename to verified lowercase SHA-256
     */
    public record VerificationResult(
        boolean passed,
        String runId,
        String korda,
        String version,
        List<String> errors,
        Map<String, String> verifiedEvidenceDigests
    ) {
        /**
         * Creates immutable defensive copies of error and digest collections.
         *
         * @param passed pass flag
         * @param runId run ID
         * @param korda commit SHA
         * @param version artifact version
         * @param errors error list
         * @param verifiedEvidenceDigests verified evidence SHA-256 map
         */
        public VerificationResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
            verifiedEvidenceDigests = verifiedEvidenceDigests == null
                ? Map.of() : Map.copyOf(new LinkedHashMap<>(verifiedEvidenceDigests));
        }
    }

    /**
     * CLI entrypoint executing SR-G03 final run reduction: {@code AcceptanceRunVerifier <srRun> <kordaRoot>}.
     * Prints a compact JSON verdict to stdout and exits 0 strictly on pass, or 1 on any failure.
     *
     * @param args two positional paths: {@code <srRun>} and {@code <kordaRoot>}
     * @throws IOException if reading manifest or evidence files fails fatally
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: AcceptanceRunVerifier <srRun> <kordaRoot>");
        }
        VerificationResult result = verify(Path.of(args[0]), Path.of(args[1]));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", result.passed());
        out.put("runId", result.runId());
        out.put("korda", result.korda());
        out.put("version", result.version());
        out.put("errors", result.errors());
        out.put("verifiedEvidenceDigests", result.verifiedEvidenceDigests());
        System.out.println(JsonStrict.stringify(out));
        if (!result.passed()) {
            System.exit(1);
        }
    }

    /**
     * Runs the complete SR-G03 reduction against a sealed manifest and clean Korda checkout.
     *
     * @param manifestPath absolute path to {@code run.json}
     * @param kordaRoot path to clean Korda checkout
     * @return immutable {@link VerificationResult}
     * @throws IOException if path resolution fails before checks execute
     */
    public static VerificationResult verify(Path manifestPath, Path kordaRoot) throws IOException {
        return verify(manifestPath, kordaRoot, null, null);
    }

    /**
     * Runs the complete SR-G03 reduction with optional explicit matrix and implementation-graph paths.
     *
     * @param manifestPath absolute path to {@code run.json}
     * @param kordaRoot path to clean Korda checkout
     * @param matrixOverride optional explicit {@code mandatory-matrix.json} path
     * @param implementationGraph optional implementation graph path for cross-checking validation IDs
     * @return immutable {@link VerificationResult}
     * @throws IOException if reading files fails outside caught validation errors
     */
    public static VerificationResult verify(
            Path manifestPath,
            Path kordaRoot,
            Path matrixOverride,
            Path implementationGraph) throws IOException {
        List<String> errors = new ArrayList<>();
        Map<String, String> evidenceDigests = new LinkedHashMap<>();
        Path normManifest = manifestPath.toAbsolutePath().normalize();
        Path normKorda = kordaRoot.toAbsolutePath().normalize();
        Path runDir = normManifest.getParent();

        RunManifest manifest;
        try {
            manifest = RunManifest.readAndVerify(normManifest, normKorda);
        } catch (Exception ex) {
            return new VerificationResult(false, "", "", "",
                List.of("MANIFEST_INVALID: " + safeMsg(ex)), Map.of());
        }

        // 1. Validate running GA JDK 27 matches producer manifest tools.java.
        try {
            JvmIdentity.validateCurrent(manifest.tools().java());
        } catch (Exception ex) {
            errors.add("JVM_MISMATCH: " + safeMsg(ex));
        }

        // 2. Validate clean Korda HEAD == manifest.korda() and fixtures/locks digests match.
        try {
            String porcelain = runGit(normKorda, "status", "--porcelain", "--untracked-files=all");
            if (!porcelain.isEmpty()) {
                errors.add("DIRTY_CHECKOUT: Korda working tree is not clean");
            }
            String head = runGit(normKorda, "rev-parse", "HEAD");
            if (!manifest.korda().equals(head)) {
                errors.add("HEAD_MISMATCH: expected " + manifest.korda() + ", got " + head);
            }
            String fixtures = DigestSets.computeFixturesDigest(normKorda);
            if (!manifest.fixtures().equals(fixtures)) {
                errors.add("FIXTURES_DIGEST_DRIFT: expected " + manifest.fixtures() + ", got " + fixtures);
            }
            String locks = DigestSets.computeLocksDigest(normKorda);
            if (!manifest.locks().equals(locks)) {
                errors.add("LOCKS_DIGEST_DRIFT: expected " + manifest.locks() + ", got " + locks);
            }
        } catch (Exception ex) {
            errors.add("CHECKOUT_VERIFY_FAILED: " + safeMsg(ex));
        }

        // 3. Validate UPSTREAM commit SHA and clean src/SignalR.
        try {
            Path upstream = Path.of(manifest.upstreamRoot());
            WorkRoots.rejectSymlinkComponents(upstream.resolve("src/SignalR"));
            String upHead = runGit(upstream, "rev-parse", "HEAD");
            if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(upHead)) {
                errors.add("UPSTREAM_HEAD_MISMATCH: expected " + RunManifest.EXPECTED_UPSTREAM_SHA + ", got " + upHead);
            }
            String upDirty = runGit(upstream, "status", "--porcelain", "--untracked-files=all", "--", "src/SignalR");
            if (!upDirty.isEmpty()) {
                errors.add("UPSTREAM_DIRTY: src/SignalR is not clean");
            }
        } catch (Exception ex) {
            errors.add("UPSTREAM_VERIFY_FAILED: " + safeMsg(ex));
        }

        // 4. Verify staged publications inside <runDir>/repo.
        try {
            StagingVerifier.verifyStagedPublications(runDir, manifest.version());
        } catch (Exception ex) {
            errors.add("PUBLICATION_VERIFY_FAILED: " + safeMsg(ex));
        }

        // 5. Verify frozen acceptance matrix and optional implementation graph.
        try {
            AcceptanceMatrix matrix = matrixOverride != null
                ? AcceptanceMatrix.load(matrixOverride, normKorda.resolve("tests/signalr/vectors"))
                : AcceptanceMatrix.loadFromCheckout(normKorda);
            if (implementationGraph != null) {
                matrix.crossCheckImplementationGraph(implementationGraph);
            }
        } catch (Exception ex) {
            errors.add("MATRIX_VERIFY_FAILED: " + safeMsg(ex));
        }

        // 6. Verify all 7 mandatory reader receipts (excludes optional nativeTest).
        try {
            StagingVerifier.verifyAllReaderReceipts(runDir, manifest);
        } catch (Exception ex) {
            errors.add("READER_RECEIPTS_INVALID: " + safeMsg(ex));
        }

        // 7. Cross-check reader evidence JSON payloads inside each selector's single attempt directory.
        String manifestSha = DigestSets.sha256Hex(normManifest);
        for (Map.Entry<String, String> entry : REQUIRED_EVIDENCE_FILES.entrySet()) {
            String selector = entry.getKey();
            String fileName = entry.getValue();
            verifyEvidenceFile(runDir, manifest, manifestSha, selector, fileName, errors, evidenceDigests);
        }

        return new VerificationResult(
            errors.isEmpty(), manifest.runId(), manifest.korda(), manifest.version(), errors, evidenceDigests);
    }

    /**
     * Validates one reader's evidence JSON file against the sealed manifest identity, pass status,
     * zero-skip invariant, and non-partial stress requirement.
     *
     * @param runDir parent directory of {@code run.json}
     * @param manifest verified manifest
     * @param manifestSha SHA-256 of {@code run.json}
     * @param selector owning mandatory selector
     * @param fileName expected evidence filename
     * @param errors mutable error collector
     * @param digests mutable verified SHA-256 map
     */
    private static void verifyEvidenceFile(
            Path runDir,
            RunManifest manifest,
            String manifestSha,
            String selector,
            String fileName,
            List<String> errors,
            Map<String, String> digests) {
        Path selectorDir = runDir.resolve("results").resolve(selector);
        if (!Files.isDirectory(selectorDir, LinkOption.NOFOLLOW_LINKS)) {
            errors.add("MISSING_EVIDENCE_DIR: " + selector + "/" + fileName);
            return;
        }
        List<Path> attempts;
        try (var stream = Files.list(selectorDir)) {
            attempts = stream.toList();
        } catch (IOException ex) {
            errors.add("EVIDENCE_LIST_FAILED: " + selector + ": " + safeMsg(ex));
            return;
        }
        if (attempts.size() != 1 || !Files.isDirectory(attempts.getFirst(), LinkOption.NOFOLLOW_LINKS)) {
            errors.add("INVALID_ATTEMPT_COUNT: " + selector + " expected 1 attempt, got " + attempts.size());
            return;
        }
        Path attemptDir = attempts.getFirst();
        String attemptId = attemptDir.getFileName().toString();
        Path evidencePath = attemptDir.resolve(fileName);
        if (!Files.isRegularFile(evidencePath, LinkOption.NOFOLLOW_LINKS)) {
            errors.add("MISSING_EVIDENCE_FILE: " + selector + "/" + fileName);
            return;
        }
        try {
            WorkRoots.rejectSymlinkComponents(evidencePath);
            String raw = Files.readString(evidencePath, StandardCharsets.UTF_8);
            Map<String, Object> obj = JsonStrict.parseObject(raw);
            if (!Long.valueOf(1L).equals(obj.get("schema"))) {
                errors.add("EVIDENCE_SCHEMA_INVALID: " + fileName);
            }
            if (!manifest.runId().equals(obj.get("runId"))) {
                errors.add("EVIDENCE_RUN_ID_MISMATCH: " + fileName);
            }
            if (!manifest.korda().equals(obj.get("korda"))) {
                errors.add("EVIDENCE_KORDA_MISMATCH: " + fileName);
            }
            if (obj.containsKey("version") && !manifest.version().equals(obj.get("version"))) {
                errors.add("EVIDENCE_VERSION_MISMATCH: " + fileName);
            }
            if (obj.containsKey("toolsJava") && !manifest.tools().java().equals(obj.get("toolsJava"))) {
                errors.add("EVIDENCE_JAVA_MISMATCH: " + fileName);
            }
            if (obj.containsKey("attemptId") && !attemptId.equals(obj.get("attemptId"))) {
                errors.add("EVIDENCE_ATTEMPT_MISMATCH: " + fileName);
            }
            if (obj.containsKey("manifestSha256") && !manifestSha.equals(obj.get("manifestSha256"))) {
                errors.add("EVIDENCE_MANIFEST_SHA_MISMATCH: " + fileName);
            }
            if (!"PASS".equals(obj.get("status"))) {
                errors.add("EVIDENCE_NOT_PASSED: " + fileName + " status=" + obj.get("status"));
            }
            if (obj.containsKey("skippedCount") && !Long.valueOf(0L).equals(obj.get("skippedCount"))) {
                errors.add("EVIDENCE_HAS_SKIPS: " + fileName);
            }
            if (obj.containsKey("skippedVariants")) {
                Object skipped = obj.get("skippedVariants");
                if (!(skipped instanceof List<?> list) || !list.isEmpty()) {
                    errors.add("EVIDENCE_SKIPPED_VARIANT: " + fileName);
                }
            }
            if ("stressTest".equals(selector)) {
                if (!Boolean.FALSE.equals(obj.get("partialDiagnostic"))) {
                    errors.add("STRESS_PARTIAL_OR_MISSING_FLAG: " + fileName);
                }
            } else if (Boolean.TRUE.equals(obj.get("partialDiagnostic"))) {
                errors.add("PARTIAL_DIAGNOSTIC_FORBIDDEN: " + fileName);
            }
            if ("packageTest".equals(selector)) {
                if (!Long.valueOf(0L).equals(obj.get("mirrorKordaUpstreamForwardedRequests"))) {
                    errors.add("PACKAGE_EXTERNAL_KORDA_FORWARD: " + fileName);
                }
                Object passedTests = obj.get("passedTests");
                Object expectedTests = obj.get("expectedTests");
                if (!(passedTests instanceof Long pt) || !(expectedTests instanceof Long et) || pt <= 0 || pt != et) {
                    errors.add("PACKAGE_TEST_COUNT_MISMATCH: " + fileName);
                }
            }
            digests.put(fileName, DigestSets.sha256Hex(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            errors.add("EVIDENCE_PARSE_FAILED: " + fileName + ": " + safeMsg(ex));
        }
    }

    /**
     * Executes a Git query inside the specified repository directory and returns trimmed stdout.
     *
     * @param repoDir repository root
     * @param gitArgs Git command arguments
     * @return trimmed UTF-8 stdout
     * @throws IOException if Git execution fails
     */
    private static String runGit(Path repoDir, String... gitArgs) throws IOException {
        String[] cmd = new String[gitArgs.length + 3];
        cmd[0] = "git";
        cmd[1] = "-C";
        cmd[2] = repoDir.toString();
        System.arraycopy(gitArgs, 0, cmd, 3, gitArgs.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        try {
            int rc = p.waitFor();
            if (rc != 0) {
                throw new IOException("git " + String.join(" ", gitArgs) + " failed (" + rc + "): " + output);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted running git", ex);
        }
        return output;
    }

    /**
     * Formats an exception message safely for inclusion in verification diagnostics.
     *
     * @param ex caught exception
     * @return concise non-null message
     */
    private static String safeMsg(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
            ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
