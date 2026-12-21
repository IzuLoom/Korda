package lab.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import lab.bootstrap.WorkRoots;

/** Reconciles the results of each reader with the sealed candidate and the reviewed case inventory. */
final class ReaderEvidence {
    private static final Set<String> INTEROP_CONTROLS = Set.of(
        "substituted_endpoint_role", "lost_completion", "repeated_stream_item", "wrong_codec",
        "downgraded_transport", "unchanged_id_on_ordinary_reconnect", "changed_id_on_stateful_replay",
        "missing_case_row", "duplicate_case_row", "surviving_process");
    private static final Set<String> STRESS_CONTROLS = Set.of(
        "reversed_recipient_observation", "omitted_required_cut", "retained_synthetic_lease", "partial_diagnostic_flag");
    private static final Set<String> PROTOCOL_CONTROLS = Set.of(
        "EMPTY_INVENTORY", "MISSING_VECTOR", "DUPLICATE_VECTOR_KEY", "UNEXPECTED_VECTOR", "VECTOR_SHA256_MISMATCH",
        "FRAMING_OFFSET_MISMATCH", "NULL_VS_VOID_COMPLETION_MISMATCH", "STREAM_ITEM_ORDER_MISMATCH",
        "MISSING_READ_MARKED_PASSED", "VECTOR_NOT_PASSED", "CROSS_CODEC_DISAGREEMENT");

    /** Only the final verifier dispatches reader reports. */
    private ReaderEvidence() {}

    /**
     * Validates the required fields of the reader's own report format before counting it as verified.
     * The package reader binds the attempt through its separate receipt.
     *
     * @param selector mandatory reader name
     * @param dir sole attempt directory
     * @param report parsed reader evidence
     * @param manifest sealed candidate
     * @param digest manifest file digest
     * @param matrix independently loaded inventory
     * @throws IOException if a recorded observation cannot be read
     * @throws IllegalArgumentException if evidence is incomplete or inconsistent
     */
    static void verify(String selector, Path dir, Map<String, Object> report, RunManifest manifest,
            String digest, AcceptanceMatrix matrix) throws IOException {
        require(report, "schema", 1L);
        require(report, "runId", manifest.runId());
        require(report, "korda", manifest.korda());
        require(report, "version", manifest.version());
        require(report, "toolsJava", manifest.tools().java());
        require(report, "status", "PASS");
        if (!selector.equals("packageTest") || report.containsKey("attemptId")) {
            require(report, "attemptId", dir.getFileName().toString());
        }
        if (!selector.equals("packageTest") || report.containsKey("manifestSha256")) {
            require(report, "manifestSha256", digest);
        }
        if (!selector.equals("packageTest") || report.containsKey("skippedCount")) {
            require(report, "skippedCount", 0L);
        }
        if (!selector.equals("packageTest") || report.containsKey("skippedVariants")) {
            require(report, "skippedVariants", List.of());
        }
        boolean hasDiagnostics = !selector.equals("packageTest") && !selector.equals("protocolTest");
        if (hasDiagnostics || report.containsKey("selector")) {
            require(report, "selector", selector);
        }
        if (hasDiagnostics || report.containsKey("partialDiagnostic")) {
            require(report, "partialDiagnostic", false);
        }
        if (!selector.equals("stressTest")) {
            require(report, "mirrorKordaUpstreamForwardedRequests", 0L);
        }
        switch (selector) {
            case "stressTest" -> verifyStress(report, manifest, matrix);
            case "protocolTest" -> verifyProtocol(report, dir, manifest);
            case "interopTest", "tsInteropTest" ->
                verifyInterop(report, dir, manifest, matrix, selector.equals("tsInteropTest"));
            case "packageTest" -> verifyPackage(report, manifest);
            default -> throw new IllegalArgumentException("Unexpected reader " + selector);
        }
    }

    /**
     * Requires full load and teardown on both Java hosts, including the separate deterministic probe.
     *
     * @param report stress evidence
     * @param manifest candidate containing the isolated core JAR
     * @param matrix frozen workload parameters
     * @throws IllegalArgumentException if a host, control or measurement is missing or failed
     */
    private static void verifyStress(Map<String, Object> report, RunManifest manifest, AcceptanceMatrix matrix) {
        require(report, "partial", false);
        Map<String, Object> hosts = object(report, "hosts");
        requireProfiles(hosts, "hosts");
        var spec = matrix.stressSpec();
        require(report, "cyclesPerPair", (long) spec.cyclesPerPair());
        require(report, "warmupSeconds", 60L * spec.warmupMinutes());
        require(report, "sustainedSeconds", 60L * spec.sustainedMinutes());
        for (String profile : matrix.differentialProfiles()) {
            var host = object(hosts, profile);
            require(host, "evaluatorPassed", true);
            StressVerdictEvaluator.verifyHostEvidence(profile, host);
        }
        var probe = object(report, "sealedCoreProbe");
        require(probe, "ok", true);
        require(probe, "springPresent", false);
        require(probe, "coreJarSha256", LabWorkspaceSupport.manifestArtifactSha256(manifest, "signalr", ".jar"));
        require(probe, "section1PermitsPeak", 4096L);
        require(probe, "section2ChecksPassed", 11L);
        require(probe, "section5ChecksPassed", 7L);
        requireControls(report, "verifierNegativeControls", STRESS_CONTROLS);
    }

    /**
     * Rehashes both independent JDK probe outputs and requires all live profiles and controls.
     *
     * @param report protocol evidence
     * @param dir protocol reader attempt
     * @param manifest sealed publication and upstream identity
     * @throws IOException if a probe file cannot be read
     * @throws IllegalArgumentException if a probe, profile or control is invalid
     */
    private static void verifyProtocol(Map<String, Object> report, Path dir, RunManifest manifest) throws IOException {
        require(report, "upstream", manifest.upstream());
        require(report, "coreJarSha256", LabWorkspaceSupport.manifestArtifactSha256(manifest, "signalr", ".jar"));
        require(report, "passedTests", 4L);
        require(report, "expectedTests", 4L);
        require(report, "rawLiveComparisons", Map.of("mvc", "PASS", "boot", "PASS"));
        require(report, "codecCrossCheckedVectors", 32L);
        require(report, "srP12LiveMutationsVerified", (long) PROTOCOL_CONTROLS.size());
        requireControls(report, "srP12LiveMutations", PROTOCOL_CONTROLS);
        require(report, "srP12RawMutationsVerified", 9L);
        Path first = dir.resolve("probe/out-default.tsv");
        Path second = dir.resolve("probe/out-unsafe-deny.tsv");
        WorkRoots.rejectSymlinkComponents(first);
        WorkRoots.rejectSymlinkComponents(second);
        String hash = DigestSets.sha256Hex(first);
        require(report, "probeDefaultSha256", hash);
        require(report, "probeUnsafeDenySha256", hash);
        if (Files.size(first) == 0 || !hash.equals(DigestSets.sha256Hex(second))) {
            throw new IllegalArgumentException("Empty or inconsistent protocol probe outputs");
        }
    }

    /**
     * Reopens the official client's three transcripts and checks their independent summaries against
     * the expected identities and steps. The driver invocation UUID is distinct from the reader UUID.
     *
     * @param report differential evidence
     * @param dir reader attempt directory
     * @param manifest sealed run
     * @param matrix reviewed steps and client versions
     * @param typescript whether to use the Node driver inventory
     * @throws IOException if a transcript or summary cannot be read
     * @throws IllegalArgumentException if an observation cannot be attributed to its driver
     */
    private static void verifyInterop(Map<String, Object> report, Path dir, RunManifest manifest,
            AcceptanceMatrix matrix, boolean typescript) throws IOException {
        var spec = typescript ? matrix.typescriptSpec() : matrix.dotnetSpec();
        var expected = typescript ? matrix.expectedTypescriptSteps() : matrix.expectedDotnetSteps();
        require(report, "seed", Long.toString(manifest.seed()));
        require(report, "coreJarSha256", LabWorkspaceSupport.manifestArtifactSha256(manifest, "signalr", ".jar"));
        require(report, "springJarSha256", LabWorkspaceSupport.manifestArtifactSha256(manifest, "signalr-spring", ".jar"));
        require(report, "expectedStepCount", (long) expected.size());
        requireControls(report, "mutationsVerified", INTEROP_CONTROLS);
        var profiles = object(report, "profiles");
        requireProfiles(profiles, "profiles");
        Set<String> attempts = new HashSet<>();
        for (String profile : List.of(matrix.referenceProfile(), "mvc", "boot")) {
            Path logs = dir.resolve("logs").resolve((typescript ? "ts-" : "dotnet-") + profile);
            Path file = logs.resolve("observations.jsonl");
            Path summaryPath = logs.resolve("stderr.log");
            WorkRoots.rejectSymlinkComponents(summaryPath);
            var summary = JsonStrict.parseObject(Files.readString(summaryPath).strip());
            require(summary, "profile", profile);
            require(summary, "runId", manifest.runId());
            require(summary, "seed", manifest.seed());
            require(summary, "passedCases", (long) spec.totalCases());
            require(summary, "totalCases", (long) spec.totalCases());
            require(summary, "failedCases", 0L);
            require(summary, "failures", List.of());
            require(summary, "baselinePassed", (long) spec.baselineCases());
            require(summary, "negativeControlsPassed", (long) spec.negativeControls());
            if (!(summary.get("attempt") instanceof String id) || !attempts.add(id)) {
                throw new IllegalArgumentException("Missing or repeated driver attempt for " + profile);
            }
            var rows = ObservationEvent.readDriverStream(file, manifest.runId(), id, profile, spec.role());
            AcceptanceMatrix.requireExactSetEquality(profile, expected, rows.stream().map(ObservationEvent::stepKey).toList());
            for (ObservationEvent row : rows) {
                if (!"pass".equals(row.outcome())) {
                    throw new IllegalArgumentException("Unsuccessful " + profile + " observation " + row.stepKey());
                }
            }
            String hash = DigestSets.sha256Hex(file);
            require(summary, "observationSha256", hash);
            require(summary, "observationCount", (long) expected.size());
            if (profile.equals(matrix.referenceProfile())) {
                require(report, "referenceObservationSha256", hash);
                require(report, "referenceObservationCount", (long) expected.size());
            } else {
                var host = object(profiles, profile);
                require(host, "observationSha256", hash);
                require(host, "observationCount", (long) expected.size());
                require(host, "baselinePassed", (long) spec.baselineCases());
                require(host, "negativeControlsPassed", (long) spec.negativeControls());
                require(host, "comparatorPassed", true);
                if (!(host.get("stopElapsedMs") instanceof Long ms) || ms < 0 || ms > DifferentialComparator.MAX_STOP_ELAPSED_MS) {
                    throw new IllegalArgumentException("Missing or late stop for " + profile);
                }
            }
        }
    }

    /**
     * Matches the package reader's publication and consumer records to the sealed run.
     *
     * @param report package evidence
     * @param manifest staged publication inventory
     * @throws IllegalArgumentException if publication, consumer or tamper records disagree
     */
    private static void verifyPackage(Map<String, Object> report, RunManifest manifest) {
        require(report, "passedTests", 5L);
        require(report, "expectedTests", 5L);
        var stage = object(report, "stageVerification");
        require(stage, "totalStagedFiles", (long) manifest.files().size());
        var hashes = object(stage, "digests");
        for (String module : List.of("signalr", "signalr-spring")) {
            for (String suffix : List.of(".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module")) {
                require(hashes, module + suffix, LabWorkspaceSupport.manifestArtifactSha256(manifest, module, suffix));
            }
        }
        var controls = object(report, "tamperControls");
        require(controls, "allRejected", true);
        require(controls, "controlsExecuted", 8L);
        require(controls, "kordaForwardedUpstream", 0L);
        for (String consumer : List.of("core-gradle", "adapter-gradle", "core-maven", "adapter-maven")) {
            if (!(report.get(consumer + "Cold") instanceof List<?> tests) || tests.isEmpty()
                    || new HashSet<>(tests).size() != tests.size()) {
                throw new IllegalArgumentException("Missing or duplicated tests for " + consumer);
            }
            require(report, consumer + "Offline", tests);
        }
        for (String consumer : List.of("mavenConsumers", "gradleConsumers", "kotlinConsumer")) {
            require(object(report, consumer), "offlineMirrorDelta", 0L);
        }
        require(object(report, "kotlinConsumer"), "negativeTypeMismatchRejected", true);
    }

    /**
     * Compares a reader field to its required value without accepting null or coercing types.
     *
     * @param fields evidence object
     * @param key required field
     * @param expected non-null value
     * @throws IllegalArgumentException if the field is absent or differs
     */
    private static void require(Map<String, Object> fields, String key, Object expected) {
        if (!expected.equals(fields.get(key))) {
            throw new IllegalArgumentException("Missing or inconsistent " + key);
        }
    }

    /**
     * Looks up a nested object in a parsed JSON document whose keys are strings by construction.
     *
     * @param fields parent object
     * @param key required child
     * @return the child object
     * @throws IllegalArgumentException if the child is absent or has the wrong type
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> fields, String key) {
        if (!(fields.get(key) instanceof Map<?, ?> child)) {
            throw new IllegalArgumentException("Missing or invalid " + key);
        }
        return (Map<String, Object>) child;
    }

    /**
     * Checks the exact pair of required Java hosts.
     *
     * @param hosts reports keyed by profile
     * @param key field holding the reports
     * @throws IllegalArgumentException if a profile was omitted or added
     */
    private static void requireProfiles(Map<String, Object> hosts, String key) {
        if (!hosts.keySet().equals(Set.copyOf(AcceptanceMatrix.DIFFERENTIAL_PROFILES))) {
            throw new IllegalArgumentException("Incomplete " + key);
        }
    }

    /**
     * Checks the distinct identities of successful mutation controls, independent of execution order.
     *
     * @param report reader summary
     * @param key name of the control list
     * @param expected immutable set of required control names
     * @throws IllegalArgumentException if a control is missing, extra or duplicated
     */
    private static void requireControls(Map<String, Object> report, String key, Set<String> expected) {
        if (!(report.get(key) instanceof List<?> controls) || controls.size() != expected.size()
                || !new HashSet<>(controls).equals(expected)) {
            throw new IllegalArgumentException("Incomplete or duplicate " + key);
        }
    }
}
