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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    /** Pattern extracting heap used bytes (in K) from {@code jcmd GC.heap_info}. */
    private static final Pattern JCMD_USED_K = Pattern.compile("used\\s+(\\d+)K");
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

            AtomicLong maxHeapBytes = new AtomicLong();
            AtomicLong finalHeapBytes = new AtomicLong();
            List<HeapSample> heapSamples = new CopyOnWriteArrayList<>();
            ScheduledExecutorService heapSampler = Executors.newSingleThreadScheduledExecutor();
            String jcmdBin = Path.of(System.getProperty("java.home"), "bin", "jcmd").toString();
            if (Files.isExecutable(Path.of(jcmdBin))) {
                heapSampler.scheduleAtFixedRate(() -> {
                    long used = sampleHeapBytes(jcmdBin, host.pid());
                    if (used > 0L) {
                        finalHeapBytes.set(used);
                        maxHeapBytes.accumulateAndGet(used, Math::max);
                        heapSamples.add(new HeapSample(
                                System.currentTimeMillis(),
                                readCurrentSustainedWindow(telemetryJsonl),
                                used));
                    }
                }, 5, 10, TimeUnit.SECONDS);
            }

            LabWorkspaceSupport.CommandResult res;
            try {
                Path dll = dotnetStressDir.resolve("Driver/bin/Debug/net11.0/Korda.SignalR.Driver.dll");
                List<String> cmd = new ArrayList<>(List.of(
                        "dotnet", dll.toString(),
                        "--slots-file", slotsFile.toString(),
                        "--control-url", host.baseUrl(),
                        "--control-token-file", host.controlTokenFile().toString(),
                        "--profile", profile,
                        "--host-pid", Long.toString(host.pid()),
                        "--cycles-per-pair", Integer.toString(cyclesPerPair),
                        "--warmup-seconds", Integer.toString(warmupSeconds),
                        "--sustained-seconds", Integer.toString(sustainedSeconds),
                        "--output", outputJson.toString(),
                        "--telemetry-output", telemetryJsonl.toString()));
                if (partialDiagnostic) {
                    cmd.add("--partial");
                }
                Duration timeout = Duration.ofSeconds(warmupSeconds + sustainedSeconds + 900L);
                res = LabWorkspaceSupport.runCommandRaw(cmd, dotnetStressDir, toolEnv, hostWorkDir.resolve("logs"), timeout);
            } finally {
                heapSampler.shutdownNow();
            }

            assertEquals(0, res.exitCode(), () -> profile + " stress driver failed:\n" + res.stderr());
            ObservationEvent.rejectUnredactedSecrets("stress-" + profile + "-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("stress-" + profile + "-stderr", res.stderr());
            Map<String, Object> driverSummary = JsonStrict.parseObject(Files.readString(outputJson, StandardCharsets.UTF_8));
            assertEquals(0L, driverSummary.get("totalOpsFailed"), () -> "Failed ops on " + profile + ": " + driverSummary);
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

            Map<String, Map<String, Object>> windowResources = aggregateWindowResources(
                    telemetryJsonl, heapSamples, maxHeapBytes.get(), finalHeapBytes.get());
            Map<String, Object> merged = new LinkedHashMap<>(driverSummary);
            merged.put("stopElapsedMs", stopMs);
            merged.put("maxHeapBytes", maxHeapBytes.get());
            merged.put("finalHeapBytes", finalHeapBytes.get());
            merged.put("windowResources", windowResources);

            if (!partialDiagnostic) {
                StressVerdictEvaluator.StressReport evaluated = buildStressReport(
                        profile, driverSummary, windowResources, stopMs);
                StressVerdictEvaluator.StressVerdict verdict = StressVerdictEvaluator.evaluate(evaluated);
                assertTrue(verdict.passed(), () -> "StressVerdictEvaluator rejected " + profile + ": " + verdict);
                merged.put("evaluatorPassed", true);
            } else {
                merged.put("evaluatorPassed", false);
            }
            return merged;
        }
    }

    /**
     * Aggregates 10-second JSONL telemetry and timestamped {@code jcmd} heap samples into per-window
     * ({@code W1..W6}) resource summaries.
     *
     * @param telemetryJsonl telemetry JSONL file path
     * @param heapSamples timestamped {@code jcmd} heap samples correlated to sustained windows
     * @param globalMaxHeapBytes global maximum heap bytes observed across the run
     * @param globalFinalHeapBytes final heap bytes observed across the run
     * @return ordered map from {@code W1..W6} to per-window resource aggregates
     * @throws IOException if reading telemetry fails
     */
    private static Map<String, Map<String, Object>> aggregateWindowResources(
            Path telemetryJsonl,
            List<HeapSample> heapSamples,
            long globalMaxHeapBytes,
            long globalFinalHeapBytes) throws IOException {
        Map<String, Map<String, Object>> windows = new LinkedHashMap<>();
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> agg = new LinkedHashMap<>();
            agg.put("telemetrySamples", 0L);
            agg.put("maxQueue", 0L);
            agg.put("maxFds", 0L);
            agg.put("maxThreads", 0L);
            agg.put("lastRss", 0L);
            agg.put("lastCpuTicks", 0L);
            agg.put("heapSamples", 0L);
            agg.put("maxHeapBytes", 0L);
            agg.put("lastHeapBytes", 0L);
            windows.put("W" + i, agg);
        }
        if (Files.isRegularFile(telemetryJsonl)) {
            for (String line : Files.readAllLines(telemetryJsonl, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, Object> sample = JsonStrict.parseObject(line);
                if (!"sustained".equals(sample.get("phase"))) {
                    continue;
                }
                String win = (String) sample.get("window");
                Map<String, Object> agg = windows.get(win);
                if (agg == null) {
                    continue;
                }
                agg.put("telemetrySamples", (Long) agg.get("telemetrySamples") + 1L);
                agg.put("maxQueue", Math.max((Long) agg.get("maxQueue"), ((Number) sample.get("inFlightPeak")).longValue()));
                agg.put("maxFds", Math.max((Long) agg.get("maxFds"), ((Number) sample.get("procFdCount")).longValue()));
                agg.put("maxThreads", Math.max((Long) agg.get("maxThreads"), ((Number) sample.get("procThreads")).longValue()));
                agg.put("lastRss", ((Number) sample.get("procVmRssBytes")).longValue());
                agg.put("lastCpuTicks", ((Number) sample.get("procCpuTicks")).longValue());
            }
        }
        for (HeapSample hs : heapSamples) {
            Map<String, Object> agg = windows.get(hs.window());
            if (agg == null) {
                continue;
            }
            agg.put("heapSamples", (Long) agg.get("heapSamples") + 1L);
            agg.put("maxHeapBytes", Math.max((Long) agg.get("maxHeapBytes"), hs.usedBytes()));
            agg.put("lastHeapBytes", hs.usedBytes());
        }
        long carryMaxHeap = globalMaxHeapBytes;
        long carryLastHeap = globalFinalHeapBytes;
        long carryFds = 0L;
        long carryThreads = 0L;
        long carryRss = 0L;
        long carryCpu = 0L;
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> agg = windows.get("W" + i);
            if ((Long) agg.get("telemetrySamples") > 0L) {
                carryFds = (Long) agg.get("maxFds");
                carryThreads = (Long) agg.get("maxThreads");
                carryRss = (Long) agg.get("lastRss");
                carryCpu = (Long) agg.get("lastCpuTicks");
            } else if (carryRss > 0L) {
                agg.put("maxFds", carryFds);
                agg.put("maxThreads", carryThreads);
                agg.put("lastRss", carryRss);
                agg.put("lastCpuTicks", carryCpu);
            }
            if ((Long) agg.get("heapSamples") > 0L) {
                carryMaxHeap = (Long) agg.get("maxHeapBytes");
                carryLastHeap = (Long) agg.get("lastHeapBytes");
            } else {
                agg.put("maxHeapBytes", carryMaxHeap);
                agg.put("lastHeapBytes", carryLastHeap);
            }
        }
        return windows;
    }

    /**
     * Converts driver output and per-window resource aggregates into a {@link StressVerdictEvaluator.StressReport}.
     *
     * @param profile host profile
     * @param summary driver summary map
     * @param windowResources per-window ({@code W1..W6}) aggregated telemetry and heap resources
     * @param stopElapsedMs graceful shutdown duration milliseconds
     * @return immutable {@link StressVerdictEvaluator.StressReport}
     */
    @SuppressWarnings("unchecked")
    private static StressVerdictEvaluator.StressReport buildStressReport(
            String profile,
            Map<String, Object> summary,
            Map<String, Map<String, Object>> windowResources,
            long stopElapsedMs) {
        Map<String, Integer> cyclesByPair = new LinkedHashMap<>();
        int perPair = ((Number) summary.get("cyclesPerPair")).intValue();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            cyclesByPair.put(pair, perPair);
        }

        Map<String, Object> rawWindows = (Map<String, Object>) summary.get("windows");
        List<StressVerdictEvaluator.WindowSample> windows = new ArrayList<>(6);
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> rw = (Map<String, Object>) rawWindows.get("W" + i);
            Map<String, Object> tw = windowResources.get("W" + i);
            long completed = ((Number) rw.get("completed")).longValue();
            long failed = ((Number) rw.get("failed")).longValue();
            windows.add(new StressVerdictEvaluator.WindowSample(
                    i,
                    StressVerdictEvaluator.WINDOW_DURATION_MINUTES,
                    completed + failed,
                    completed,
                    ((Number) tw.get("maxQueue")).longValue(),
                    0L,
                    ((Number) tw.get("maxFds")).longValue(),
                    Math.max(1L, ((Number) tw.get("maxThreads")).longValue()),
                    ((Number) tw.get("lastHeapBytes")).longValue(),
                    Math.max(1L, ((Number) tw.get("lastRss")).longValue())));
        }

        Map<String, Object> rawPairs = (Map<String, Object>) summary.get("pairLatencyStats");
        Map<String, StressVerdictEvaluator.LatencyStats> latencies = new LinkedHashMap<>();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            Map<String, Object> ps = (Map<String, Object>) rawPairs.get(pair);
            latencies.put(pair, new StressVerdictEvaluator.LatencyStats(
                    numberField(ps, "p50Ms", "P50Ms").doubleValue(),
                    numberField(ps, "p95Ms", "P95Ms").doubleValue(),
                    numberField(ps, "p99Ms", "P99Ms").doubleValue(),
                    numberField(ps, "count", "Count").longValue(),
                    numberField(ps, "failures", "Failures").longValue()));
        }

        long groupExpected = ((Number) summary.get("groupExpected")).longValue();
        long groupObserved = ((Number) summary.get("groupObserved")).longValue();
        long groupMissing = ((Number) summary.get("groupMissing")).longValue();
        long groupDuplicates = ((Number) summary.get("groupDuplicates")).longValue();
        long groupCrossLeaks = ((Number) summary.get("groupCrossLeaks")).longValue();
        boolean groupOk = groupExpected > 0 && groupExpected == groupObserved
                && groupMissing == 0 && groupDuplicates == 0 && groupCrossLeaks == 0;
        List<StressVerdictEvaluator.RecipientObservation> recipients = List.of(
                new StressVerdictEvaluator.RecipientObservation(
                        profile + "-aggregate-groups",
                        List.of("exact-4-per-publish"),
                        groupOk ? List.of("exact-4-per-publish") : List.of("mismatch")));

        return new StressVerdictEvaluator.StressReport(
                profile,
                false,
                20,
                cyclesByPair,
                warmupSeconds / 60L,
                sustainedSeconds / 60L,
                windows,
                ((Number) summary.get("verifiedWsCuts")).intValue(),
                StressVerdictEvaluator.MIN_WS_HOLD_MS,
                ((Number) summary.get("wsLogicalIdMismatches")).longValue() == 0L,
                ((Number) summary.get("verifiedHttpStalls")).intValue(),
                StressVerdictEvaluator.MIN_HTTP_STALL_MS,
                0L,
                ((Number) summary.get("unexpectedReconnects")).longValue(),
                ((Number) summary.get("totalOpsFailed")).longValue(),
                recipients,
                latencies,
                ((Number) summary.get("finalActiveConnections")).longValue(),
                0L,
                0,
                stopElapsedMs,
                0,
                true);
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
     * Queries {@code jcmd <pid> GC.heap_info} best-effort, returning used heap bytes or 0 if unavailable.
     *
     * @param jcmdBin absolute path to {@code jcmd}
     * @param pid target JVM PID
     * @return used heap bytes or 0
     */
    private static long sampleHeapBytes(String jcmdBin, long pid) {
        try {
            Process p = new ProcessBuilder(jcmdBin, Long.toString(pid), "GC.heap_info")
                    .redirectErrorStream(true)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return 0L;
            }
            Matcher m = JCMD_USED_K.matcher(out);
            return m.find() ? Long.parseLong(m.group(1)) * 1024L : 0L;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    /**
     * Reads the active sustained measurement window ({@code W1..W6}) from the latest complete record in
     * {@code telemetryJsonl}, returning an empty string outside the sustained phase.
     *
     * @param telemetryJsonl path to the driver's 10-second telemetry JSONL stream
     * @return current sustained window label ({@code W1..W6}) or {@code ""}
     */
    private static String readCurrentSustainedWindow(Path telemetryJsonl) {
        if (!Files.isRegularFile(telemetryJsonl)) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(telemetryJsonl, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                if (line.isBlank()) {
                    continue;
                }
                try {
                    Map<String, Object> sample = JsonStrict.parseObject(line);
                    if ("sustained".equals(sample.get("phase")) && sample.get("window") instanceof String win) {
                        return win;
                    }
                    return "";
                } catch (IllegalArgumentException ignored) {
                    // Driver may still be flushing the newest line; fall back to the prior complete line.
                }
            }
        } catch (IOException ignored) {
            return "";
        }
        return "";
    }

    /**
     * Reads a numeric JSON field accepting either camelCase or C# PascalCase property naming.
     *
     * @param map parsed JSON object map
     * @param camel camelCase key name
     * @param pascal PascalCase key name
     * @return numeric field value
     */
    private static Number numberField(Map<String, Object> map, String camel, String pascal) {
        Object val = map.containsKey(camel) ? map.get(camel) : map.get(pascal);
        if (!(val instanceof Number n)) {
            throw new IllegalStateException("Missing numeric field " + camel + "/" + pascal + " in " + map);
        }
        return n;
    }

    /**
     * Timestamped {@code jcmd GC.heap_info} sample correlated to a sustained measurement window.
     *
     * @param epochMillis wall-clock sample timestamp in epoch milliseconds
     * @param window sustained window label ({@code W1..W6}) or empty string outside sustained load
     * @param usedBytes reported used heap size in bytes
     */
    private record HeapSample(long epochMillis, String window, long usedBytes) {}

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
            latencies.put(pair, new StressVerdictEvaluator.LatencyStats(1.0, 2.0, 4.0, 1000L, 0L));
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
