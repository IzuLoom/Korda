package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import lab.runner.AcceptanceMatrix;
import lab.runner.DifferentialComparator;
import lab.runner.LabWorkspaceSupport;
import lab.runner.ObservationEvent;
import lab.runner.StressRelayCluster;
import lab.runner.StressVerdictEvaluator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Full SR-C06 stress, deterministic capacity/pressure, sustained 65-minute workload, teardown, and verifier
 * negative-control qualification suite executed by {@code :signalr-lab:stressTest -PsrRun=<run.json>}.
 * Setting {@code SR_STRESS_DIAGNOSTIC_SECONDS} activates a fast partial diagnostic run that records
 * {@code "partial": true} and strictly refuses to emit {@code receipt.json}.
 */
@Tag("stressTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class StressQualificationSuiteTest {
    /** Total mandatory tests that must succeed before emitting a PASS receipt. */
    private static final int EXPECTED_TESTS = 3;
    /** Number of isolated loopback relay slots per Java host (5 pairs x 4 connections). */
    private static final int RELAY_SLOT_COUNT = 20;
    /** Passed test counter managed by {@link #OUTCOME_WATCHER}. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    /** Failure latch suppressing PASS receipt emission on any failure or abort. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();

    /** Verified attempt context. */
    private static LabWorkspaceSupport.AttemptContext ctx;
    /** Isolated tool environment. */
    private static Map<String, String> toolEnv;
    /** Run-private loopback Maven Central mirror denying Korda artifacts. */
    private static LabWorkspaceSupport.MirrorServer mirror;
    /** Compiled {@code lab.raw} classes directory. */
    private static Path rawClassesDir;
    /** Prepared disposable .NET stress driver directory. */
    private static Path dotnetStressDir;
    /** Built standalone MVC host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtMvc;
    /** Built standalone Boot host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtBoot;
    /** Expected sealed {@code signalr} JAR SHA-256. */
    private static String expectedCoreSha;
    /** Expected sealed {@code signalr-spring} JAR SHA-256. */
    private static String expectedSpringSha;
    /** Whether {@code SR_STRESS_DIAGNOSTIC_SECONDS} enabled partial diagnostic mode. */
    private static boolean partialDiagnostic;
    /** Lifecycle cycles per transport-encoding pair (100 in full mode). */
    private static int cyclesPerPair;
    /** Warmup duration in seconds (300 in full mode). */
    private static int warmupSeconds;
    /** Sustained workload duration in seconds (3,600 in full mode). */
    private static int sustainedSeconds;
    /** Verified sealed-core probe summary map. */
    private static Map<String, Object> probeSummary;
    /** Per-host sustained workload summaries keyed by profile. */
    private static final Map<String, Map<String, Object>> HOST_SUMMARIES = new LinkedHashMap<>();

    /** JUnit test watcher enforcing fail-closed PASS receipt counting. */
    @RegisterExtension
    static final TestWatcher OUTCOME_WATCHER = new TestWatcher() {
        /**
         * Increments passed count on test success.
         *
         * @param context JUnit extension context
         */
        @Override
        public void testSuccessful(ExtensionContext context) {
            PASSED_COUNT.incrementAndGet();
        }

        /**
         * Latches failure so no PASS receipt is emitted.
         *
         * @param context JUnit extension context
         * @param cause failure cause
         */
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }

        /**
         * Latches failure on test abort.
         *
         * @param context JUnit extension context
         * @param cause abort cause
         */
        @Override
        public void testAborted(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }
    };

    /** Creates the tagged SR-C06 stress qualification suite. */
    public StressQualificationSuiteTest() {}

    /**
     * Loads the sealed manifest, configures full vs diagnostic mode, builds standalone MVC/Boot hosts,
     * compiles {@code lab.raw}, and prepares the locked disposable .NET stress driver.
     *
     * @throws Exception if setup or cold builds fail
     */
    @BeforeAll
    static void setUp() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        HOST_SUMMARIES.clear();

        ctx = LabWorkspaceSupport.openAttempt("stressTest");
        toolEnv = LabWorkspaceSupport.isolatedToolEnv(ctx.attemptDir());
        expectedCoreSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr", ".jar");
        expectedSpringSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr-spring", ".jar");

        String diagEnv = System.getenv("SR_STRESS_DIAGNOSTIC_SECONDS");
        if (diagEnv != null && !diagEnv.isBlank()) {
            int diagSec = Integer.parseInt(diagEnv.trim());
            if (diagSec < 10) {
                throw new IllegalArgumentException("SR_STRESS_DIAGNOSTIC_SECONDS must be >= 10: " + diagSec);
            }
            partialDiagnostic = true;
            cyclesPerPair = 2;
            warmupSeconds = Math.max(10, diagSec / 3);
            sustainedSeconds = diagSec;
        } else {
            partialDiagnostic = false;
            cyclesPerPair = StressVerdictEvaluator.MIN_CYCLES_PER_PAIR;
            warmupSeconds = (int) (StressVerdictEvaluator.MIN_WARMUP_MINUTES * 60L);
            sustainedSeconds = (int) (StressVerdictEvaluator.MIN_SUSTAINED_MINUTES * 60L);
        }

        mirror = LabWorkspaceSupport.startCentralMirror(ctx.attemptDir().resolve("mirror-cache"));
        rawClassesDir = LabWorkspaceSupport.compileRawPeer(ctx.kordaRoot(), ctx.attemptDir());
        dotnetStressDir = prepareStressDotnetWorkspace(ctx.kordaRoot(), ctx.attemptDir(), toolEnv);

        builtMvc = LabWorkspaceSupport.buildSpringHostCold(
                ctx.kordaRoot(), ctx.manifest(), ctx.runDir(), ctx.attemptDir(), mirror.baseUri(), "mvc");
        builtBoot = LabWorkspaceSupport.buildSpringHostCold(
                ctx.kordaRoot(), ctx.manifest(), ctx.runDir(), ctx.attemptDir(), mirror.baseUri(), "boot");

        assertEquals(0, mirror.kordaUpstreamForwardedCount(), "Zero Korda requests may reach upstream Central");
        assertEquals(0, mirror.kordaDeniedCount(), "Standalone host builds must not hit mirror for Korda artifacts");
        assertEquals(expectedCoreSha, builtMvc.coreSha256());
        assertEquals(expectedSpringSha, builtMvc.springSha256());
        assertEquals(expectedCoreSha, builtBoot.coreSha256());
        assertEquals(expectedSpringSha, builtBoot.springSha256());
        RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
    }

    /**
     * Closes the mirror, re-verifies {@code run.json}, and emits schema-1 {@code receipt.json} strictly on a
     * full, non-partial, zero-failure run.
     *
     * @throws IOException if manifest re-verification or receipt writing fails
     */
    @AfterAll
    static void tearDownAndEmitReceipt() throws IOException {
        try {
            if (mirror != null) {
                mirror.close();
            }
        } finally {
            if (ctx != null) {
                RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
            }
        }
        if (!partialDiagnostic && !ANY_FAILURE.get() && PASSED_COUNT.get() == EXPECTED_TESTS) {
            LabWorkspaceSupport.writeSchema1Receipt(ctx);
        }
    }

    /**
     * Part 1 (SR-C06 §1, §2, §5): Compiles and runs {@code SealedCoreStressProbe} against ONLY the sealed
     * {@code signalr-<version>.jar}, {@code jackson-core:3.1.8}, and {@code msgpack-core:0.9.12}.
     *
     * @throws Exception if compilation, provenance check, or any deterministic stress invariant fails
     */
    @Test
    @Order(1)
    void sealedCoreDeterministicStressProbe() throws Exception {
        Path probeDir = ctx.attemptDir().resolve("stress-probe");
        Path srcDir = probeDir.resolve("src");
        Path classesDir = probeDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(classesDir);

        Path template = ctx.kordaRoot().resolve("tests/signalr/src/testFixtures/resources/lab/accept/SealedCoreStressProbe.java.txt");
        Path srcFile = srcDir.resolve("SealedCoreStressProbe.java");
        Files.copy(template, srcFile, StandardCopyOption.REPLACE_EXISTING);

        Path coreJar = ctx.runDir().resolve("repo/io/github/izuloom/korda/signalr")
                .resolve(ctx.manifest().version())
                .resolve("signalr-" + ctx.manifest().version() + ".jar");
        Path jacksonJar = findSingleJar(builtMvc.gradleHome(), "jackson-core-3.1.8.jar");
        Path msgpackJar = findSingleJar(builtMvc.gradleHome(), "msgpack-core-0.9.12.jar");
        String cp = coreJar + ":" + jacksonJar + ":" + msgpackJar;

        String javacBin = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        LabWorkspaceSupport.runCommandChecked(
                List.of(javacBin, "--release", "27", "-parameters", "-Xlint:all", "-Werror",
                        "-encoding", "UTF-8", "-proc:none", "-cp", cp, "-d", classesDir.toString(), srcFile.toString()),
                probeDir, toolEnv, probeDir.resolve("logs/compile"), Duration.ofMinutes(2));

        LabWorkspaceSupport.CommandResult run = LabWorkspaceSupport.runCommandChecked(
                List.of(javaBin, "-cp", classesDir + ":" + cp, "SealedCoreStressProbe", expectedCoreSha),
                probeDir, toolEnv, probeDir.resolve("logs/run"), Duration.ofMinutes(3));

        probeSummary = JsonStrict.parseObject(run.stdout().trim());
        assertEquals(Boolean.TRUE, probeSummary.get("ok"));
        assertEquals(expectedCoreSha, probeSummary.get("coreJarSha256"));
        assertEquals(Boolean.FALSE, probeSummary.get("springPresent"));
        assertEquals(4096L, probeSummary.get("section1PermitsPeak"));
        assertEquals(11L, probeSummary.get("section2ChecksPassed"));
        assertEquals(7L, probeSummary.get("section5ChecksPassed"));
    }

    /**
     * Part 2 (SR-C06 §3, §4, §5): Runs 20-relay sustained workload across {@code mvc} and {@code boot} in
     * separate OS processes with lifecycle cycles, warmup, sustained 1-Hz mixed ops, per-minute WS cuts and
     * HTTP stalls, 10-second telemetry + JVM heap sampling, clean teardown, and secret-redaction checks.
     *
     * @throws Exception if any host, relay cluster, driver, telemetry, or teardown assertion fails
     */
    @Test
    @Order(2)
    void sustainedWorkloadOnMvcAndBoot() throws Exception {
        int limit = LabWorkspaceSupport.currentLivePairLimit();
        if (limit >= 2) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CompletableFuture<Map<String, Object>> fMvc = CompletableFuture.supplyAsync(
                        () -> runHostStressUnchecked(builtMvc), pool);
                CompletableFuture<Map<String, Object>> fBoot = CompletableFuture.supplyAsync(
                        () -> runHostStressUnchecked(builtBoot), pool);
                Map<String, Object> mvcSummary = fMvc.join();
                Map<String, Object> bootSummary = fBoot.join();
                synchronized (HOST_SUMMARIES) {
                    HOST_SUMMARIES.put("mvc", mvcSummary);
                    HOST_SUMMARIES.put("boot", bootSummary);
                }
            } finally {
                pool.shutdownNow();
            }
        } else {
            for (LabWorkspaceSupport.BuiltHostInfo built : List.of(builtMvc, builtBoot)) {
                HOST_SUMMARIES.put(built.profile(), runHostStress(built));
            }
        }
    }

    /**
     * Part 3 (SR-C06 §5): Verifies all 4 {@link StressVerdictEvaluator} negative controls fail closed,
     * writes {@code stress-evidence.json}, and refuses to pass when {@code partialDiagnostic} is true.
     *
     * @throws Exception if any negative control misses its defect, evidence writing fails, or run is partial
     */
    @Test
    @Order(3)
    void verifierNegativeControlsAndEvidence() throws Exception {
        StressVerdictEvaluator.StressReport baseline = syntheticPassingReport("mvc");
        assertTrue(StressVerdictEvaluator.evaluate(baseline).passed(), "Baseline synthetic report must pass");

        // 1. Reversed recipient observation
        StressVerdictEvaluator.StressReport reversed = new StressVerdictEvaluator.StressReport(
                baseline.hostProfile(), baseline.partialDiagnostic(), baseline.connectionsPerHost(),
                baseline.lifecycleCyclesByPair(), baseline.warmupMinutes(), baseline.sustainedMinutes(),
                baseline.windows(), baseline.wsFrameBoundaryCuts(), baseline.wsCutHoldMs(),
                baseline.wsSameLogicalIdPreserved(), baseline.httpWriterStalls(), baseline.httpStallMs(),
                baseline.missedSchedules(), baseline.unexpectedReconnects(), baseline.timeouts(),
                List.of(new StressVerdictEvaluator.RecipientObservation("p1", List.of("a", "b"), List.of("b", "a"))),
                baseline.latenciesByPair(), baseline.activeConnectionsAfterTeardown(),
                baseline.retainedResourceLeases(), baseline.survivingProcesses(),
                baseline.shutdownElapsedMs(), baseline.exitCode(), baseline.borrowedExecutorAcceptsSentinel());
        assertEquals(StressVerdictEvaluator.DefectCode.REVERSED_RECIPIENT_OBSERVATION,
                StressVerdictEvaluator.evaluate(reversed).defectCode());

        // 2. Omitted required cut
        StressVerdictEvaluator.StressReport omittedCut = new StressVerdictEvaluator.StressReport(
                baseline.hostProfile(), baseline.partialDiagnostic(), baseline.connectionsPerHost(),
                baseline.lifecycleCyclesByPair(), baseline.warmupMinutes(), baseline.sustainedMinutes(),
                baseline.windows(), 59, baseline.wsCutHoldMs(),
                baseline.wsSameLogicalIdPreserved(), baseline.httpWriterStalls(), baseline.httpStallMs(),
                baseline.missedSchedules(), baseline.unexpectedReconnects(), baseline.timeouts(),
                baseline.recipientObservations(), baseline.latenciesByPair(),
                baseline.activeConnectionsAfterTeardown(), baseline.retainedResourceLeases(),
                baseline.survivingProcesses(), baseline.shutdownElapsedMs(), baseline.exitCode(),
                baseline.borrowedExecutorAcceptsSentinel());
        assertEquals(StressVerdictEvaluator.DefectCode.OMITTED_REQUIRED_FAULT_INJECTION,
                StressVerdictEvaluator.evaluate(omittedCut).defectCode());

        // 3. Retained synthetic lease
        StressVerdictEvaluator.StressReport retainedLease = new StressVerdictEvaluator.StressReport(
                baseline.hostProfile(), baseline.partialDiagnostic(), baseline.connectionsPerHost(),
                baseline.lifecycleCyclesByPair(), baseline.warmupMinutes(), baseline.sustainedMinutes(),
                baseline.windows(), baseline.wsFrameBoundaryCuts(), baseline.wsCutHoldMs(),
                baseline.wsSameLogicalIdPreserved(), baseline.httpWriterStalls(), baseline.httpStallMs(),
                baseline.missedSchedules(), baseline.unexpectedReconnects(), baseline.timeouts(),
                baseline.recipientObservations(), baseline.latenciesByPair(),
                baseline.activeConnectionsAfterTeardown(), 1L,
                baseline.survivingProcesses(), baseline.shutdownElapsedMs(), baseline.exitCode(),
                baseline.borrowedExecutorAcceptsSentinel());
        assertEquals(StressVerdictEvaluator.DefectCode.RETAINED_RESOURCE_LEASE,
                StressVerdictEvaluator.evaluate(retainedLease).defectCode());

        // 4. Partial diagnostic flag
        StressVerdictEvaluator.StressReport partialReport = new StressVerdictEvaluator.StressReport(
                baseline.hostProfile(), true, baseline.connectionsPerHost(),
                baseline.lifecycleCyclesByPair(), baseline.warmupMinutes(), baseline.sustainedMinutes(),
                baseline.windows(), baseline.wsFrameBoundaryCuts(), baseline.wsCutHoldMs(),
                baseline.wsSameLogicalIdPreserved(), baseline.httpWriterStalls(), baseline.httpStallMs(),
                baseline.missedSchedules(), baseline.unexpectedReconnects(), baseline.timeouts(),
                baseline.recipientObservations(), baseline.latenciesByPair(),
                baseline.activeConnectionsAfterTeardown(), baseline.retainedResourceLeases(),
                baseline.survivingProcesses(), baseline.shutdownElapsedMs(), baseline.exitCode(),
                baseline.borrowedExecutorAcceptsSentinel());
        assertEquals(StressVerdictEvaluator.DefectCode.PARTIAL_DIAGNOSTIC_WORKLOAD,
                StressVerdictEvaluator.evaluate(partialReport).defectCode());

        RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schema", 1L);
        evidence.put("selector", ctx.selector());
        evidence.put("runId", ctx.manifest().runId());
        evidence.put("attemptId", ctx.attemptId());
        evidence.put("korda", ctx.manifest().korda());
        evidence.put("version", ctx.manifest().version());
        evidence.put("toolsJava", ctx.manifest().tools().java());
        evidence.put("manifestSha256", ctx.manifestSha256());
        evidence.put("status", partialDiagnostic ? "PARTIAL_DIAGNOSTIC" : "PASS");
        evidence.put("partial", partialDiagnostic);
        evidence.put("partialDiagnostic", partialDiagnostic);
        evidence.put("skippedCount", 0L);
        evidence.put("skippedVariants", List.of());
        evidence.put("cyclesPerPair", (long) cyclesPerPair);
        evidence.put("warmupSeconds", (long) warmupSeconds);
        evidence.put("sustainedSeconds", (long) sustainedSeconds);
        evidence.put("sealedCoreProbe", probeSummary);
        evidence.put("hosts", HOST_SUMMARIES);
        evidence.put("verifierNegativeControls", List.of(
                "reversed_recipient_observation",
                "omitted_required_cut",
                "retained_synthetic_lease",
                "partial_diagnostic_flag"));
        LabWorkspaceSupport.writeEvidenceJson(ctx.attemptDir(), "stress", evidence);

        if (partialDiagnostic) {
            throw new IllegalStateException(
                    "Diagnostic stress run completed with partial=true; refusing to emit receipt.json");
        }
    }

    /**
     * Wraps {@link #runHostStress(LabWorkspaceSupport.BuiltHostInfo)} for concurrent executor execution.
     *
     * @param built standalone host descriptor
     * @return host stress summary map
     */
    private static Map<String, Object> runHostStressUnchecked(LabWorkspaceSupport.BuiltHostInfo built) {
        try {
            return runHostStress(built);
        } catch (Exception ex) {
            throw new IllegalStateException("Stress workload failed on " + built.profile(), ex);
        }
    }

    /**
     * Runs the 20-relay sustained workload, 10-second {@code jcmd} heap sampling, and clean teardown for one host.
     *
     * @param built standalone host descriptor
     * @return summarized host stress metrics
     * @throws Exception if launch, relay cluster, driver execution, assertions, or teardown fail
     */
    private static Map<String, Object> runHostStress(LabWorkspaceSupport.BuiltHostInfo built) throws Exception {
        String profile = built.profile();
        Path hostWorkDir = ctx.attemptDir().resolve("stress-" + profile);
        Files.createDirectories(hostWorkDir);
        try (LabWorkspaceSupport.ManagedHost host = LabWorkspaceSupport.ManagedHost.startJavaHost(
                     ctx.manifest(), built, ctx.attemptDir(), built.securedClasspath(),
                     List.of("--security-enabled"), null, "stress-" + profile);
             StressRelayCluster relays = StressRelayCluster.start(
                     rawClassesDir, URI.create(host.baseUrl()), hostWorkDir.resolve("relays"),
                     RELAY_SLOT_COUNT, toolEnv)) {

            Path slotsFile = hostWorkDir.resolve("slots.json");
            Path outputJson = hostWorkDir.resolve("stress-summary.json");
            Path telemetryJsonl = hostWorkDir.resolve("telemetry.jsonl");
            relays.writeSlotConfig(slotsFile);

            Path dll = dotnetStressDir.resolve("Driver/bin/Debug/net11.0/Korda.SignalR.Driver.dll");
            List<String> cmd = new ArrayList<>(List.of(
                    "dotnet", dll.toString(),
                    "--slots-file", slotsFile.toString(),
                    "--control-url", host.baseUrl(),
                    "--control-token-file", host.controlTokenFile().toString(),
                    "--profile", profile,
                    "--host-pid", Long.toString(host.pid()),
                    "--jcmd", Path.of(System.getProperty("java.home"), "bin", "jcmd").toString(),
                    "--cycles-per-pair", Integer.toString(cyclesPerPair),
                    "--warmup-seconds", Integer.toString(warmupSeconds),
                    "--sustained-seconds", Integer.toString(sustainedSeconds),
                    "--output", outputJson.toString(),
                    "--telemetry-output", telemetryJsonl.toString()));
            if (partialDiagnostic) {
                cmd.add("--partial");
            }
            Duration timeout = Duration.ofSeconds(warmupSeconds + sustainedSeconds + 900L);
            LabWorkspaceSupport.CommandResult res = LabWorkspaceSupport.runCommandRaw(
                    cmd, dotnetStressDir, toolEnv, hostWorkDir.resolve("logs"), timeout);

            assertEquals(0, res.exitCode(), () -> profile + " stress driver failed:\n" + res.stderr());
            ObservationEvent.rejectUnredactedSecrets("stress-" + profile + "-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("stress-" + profile + "-stderr", res.stderr());
            Map<String, Object> driverSummary = JsonStrict.parseObject(Files.readString(outputJson, StandardCharsets.UTF_8));
            assertEquals(0L, driverSummary.get("totalOpsFailed"), () -> "Failed ops on " + profile + ": " + driverSummary);
            assertEquals(0L, driverSummary.get("missedSchedules"), () -> "Missed schedule on " + profile + ": "
                    + driverSummary.get("failureSamples"));
            assertEquals(0L, driverSummary.get("unexpectedReconnects"), "Unexpected reconnects on " + profile);
            assertEquals(0L, driverSummary.get("groupMissing"), "Missing group receipts on " + profile);
            assertEquals(0L, driverSummary.get("groupDuplicates"), "Duplicate group receipts on " + profile);
            assertEquals(0L, driverSummary.get("groupCrossLeaks"), "Cross-group leaks on " + profile);
            assertEquals(0L, driverSummary.get("extraWsHandshakes"), "Extra WS handshakes on " + profile);
            assertEquals(0L, driverSummary.get("wsLogicalIdMismatches"), "WS logical ID mismatches on " + profile);
            assertEquals(driverSummary.get("expectedWsCuts"), driverSummary.get("verifiedWsCuts"),
                    "Missed WS cuts on " + profile);
            assertEquals(driverSummary.get("expectedHttpStalls"), driverSummary.get("verifiedHttpStalls"),
                    "Missed HTTP stalls on " + profile);
            assertEquals(0L, driverSummary.get("finalActiveConnections"), "Residual connections on " + profile);
            assertEquals(Boolean.valueOf(partialDiagnostic), driverSummary.get("partial"));

            relays.shutdownAllAndVerifyExit();
            long stopMs = host.shutdownGracefullyAndVerifyExit();
            assertTrue(stopMs <= DifferentialComparator.MAX_STOP_ELAPSED_MS,
                    profile + " host shutdown exceeded 10 s: " + stopMs);
            assertFalse(host.isAlive(), profile + " host survived shutdown");
            ObservationEvent.rejectUnredactedSecrets("stress-" + profile + "-host-stderr", host.readStderr());

            List<Map<String, Object>> samples = Files.readAllLines(telemetryJsonl, StandardCharsets.UTF_8)
                    .stream().map(JsonStrict::parseObject).toList();
            Map<String, Object> merged = new LinkedHashMap<>(driverSummary);
            merged.put("stopElapsedMs", stopMs);
            merged.put("maxHeapBytes", samples.stream().mapToLong(s -> (Long) s.get("heapBytes")).max().orElseThrow());
            merged.put("finalHeapBytes", samples.getLast().get("heapBytes"));
            merged.put("windowResources", aggregateWindowResources(samples, partialDiagnostic));

            if (!partialDiagnostic) {
                StressVerdictEvaluator.verifyHostEvidence(profile, merged);
                merged.put("evaluatorPassed", true);
            } else {
                merged.put("evaluatorPassed", false);
            }
            return merged;
        }
    }

    /**
     * Summarizes measured process and callback counters in their original ten-second intervals.
     * A full run must contain exactly one sample per interval, including JVM heap observations.
     *
     * @param samples chronological measurements read from the driver's telemetry stream
     * @param partial whether the run has shortened phases for diagnostics
     * @return the sustained windows, without substituting data from adjacent windows
     * @throws IllegalArgumentException if measurements are missing or out of sequence
     */
    static Map<String, Map<String, Object>> aggregateWindowResources(
            List<Map<String, Object>> samples, boolean partial) {
        if (!partial && samples.size() != 390) {
            throw new IllegalArgumentException("Expected 390 telemetry samples, got " + samples.size());
        }
        Map<String, Map<String, Object>> windows = new LinkedHashMap<>();
        for (int i = 0; i < samples.size(); i++) {
            Map<String, Object> sample = samples.get(i);
            String win = (String) sample.get("window");
            if (!partial) {
                double elapsed = ((Number) sample.get("elapsedSeconds")).doubleValue();
                String expected = i < 30 ? "W0" : "W" + (1 + (i - 30) / 60);
                if (!expected.equals(win) || !(i < 30 ? "warmup" : "sustained").equals(sample.get("phase"))
                        || !(elapsed >= i * 10 && elapsed < (i + 1) * 10)) {
                    throw new IllegalArgumentException("Misplaced telemetry sample " + i + " in " + win);
                }
            }
            for (String key : List.of("procFdCount", "procThreads", "procVmRssBytes", "procCpuTicks", "heapBytes")) {
                if (!(sample.get(key) instanceof Long n) || n <= 0) {
                    throw new IllegalArgumentException("Invalid " + key + " at sample " + i);
                }
            }
            if (!"sustained".equals(sample.get("phase"))) {
                continue;
            }
            if (!partial && !Long.valueOf(RELAY_SLOT_COUNT).equals(sample.get("activeConnections"))) {
                throw new IllegalArgumentException("Unexpected active connections at sample " + i);
            }
            Map<String, Object> agg = windows.computeIfAbsent(win, _ -> new LinkedHashMap<>());
            agg.put("telemetrySamples", (Long) agg.getOrDefault("telemetrySamples", 0L) + 1L);
            agg.put("heapSamples", agg.get("telemetrySamples"));
            peak(agg, "maxQueue", sample, "inFlightPeak");
            peak(agg, "maxPendingGroupBytes", sample, "pendingGroupBytesPeak");
            peak(agg, "maxOutstandingDeliveries", sample, "outstandingGroupDeliveries");
            peak(agg, "maxFds", sample, "procFdCount");
            peak(agg, "maxThreads", sample, "procThreads");
            peak(agg, "maxHeapBytes", sample, "heapBytes");
            agg.put("lastHeapBytes", sample.get("heapBytes"));
            agg.put("lastRss", sample.get("procVmRssBytes"));
            agg.put("lastCpuTicks", sample.get("procCpuTicks"));
        }
        return windows;
    }

    /**
     * Updates a window high-water mark using a nonnegative observed counter.
     *
     * @param aggregate mutable window summary owned by the caller
     * @param key summary field
     * @param sample driver observation
     * @param field counter field name
     * @throws IllegalArgumentException when an observation is absent or invalid
     */
    private static void peak(Map<String, Object> aggregate, String key, Map<String, Object> sample, String field) {
        if (!(sample.get(field) instanceof Long value) || value < 0L) {
            throw new IllegalArgumentException("Invalid stress observation " + field);
        }
        aggregate.put(key, Math.max((Long) aggregate.getOrDefault(key, 0L), value));
    }

    /**
     * Prepares the locked disposable {@code dotnet-stress} project by copying {@code global.json},
     * {@code NuGet.Config}, {@code Codec/}, {@code Driver/{Driver.csproj,packages.lock.json}}, and replacing
     * {@code Driver/Program.cs} with {@code StressDriverProgram.cs.txt}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param attemptDir attempt directory
     * @param env isolated tool environment
     * @return disposable {@code dotnet-stress} directory
     * @throws IOException if copying or building fails
     */
    private static Path prepareStressDotnetWorkspace(
            Path kordaRoot, Path attemptDir, Map<String, String> env) throws IOException {
        Path src = kordaRoot.resolve("tests/signalr/dotnet");
        Path dst = attemptDir.resolve("dotnet-stress");
        Path dstDriver = dst.resolve("Driver");
        Files.createDirectories(dstDriver);
        Files.copy(src.resolve("global.json"), dst.resolve("global.json"), StandardCopyOption.REPLACE_EXISTING);
        if (Files.isRegularFile(src.resolve("NuGet.Config"))) {
            Files.copy(src.resolve("NuGet.Config"), dst.resolve("NuGet.Config"), StandardCopyOption.REPLACE_EXISTING);
        }
        LabWorkspaceSupport.copyDirectoryFiltered(src.resolve("Codec"), dst.resolve("Codec"));
        Files.copy(src.resolve("Driver/Driver.csproj"), dstDriver.resolve("Driver.csproj"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.copy(src.resolve("Driver/packages.lock.json"), dstDriver.resolve("packages.lock.json"),
                StandardCopyOption.REPLACE_EXISTING);
        Path stressTemplate = kordaRoot.resolve("tests/signalr/src/testFixtures/resources/lab/accept/StressDriverProgram.cs.txt");
        Files.copy(stressTemplate, dstDriver.resolve("Program.cs"), StandardCopyOption.REPLACE_EXISTING);

        LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "restore", "Driver/Driver.csproj", "--locked-mode"),
                dst, env, attemptDir.resolve("logs/dotnet-stress-restore"), Duration.ofMinutes(3));
        LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "build", "Driver/Driver.csproj", "--no-restore"),
                dst, env, attemptDir.resolve("logs/dotnet-stress-build"), Duration.ofMinutes(3));
        return dst;
    }

    /**
     * Locates a single JAR by exact filename under {@code searchRoot}.
     *
     * @param searchRoot Gradle cache directory to scan
     * @param fileName exact JAR filename
     * @return resolved JAR path
     * @throws IOException if scanning fails
     */
    private static Path findSingleJar(Path searchRoot, String fileName) throws IOException {
        try (var stream = Files.walk(searchRoot)) {
            return stream
                    .filter(p -> Files.isRegularFile(p) && fileName.equals(p.getFileName().toString()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Missing JAR " + fileName + " under " + searchRoot));
        }
    }

    /**
     * Builds a clean passing synthetic {@link StressVerdictEvaluator.StressReport} used as baseline for the
     * four SR-C06 verifier negative controls.
     *
     * @param profile host profile label
     * @return synthetic passing full stress report
     */
    private static StressVerdictEvaluator.StressReport syntheticPassingReport(String profile) {
        Map<String, Integer> cycles = new LinkedHashMap<>();
        Map<String, StressVerdictEvaluator.LatencyStats> latencies = new LinkedHashMap<>();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            cycles.put(pair, 100);
            latencies.put(pair, new StressVerdictEvaluator.LatencyStats(1.0, 2.0, 4.0, 14_400L, 0L));
        }
        List<StressVerdictEvaluator.WindowSample> windows = new ArrayList<>(6);
        for (int i = 1; i <= 6; i++) {
            windows.add(new StressVerdictEvaluator.WindowSample(
                    i, 10L, 12_000L, 12_000L, 20L, 0L, 128L, 48L,
                    64L * 1024L * 1024L, 256L * 1024L * 1024L));
        }
        return new StressVerdictEvaluator.StressReport(
                profile, false, 20, cycles, 5L, 60L, windows,
                60, 250L, true, 60, 500L, 0L, 0L, 0L,
                List.of(new StressVerdictEvaluator.RecipientObservation("p1", List.of("a", "b"), List.of("a", "b"))),
                latencies, 0L, 0L, 0, 1200L, 0, true);
    }
}
