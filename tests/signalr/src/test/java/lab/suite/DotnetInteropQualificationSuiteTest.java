package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RoleChallenge;
import lab.bootstrap.RunManifest;
import lab.runner.AcceptanceMatrix;
import lab.runner.DifferentialComparator;
import lab.runner.LabWorkspaceSupport;
import lab.runner.ObservationEvent;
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
 * Full SR-ACCEPT differential qualification suite for the official .NET 11.0.1 SignalR client driver executed
 * by {@code :signalr-lab:interopTest -PsrRun=<run.json>}. Runs ReferenceHost (kestrel) first, then standalone
 * sealed {@code mvc} and {@code boot} hosts, compares observations via {@link DifferentialComparator}, verifies
 * all 10 SR-I12 mutations fail closed, and emits {@code interop-evidence.json} plus schema-1 {@code receipt.json}.
 */
@Tag("interopTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class DotnetInteropQualificationSuiteTest {
    /** Fixed deterministic seed passed identically to reference and candidate runs. */
    private static final String SCENARIO_SEED = "114514";
    /** Total mandatory tests that must pass before emitting a PASS receipt. */
    private static final int EXPECTED_TESTS = 3;
    /** Passed test counter managed by {@link #OUTCOME_WATCHER}. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    /** Failure latch suppressing receipt emission on any failed or aborted test. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();

    /** Verified reader attempt context. */
    private static LabWorkspaceSupport.AttemptContext ctx;
    /** Isolated tool environment. */
    private static Map<String, String> toolEnv;
    /** Run-private loopback Maven Central mirror proxy denying Korda artifacts. */
    private static LabWorkspaceSupport.MirrorServer mirror;
    /** Compiled {@code lab.raw} classes directory. */
    private static Path rawClassesDir;
    /** Prepared disposable .NET workspace containing Codec, Driver, and ReferenceHost. */
    private static Path dotnetDir;
    /** Built standalone MVC host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtMvc;
    /** Built standalone Boot host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtBoot;
    /** Expected sealed {@code signalr} JAR SHA-256. */
    private static String expectedCoreSha;
    /** Expected sealed {@code signalr-spring} JAR SHA-256. */
    private static String expectedSpringSha;
    /** Frozen expected .NET observation step keys. */
    private static Set<AcceptanceMatrix.StepKey> expectedSteps;
    /** Verified reference host provenance. */
    private static DifferentialComparator.PeerProvenance refProvenance;
    /** Verified reference host observation events. */
    private static List<ObservationEvent> refEvents;
    /** SHA-256 of reference observation JSONL stream. */
    private static String refObsSha;
    /** Collected per-profile run results indexed by profile name. */
    private static final Map<String, ProfileResult> PROFILE_RESULTS = new LinkedHashMap<>();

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
         * Latches failure so no PASS receipt is written.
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

    /**
     * Captured driver execution outcome and provenance for one Java host profile.
     *
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param provenance verified host provenance
     * @param events parsed observation stream
     * @param observationSha256 SHA-256 digest of the JSONL file
     * @param baselinePassed baseline case pass count
     * @param negativePassed negative control pass count
     * @param stopElapsedMs graceful shutdown elapsed milliseconds
     * @param verdict comparator result against reference
     */
    private record ProfileResult(
            String profile,
            DifferentialComparator.PeerProvenance provenance,
            List<ObservationEvent> events,
            String observationSha256,
            long baselinePassed,
            long negativePassed,
            long stopElapsedMs,
            DifferentialComparator.ComparisonVerdict verdict) {}

    /** Creates the tagged .NET differential interoperability qualification suite. */
    public DotnetInteropQualificationSuiteTest() {}

    /**
     * Verifies manifest, .NET SDK/runtime pins, frozen matrix, and cold builds of raw, .NET, MVC, and Boot artifacts.
     *
     * @throws Exception if verification or any cold build fails
     */
    @BeforeAll
    static void setUp() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        PROFILE_RESULTS.clear();

        ctx = LabWorkspaceSupport.openAttempt("interopTest");
        toolEnv = LabWorkspaceSupport.isolatedToolEnv(ctx.attemptDir());
        verifyDotnetToolchain(ctx.attemptDir(), toolEnv);

        AcceptanceMatrix matrix = AcceptanceMatrix.loadFromCheckout(ctx.kordaRoot());
        expectedSteps = matrix.expectedDotnetSteps();
        expectedCoreSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr", ".jar");
        expectedSpringSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr-spring", ".jar");

        mirror = LabWorkspaceSupport.startCentralMirror(ctx.attemptDir().resolve("mirror-cache"));
        rawClassesDir = LabWorkspaceSupport.compileRawPeer(ctx.kordaRoot(), ctx.attemptDir());
        dotnetDir = LabWorkspaceSupport.prepareDotnetWorkspace(ctx.kordaRoot(), ctx.attemptDir(), true, toolEnv);
        Files.createDirectories(ctx.attemptDir().resolve("vectors"));
        LabWorkspaceSupport.copyDirectoryFiltered(
                ctx.kordaRoot().resolve("tests/signalr/vectors"), ctx.attemptDir().resolve("vectors"));

        builtMvc = LabWorkspaceSupport.buildSpringHostCold(
                ctx.kordaRoot(), ctx.manifest(), ctx.runDir(), ctx.attemptDir(), mirror.baseUri(), "mvc");
        builtBoot = LabWorkspaceSupport.buildSpringHostCold(
                ctx.kordaRoot(), ctx.manifest(), ctx.runDir(), ctx.attemptDir(), mirror.baseUri(), "boot");

        assertEquals(0, mirror.kordaUpstreamForwardedCount(), "Zero Korda requests may reach upstream Central");
        assertEquals(0, mirror.kordaDeniedCount(), "Standalone host builds must not hit mirror for Korda artifacts");
        assertEquals(expectedCoreSha, builtMvc.coreSha256(), "MVC signalr JAR SHA-256 mismatch");
        assertEquals(expectedSpringSha, builtMvc.springSha256(), "MVC signalr-spring JAR SHA-256 mismatch");
        assertEquals(expectedCoreSha, builtBoot.coreSha256(), "Boot signalr JAR SHA-256 mismatch");
        assertEquals(expectedSpringSha, builtBoot.springSha256(), "Boot signalr-spring JAR SHA-256 mismatch");
        RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
    }

    /**
     * Tears down the mirror, re-verifies {@code run.json}, and emits schema-1 {@code receipt.json} strictly when
     * every mandatory test passed.
     *
     * @throws IOException if manifest re-verification or receipt emission fails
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
        if (!ANY_FAILURE.get() && PASSED_COUNT.get() == EXPECTED_TESTS) {
            LabWorkspaceSupport.writeSchema1Receipt(ctx);
        }
    }

    /**
     * Runs the complete .NET 11.0.1 driver suite FIRST against {@code ReferenceHost} ({@code kestrel}) and
     * verifies exact 48 baseline + 8 negative controls, 0 active connections, and clean exit <= 10 s.
     *
     * @throws Exception if launching, driving, verifying, or shutting down ReferenceHost fails
     */
    @Test
    @Order(1)
    void referenceHostDotnetInteropBaseline() throws Exception {
        try (LabWorkspaceSupport.ManagedHost refHost = LabWorkspaceSupport.ManagedHost.startReferenceHost(
                     dotnetDir, ctx.attemptDir(), List.of(), null, toolEnv, "ref-dotnet");
             LabWorkspaceSupport.ManagedRelay relay = LabWorkspaceSupport.ManagedRelay.startRelay(
                     rawClassesDir, refHost, ctx.attemptDir(), null, toolEnv, "ref-dotnet")) {

            String attempt = UUID.randomUUID().toString();
            Path logDir = ctx.attemptDir().resolve("logs/dotnet-kestrel");
            Path obsPath = logDir.resolve("observations.jsonl");
            LabWorkspaceSupport.CommandResult res = runDotnetDriver(refHost, relay, attempt, obsPath, logDir, null);
            assertEquals(0, res.exitCode(), () -> "ReferenceHost .NET driver failed:\n" + res.stderr());

            Map<String, Object> summary = verifyDriverSummary(res.stderr(), obsPath, attempt, "kestrel");
            assertEquals(48L, summary.get("baselinePassed"));
            assertEquals(8L, summary.get("negativeControlsPassed"));
            refObsSha = (String) summary.get("observationSha256");

            ObservationEvent.rejectUnredactedSecrets("ref-dotnet-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("ref-dotnet-stderr", res.stderr());
            refEvents = ObservationEvent.parseJsonlFile(obsPath);
            AcceptanceMatrix.requireExactSetEquality(
                    "kestrel-dotnet", expectedSteps, refEvents.stream().map(ObservationEvent::stepKey).toList());

            assertEquals(0L, awaitAfterTransportCuts(refHost), "Residual active connections on ReferenceHost");
            long stopMs = refHost.shutdownGracefullyAndVerifyExit();
            assertTrue(stopMs <= DifferentialComparator.MAX_STOP_ELAPSED_MS,
                    "ReferenceHost shutdown exceeded 10 s: " + stopMs);
            assertFalse(refHost.isAlive(), "ReferenceHost process survived shutdown");
            ObservationEvent.rejectUnredactedSecrets("ref-host-stderr", refHost.readStderr());

            refProvenance = DifferentialComparator.PeerProvenance.reference(
                    refHost.readiness().role(),
                    refHost.readiness().profile(),
                    refHost.pid(),
                    refHost.pid(),
                    refHost.readiness().challenge(),
                    refHost.readiness().challenge(),
                    0,
                    0L,
                    0,
                    stopMs);
        }
    }

    /**
     * Executes the identical .NET 11.0.1 driver binary and seed against sealed {@code mvc} and {@code boot}
     * hosts (bounded by {@link LabWorkspaceSupport#currentLivePairLimit()}), verifies identity substitution
     * rejections, checks clean teardown and secret redaction, and compares each profile against {@code kestrel}.
     *
     * @throws Exception if any host, driver, substitution probe, teardown, or comparison fails
     */
    @Test
    @Order(2)
    void javaHostsDotnetInteropAndDifferentialComparison() throws Exception {
        int limit = LabWorkspaceSupport.currentLivePairLimit();
        List<LabWorkspaceSupport.BuiltHostInfo> targets = List.of(builtMvc, builtBoot);
        if (limit >= 2) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CompletableFuture<ProfileResult> fMvc = CompletableFuture.supplyAsync(
                        () -> runAndCompareJavaHostUnchecked(builtMvc), pool);
                CompletableFuture<ProfileResult> fBoot = CompletableFuture.supplyAsync(
                        () -> runAndCompareJavaHostUnchecked(builtBoot), pool);
                ProfileResult mvcRes = fMvc.join();
                ProfileResult bootRes = fBoot.join();
                synchronized (PROFILE_RESULTS) {
                    PROFILE_RESULTS.put(mvcRes.profile(), mvcRes);
                    PROFILE_RESULTS.put(bootRes.profile(), bootRes);
                }
            } finally {
                pool.shutdownNow();
            }
        } else {
            for (LabWorkspaceSupport.BuiltHostInfo built : targets) {
                ProfileResult result = runAndCompareJavaHost(built);
                PROFILE_RESULTS.put(result.profile(), result);
            }
        }

        for (String profile : List.of("mvc", "boot")) {
            ProfileResult pr = PROFILE_RESULTS.get(profile);
            assertTrue(pr != null && pr.verdict().passed(),
                    () -> "Differential comparison failed for " + profile + ": "
                            + (pr == null ? "missing" : pr.verdict()));
        }
    }

    /**
     * Proves all 10 SR-I12 negative mutations fail closed against copies of the real {@code mvc} vs
     * {@code kestrel} observation stream and emits {@code interop-evidence.json}.
     *
     * @throws Exception if any mutation fails to trigger its expected defect or writing evidence fails
     */
    @Test
    @Order(3)
    void srI12MutationsFailClosedAndEmitEvidence() throws Exception {
        ProfileResult mvc = PROFILE_RESULTS.get("mvc");
        ProfileResult boot = PROFILE_RESULTS.get("boot");
        List<String> mutationChecks = verifyAllTenSrI12Mutations(expectedSteps, refProvenance, refEvents,
                mvc.provenance(), mvc.events(), "SR-I08", "SR-I09");
        assertEquals(10, mutationChecks.size());

        RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
        Map<String, Object> profilesMap = new LinkedHashMap<>();
        for (ProfileResult pr : List.of(mvc, boot)) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("observationSha256", pr.observationSha256());
            pm.put("observationCount", (long) pr.events().size());
            pm.put("baselinePassed", pr.baselinePassed());
            pm.put("negativeControlsPassed", pr.negativePassed());
            pm.put("stopElapsedMs", pr.stopElapsedMs());
            pm.put("comparatorPassed", pr.verdict().passed());
            profilesMap.put(pr.profile(), pm);
        }

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schema", 1L);
        evidence.put("selector", ctx.selector());
        evidence.put("runId", ctx.manifest().runId());
        evidence.put("attemptId", ctx.attemptId());
        evidence.put("korda", ctx.manifest().korda());
        evidence.put("version", ctx.manifest().version());
        evidence.put("toolsJava", ctx.manifest().tools().java());
        evidence.put("manifestSha256", ctx.manifestSha256());
        evidence.put("status", "PASS");
        evidence.put("skippedCount", 0L);
        evidence.put("skippedVariants", List.of());
        evidence.put("partialDiagnostic", false);
        evidence.put("seed", SCENARIO_SEED);
        evidence.put("coreJarSha256", expectedCoreSha);
        evidence.put("springJarSha256", expectedSpringSha);
        evidence.put("referenceObservationSha256", refObsSha);
        evidence.put("referenceObservationCount", (long) refEvents.size());
        evidence.put("expectedStepCount", (long) expectedSteps.size());
        evidence.put("mirrorKordaUpstreamForwardedRequests", (long) mirror.kordaUpstreamForwardedCount());
        evidence.put("profiles", profilesMap);
        evidence.put("mutationsVerified", mutationChecks);

        LabWorkspaceSupport.writeEvidenceJson(ctx.attemptDir(), "interop", evidence);
    }

    /**
     * Wraps {@link #runAndCompareJavaHost(LabWorkspaceSupport.BuiltHostInfo)} for concurrent executor invocation.
     *
     * @param built built host descriptor
     * @return verified profile result
     */
    private static ProfileResult runAndCompareJavaHostUnchecked(LabWorkspaceSupport.BuiltHostInfo built) {
        try {
            return runAndCompareJavaHost(built);
        } catch (Exception ex) {
            throw new IllegalStateException("Java host .NET interop failed for " + built.profile(), ex);
        }
    }

    /**
     * Launches one secured Java host with a loopback relay, tests role/PID/challenge substitution rejections,
     * runs the full .NET driver suite, checks cleanup and redaction, and compares observations with {@code kestrel}.
     *
     * @param built standalone host build descriptor
     * @return complete comparison result
     * @throws Exception if launch, substitution probe, driver run, cleanup, or comparison fails
     */
    private static ProfileResult runAndCompareJavaHost(LabWorkspaceSupport.BuiltHostInfo built) throws Exception {
        String profile = built.profile();
        try (LabWorkspaceSupport.ManagedHost host = LabWorkspaceSupport.ManagedHost.startJavaHost(
                     ctx.manifest(), built, ctx.attemptDir(), built.securedClasspath(),
                     List.of("--security-enabled"), null, "dotnet-" + profile);
             LabWorkspaceSupport.ManagedRelay relay = LabWorkspaceSupport.ManagedRelay.startRelay(
                     rawClassesDir, host, ctx.attemptDir(), null, toolEnv, "dotnet-" + profile)) {

            assertEquals(expectedCoreSha, host.readiness().libraryHashes().get("signalr"));
            assertEquals(expectedSpringSha, host.readiness().libraryHashes().get("signalr-spring"));
            assertEquals(ctx.manifest().tools().java(), host.readiness().runtimeVersions().get("java"));

            for (String field : List.of("role", "PID", "challenge")) {
                Path negLog = ctx.attemptDir().resolve("logs/dotnet-" + profile + "-neg-" + field);
                Path negObs = negLog.resolve("observations.jsonl");
                LabWorkspaceSupport.CommandResult negRes = runDotnetDriver(
                        host, relay, UUID.randomUUID().toString(), negObs, negLog, field);
                String expectedField = "challenge".equals(field) ? "128-bit challenge" : field;
                String expectedPrefix = "FATAL: System.InvalidOperationException: Substituted host detected: "
                        + expectedField + " mismatch";
                assertEquals(1, negRes.exitCode(), () -> "Substitution control " + field + " did not fail");
                assertTrue(negRes.stderr().startsWith(expectedPrefix),
                        () -> "Unexpected substitution stderr for " + field + ": " + negRes.stderr());
            }

            String attempt = UUID.randomUUID().toString();
            Path logDir = ctx.attemptDir().resolve("logs/dotnet-" + profile);
            Path obsPath = logDir.resolve("observations.jsonl");
            LabWorkspaceSupport.CommandResult res = runDotnetDriver(host, relay, attempt, obsPath, logDir, null);
            assertEquals(0, res.exitCode(), () -> profile + " .NET driver failed:\n" + res.stderr());

            Map<String, Object> summary = verifyDriverSummary(res.stderr(), obsPath, attempt, profile);
            long baselinePassed = (Long) summary.get("baselinePassed");
            long negativePassed = (Long) summary.get("negativeControlsPassed");
            String obsSha = (String) summary.get("observationSha256");

            ObservationEvent.rejectUnredactedSecrets("dotnet-" + profile + "-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("dotnet-" + profile + "-stderr", res.stderr());
            List<ObservationEvent> events = ObservationEvent.parseJsonlFile(obsPath);
            AcceptanceMatrix.requireExactSetEquality(
                    profile + "-dotnet", expectedSteps, events.stream().map(ObservationEvent::stepKey).toList());

            assertEquals(0L, awaitAfterTransportCuts(host), "Residual active connections on " + profile);
            long stopMs = host.shutdownGracefullyAndVerifyExit();
            assertTrue(stopMs <= DifferentialComparator.MAX_STOP_ELAPSED_MS,
                    profile + " shutdown exceeded 10 s: " + stopMs);
            assertFalse(host.isAlive(), profile + " process survived shutdown");
            ObservationEvent.rejectUnredactedSecrets(profile + "-host-stderr", host.readStderr());

            DifferentialComparator.PeerProvenance candProv = new DifferentialComparator.PeerProvenance(
                    host.readiness().role(),
                    host.readiness().profile(),
                    host.pid(),
                    host.pid(),
                    host.readiness().challenge(),
                    host.readiness().challenge(),
                    host.readiness().runtimeVersions().get("java"),
                    ctx.manifest().tools().java(),
                    host.readiness().libraryHashes().get("signalr"),
                    expectedCoreSha,
                    host.readiness().libraryHashes().get("signalr-spring"),
                    expectedSpringSha,
                    0,
                    0L,
                    0,
                    stopMs);
            DifferentialComparator.ComparisonVerdict verdict = DifferentialComparator.compare(
                    expectedSteps, refProvenance, refEvents, candProv, events);
            return new ProfileResult(profile, candProv, events, obsSha, baselinePassed, negativePassed, stopMs, verdict);
        }
    }

    /**
     * Executes the built .NET 11.0.1 driver DLL directly against {@code host} through {@code relay}.
     *
     * @param host running target host
     * @param relay running loopback relay
     * @param attempt driver attempt UUID
     * @param obsPath JSONL output file path
     * @param logDir command log directory
     * @param substitution optional identity field to corrupt for negative probing
     * @return captured command result
     * @throws IOException if launching the driver fails
     */
    private static LabWorkspaceSupport.CommandResult runDotnetDriver(
            LabWorkspaceSupport.ManagedHost host,
            LabWorkspaceSupport.ManagedRelay relay,
            String attempt,
            Path obsPath,
            Path logDir,
            String substitution) throws IOException {
        RoleChallenge.ReadinessLine ready = host.readiness();
        Path dll = dotnetDir.resolve("Driver/bin/Debug/net11.0/Korda.SignalR.Driver.dll");
        List<String> cmd = new ArrayList<>(List.of(
                "dotnet", dll.toString(),
                "--base-url", relay.relayUri(),
                "--control-url", host.baseUrl(),
                "--control-token-file", host.controlTokenFile().toString(),
                "--relay-control-url", relay.controlUri(),
                "--relay-control-token-file", relay.controlTokenFile().toString(),
                "--expected-role", "role".equals(substitution) ? "reference-host" : ready.role(),
                "--expected-profile", ready.profile(),
                "--expected-pid", Long.toString(ready.pid() + ("PID".equals(substitution) ? 1L : 0L)),
                "--expected-challenge", "challenge".equals(substitution)
                        ? RoleChallenge.generateChallengeHex() : ready.challenge(),
                "--expected-run-nonce", ready.runNonce(),
                "--vectors-dir", ctx.attemptDir().resolve("vectors").toString(),
                "--expected-vectors-digest", ctx.manifest().fixtures(),
                "--run-id", ctx.manifest().runId(),
                "--attempt", attempt,
                "--profile", ready.profile(),
                "--seed", SCENARIO_SEED,
                "--output", obsPath.toString()));
        if (substitution == null) {
            cmd.addAll(List.of("--transport", "All", "--protocol", "all", "--suite", "all"));
        } else {
            cmd.addAll(List.of("--transport", "WebSockets", "--protocol", "json", "--suite", "interop", "--case", "SR-I02"));
        }
        return LabWorkspaceSupport.runCommandRaw(cmd, dotnetDir, toolEnv, logDir, Duration.ofMinutes(4));
    }

    /**
     * Parses and validates the .NET driver summary JSON emitted on stderr against the observation file digest.
     *
     * @param stderr captured stderr text
     * @param obsPath emitted JSONL observation path
     * @param attempt expected attempt ID
     * @param profile expected host profile
     * @return parsed summary JSON object
     * @throws IOException if hashing or reading the observation file fails
     */
    private static Map<String, Object> verifyDriverSummary(
            String stderr, Path obsPath, String attempt, String profile) throws IOException {
        Map<String, Object> summary = JsonStrict.parseObject(stderr.strip());
        assertEquals(ctx.manifest().runId(), summary.get("runId"));
        assertEquals(attempt, summary.get("attempt"));
        assertEquals(profile, summary.get("profile"));
        assertEquals(48L, summary.get("baselineTotal"));
        assertEquals(48L, summary.get("baselinePassed"));
        assertEquals(8L, summary.get("negativeControlsTotal"));
        assertEquals(8L, summary.get("negativeControlsPassed"));
        assertEquals(56L, summary.get("totalCases"));
        assertEquals(56L, summary.get("passedCases"));
        assertEquals(0L, summary.get("failedCases"));
        assertEquals(List.of(), summary.get("failures"));
        Map<?, ?> integrity = (Map<?, ?>) summary.get("integrity");
        assertEquals(ctx.manifest().fixtures(), integrity.get("VectorsDigest"));
        assertEquals(579L, integrity.get("VectorCaseCount"));
        assertEquals(DigestSets.sha256Hex(obsPath), summary.get("observationSha256"));
        assertEquals((long) Files.readAllLines(obsPath, StandardCharsets.UTF_8).size(), summary.get("observationCount"));
        return summary;
    }

    /**
     * Proves that the installed .NET SDK is exactly {@code 11.0.101} and both {@code 11.0.1} runtimes exist.
     *
     * @param attemptDir attempt directory for logs
     * @param env isolated tool environment
     * @throws IOException if running {@code dotnet} fails
     */
    private static void verifyDotnetToolchain(Path attemptDir, Map<String, String> env) throws IOException {
        LabWorkspaceSupport.CommandResult ver = LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "--version"), attemptDir, env,
                attemptDir.resolve("logs/dotnet-version"), Duration.ofSeconds(30));
        assertEquals("11.0.101", ver.stdout().trim(), "Pinned .NET SDK 11.0.101 required");
        LabWorkspaceSupport.CommandResult runtimes = LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "--list-runtimes"), attemptDir, env,
                attemptDir.resolve("logs/dotnet-runtimes"), Duration.ofSeconds(30));
        assertTrue(runtimes.stdout().contains("Microsoft.AspNetCore.App 11.0.1 "),
                "Missing Microsoft.AspNetCore.App 11.0.1:\n" + runtimes.stdout());
        assertTrue(runtimes.stdout().contains("Microsoft.NETCore.App 11.0.1 "),
                "Missing Microsoft.NETCore.App 11.0.1:\n" + runtimes.stdout());
    }

    /**
     * Applies all 10 required SR-I12 mutations to copies of the real observation stream and asserts each fails
     * closed with its exact {@link DifferentialComparator.DefectCode}.
     *
     * @param keys frozen step keys
     * @param refProv reference provenance
     * @param refStream reference events
     * @param candProv candidate provenance
     * @param candStream candidate events
     * @param ordinaryReconnectCase ordinary reconnect case ID
     * @param statefulReplayCase stateful WS replay case ID
     * @return list of verified mutation names
     */
    private static List<String> verifyAllTenSrI12Mutations(
            Set<AcceptanceMatrix.StepKey> keys,
            DifferentialComparator.PeerProvenance refProv,
            List<ObservationEvent> refStream,
            DifferentialComparator.PeerProvenance candProv,
            List<ObservationEvent> candStream,
            String ordinaryReconnectCase,
            String statefulReplayCase) {
        List<String> verified = new ArrayList<>();

        // 1. Substituted endpoint role
        DifferentialComparator.PeerProvenance subProv = new DifferentialComparator.PeerProvenance(
                "reference-host", "kestrel", candProv.pid(), candProv.expectedPid(),
                candProv.challenge(), candProv.expectedChallenge(), candProv.javaVersion(),
                candProv.expectedJavaVersion(), candProv.coreJarSha256(), candProv.expectedCoreJarSha256(),
                candProv.springJarSha256(), candProv.expectedSpringJarSha256(), 0, 0L, 0, candProv.stopElapsedMs());
        assertDefect(DifferentialComparator.DefectCode.SUBSTITUTED_ENDPOINT_ROLE,
                DifferentialComparator.compare(keys, refProv, refStream, subProv, candStream));
        verified.add("substituted_endpoint_role");

        // 2. Lost completion
        List<ObservationEvent> lost = new ArrayList<>(candStream);
        ObservationEvent first = lost.get(1);
        lost.set(1, withEventOutcome(first, "lost_completion", "timeout", first.connectionAlias(), first.transport(), first.encoding(), first.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.LOST_COMPLETION,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, lost));
        verified.add("lost_completion");

        // 3. Repeated stream item
        List<ObservationEvent> repeated = new ArrayList<>(candStream);
        ObservationEvent repTarget = repeated.get(1);
        repeated.set(1, withEventOutcome(repTarget, "repeated_stream_item", repTarget.outcome(), repTarget.connectionAlias(), repTarget.transport(), repTarget.encoding(), 1L));
        assertDefect(DifferentialComparator.DefectCode.REPEATED_STREAM_ITEM,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, repeated));
        verified.add("repeated_stream_item");

        // 4. Wrong codec
        List<ObservationEvent> wrongCodec = new ArrayList<>(candStream);
        int codecIdx = findIndex(wrongCodec, e -> e.encoding() != null);
        ObservationEvent ce = wrongCodec.get(codecIdx);
        String flippedCodec = "json".equals(ce.encoding()) ? "messagepack" : "json";
        wrongCodec.set(codecIdx, withEventOutcome(ce, ce.event(), ce.outcome(), ce.connectionAlias(), ce.transport(), flippedCodec, ce.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.WRONG_CODEC,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, wrongCodec));
        verified.add("wrong_codec");

        // 5. Downgraded transport
        List<ObservationEvent> downTx = new ArrayList<>(candStream);
        int txIdx = findIndex(downTx, e -> "WebSockets".equals(e.transport()));
        ObservationEvent te = downTx.get(txIdx);
        downTx.set(txIdx, withEventOutcome(te, te.event(), te.outcome(), te.connectionAlias(), "LongPolling", te.encoding(), te.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.DOWNGRADED_TRANSPORT,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, downTx));
        verified.add("downgraded_transport");

        // 6. Unchanged ID on ordinary reconnect
        List<ObservationEvent> sameId = new ArrayList<>(candStream);
        int ordIdx = findIndex(sameId, e -> ordinaryReconnectCase.equals(e.caseId()));
        ObservationEvent oe = sameId.get(ordIdx);
        sameId.set(ordIdx, withEventOutcome(oe, "unchanged_id", oe.outcome(), oe.connectionAlias(), oe.transport(), oe.encoding(), oe.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, sameId));
        verified.add("unchanged_id_on_ordinary_reconnect");

        // 7. Changed ID on stateful replay
        List<ObservationEvent> changedId = new ArrayList<>(candStream);
        int repIdx = findIndex(changedId, e -> e.caseId().startsWith(statefulReplayCase));
        ObservationEvent re = changedId.get(repIdx);
        changedId.set(repIdx, withEventOutcome(re, "changed_id", re.outcome(), re.connectionAlias(), re.transport(), re.encoding(), re.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.CHANGED_ID_ON_STATEFUL_REPLAY,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, changedId));
        verified.add("changed_id_on_stateful_replay");

        // 8. Missing case row
        List<ObservationEvent> missing = new ArrayList<>(candStream.subList(0, candStream.size() - 1));
        assertDefect(DifferentialComparator.DefectCode.MISSING_CASE_ROW,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, missing));
        verified.add("missing_case_row");

        // 9. Duplicate case row
        List<ObservationEvent> duplicate = new ArrayList<>(candStream);
        duplicate.add(candStream.getFirst());
        assertDefect(DifferentialComparator.DefectCode.DUPLICATE_CASE_ROW,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, duplicate));
        verified.add("duplicate_case_row");

        // 10. Surviving process
        DifferentialComparator.PeerProvenance aliveProv = new DifferentialComparator.PeerProvenance(
                candProv.role(), candProv.profile(), candProv.pid(), candProv.expectedPid(),
                candProv.challenge(), candProv.expectedChallenge(), candProv.javaVersion(),
                candProv.expectedJavaVersion(), candProv.coreJarSha256(), candProv.expectedCoreJarSha256(),
                candProv.springJarSha256(), candProv.expectedSpringJarSha256(), 1, 0L, 0, candProv.stopElapsedMs());
        assertDefect(DifferentialComparator.DefectCode.SURVIVING_PROCESS_OR_LEAK,
                DifferentialComparator.compare(keys, refProv, refStream, aliveProv, candStream));
        verified.add("surviving_process");

        return verified;
    }

    /**
     * Asserts that a comparator verdict failed with the expected defect code.
     *
     * @param expected expected defect code
     * @param verdict actual verdict
     */
    private static void assertDefect(
            DifferentialComparator.DefectCode expected, DifferentialComparator.ComparisonVerdict verdict) {
        assertFalse(verdict.passed(), () -> "Expected mutation defect " + expected + " but passed");
        assertEquals(expected, verdict.defectCode(), () -> "Unexpected mutation defect: " + verdict);
    }

    /**
     * Finds the first element index matching {@code predicate}.
     *
     * @param events observation list
     * @param predicate match condition
     * @return matching zero-based index
     */
    private static int findIndex(List<ObservationEvent> events, java.util.function.Predicate<ObservationEvent> predicate) {
        for (int i = 0; i < events.size(); i++) {
            if (predicate.test(events.get(i))) {
                return i;
            }
        }
        throw new IllegalStateException("No matching observation event found for SR-I12 mutation");
    }

    /**
     * Returns a mutated copy of {@code e} replacing only selected event/transport/encoding/ordinal fields.
     *
     * @param e original observation event
     * @param event replacement event name
     * @param outcome replacement outcome
     * @param connAlias replacement connection alias
     * @param transport replacement transport
     * @param encoding replacement encoding
     * @param ordinal replacement ordinal
     * @return mutated event copy
     */
    private static ObservationEvent withEventOutcome(
            ObservationEvent e, String event, String outcome, String connAlias,
            String transport, String encoding, Long ordinal) {
        return new ObservationEvent(
                e.runId(), e.attempt(), e.caseId(), e.variant(), e.source(), e.step(),
                e.processRole(), e.profile(), transport, encoding, e.hubVersion(),
                e.direction(), connAlias, e.invocationAlias(), event, ordinal,
                e.payloadDigest(), e.frameLength(), e.splitOffset(), e.faultPhase(),
                outcome, e.errorClass(), e.dispatchCount(), e.cancelled(),
                e.resourceDelta(), e.elapsedNanos());
    }

    /**
     * Waits for active connections to reach zero after intentional relay transport cuts, allowing the
     * additional 90-second long-poll wait strictly when remaining connections belong to {@code /authRefreshHub}
     * or {@code /lab}.
     *
     * @param host live host handle
     * @return final active connection count
     * @throws Exception if polling observations fails
     */
    private static long awaitAfterTransportCuts(LabWorkspaceSupport.ManagedHost host) throws Exception {
        long pending = awaitZeroConnections(host, Duration.ofSeconds(20));
        if (pending == 0L) {
            return 0L;
        }
        Object active = host.observations().get("activeConnections");
        if (!(active instanceof Map<?, ?> connections)) {
            throw new IllegalStateException("Missing or malformed activeConnections observation");
        }
        for (Object value : connections.values()) {
            if (!(value instanceof String route)
                    || !(route.startsWith("/authRefreshHub:") || route.startsWith("/lab:"))) {
                return pending;
            }
        }
        return awaitZeroConnections(host, Duration.ofSeconds(90));
    }

    /**
     * Polls {@code host.activeConnectionCount()} up to {@code budget} for connections to drop to zero.
     *
     * @param host live host handle
     * @param budget monotonic wait budget
     * @return final active connection count
     * @throws Exception if polling observations fails
     */
    private static long awaitZeroConnections(LabWorkspaceSupport.ManagedHost host, Duration budget) throws Exception {
        long deadline = System.nanoTime() + budget.toNanos();
        long count = host.activeConnectionCount();
        while (count > 0L && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
            count = host.activeConnectionCount();
        }
        return count;
    }
}
