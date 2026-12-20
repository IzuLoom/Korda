package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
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
import lab.runner.StressRelayCluster;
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
 * Full SR-ACCEPT differential qualification suite for the official TypeScript 11.0.0 SignalR client executed
 * by {@code :signalr-lab:tsInteropTest -PsrRun=<run.json>}. Provisions a private per-attempt TLS CA, launches
 * dual HTTPS+HTTP relays in upstream {@code SERVER_URL} order ({@code https;http}), executes ReferenceHost
 * first and then sealed {@code mvc} and {@code boot} hosts, compares all observation steps via
 * {@link DifferentialComparator}, proves all 10 SR-I12 mutations fail closed, and emits
 * {@code ts-interop-evidence.json} plus schema-1 {@code receipt.json}.
 */
@Tag("tsInteropTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class TsInteropQualificationSuiteTest {
    /** Fixed deterministic seed passed identically to reference and candidate runs. */
    private static final String SCENARIO_SEED = "114514";
    /** Total mandatory tests that must pass before emitting a PASS receipt. */
    private static final int EXPECTED_TESTS = 3;
    /** Passed test counter managed by {@link #OUTCOME_WATCHER}. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    /** Failure latch suppressing receipt emission on any failed or aborted test. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();

    /** Verified attempt context. */
    private static LabWorkspaceSupport.AttemptContext ctx;
    /** Isolated tool environment. */
    private static Map<String, String> toolEnv;
    /** Run-private loopback Maven Central mirror denying Korda artifacts. */
    private static LabWorkspaceSupport.MirrorServer mirror;
    /** Private per-attempt TLS CA and loopback server certificate bundle. */
    private static LabWorkspaceSupport.TlsBundle tlsCa;
    /** Compiled {@code lab.raw} classes directory. */
    private static Path rawClassesDir;
    /** Prepared disposable .NET workspace containing ReferenceHost. */
    private static Path dotnetDir;
    /** Prepared disposable TypeScript workspace. */
    private static Path tsDir;
    /** Built standalone MVC host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtMvc;
    /** Built standalone Boot host descriptor. */
    private static LabWorkspaceSupport.BuiltHostInfo builtBoot;
    /** Expected sealed {@code signalr} JAR SHA-256. */
    private static String expectedCoreSha;
    /** Expected sealed {@code signalr-spring} JAR SHA-256. */
    private static String expectedSpringSha;
    /** SHA-256 of {@code tests/signalr/ts/package-lock.json}. */
    private static String tsPackageLockSha;
    /** Frozen expected TypeScript observation step keys. */
    private static Set<AcceptanceMatrix.StepKey> expectedSteps;
    /** Verified reference host provenance. */
    private static DifferentialComparator.PeerProvenance refProvenance;
    /** Verified reference host observation events. */
    private static List<ObservationEvent> refEvents;
    /** SHA-256 digest of reference observation JSONL file. */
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

    /**
     * Captured TypeScript driver execution outcome and provenance for one Java host profile.
     *
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param provenance verified host provenance
     * @param events parsed observation stream
     * @param observationSha256 SHA-256 of the JSONL file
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

    /** Creates the tagged TypeScript differential interoperability qualification suite. */
    public TsInteropQualificationSuiteTest() {}

    /**
     * Verifies manifest, Node {@code v24.23.0}, lockfile integrity, private TLS CA, and cold builds of raw,
     * ReferenceHost, TypeScript, MVC, and Boot artifacts.
     *
     * @throws Exception if verification or any cold build fails
     */
    @BeforeAll
    static void setUp() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        PROFILE_RESULTS.clear();

        ctx = LabWorkspaceSupport.openAttempt("tsInteropTest");
        toolEnv = LabWorkspaceSupport.isolatedToolEnv(ctx.attemptDir());
        verifyNodeToolchain(ctx.attemptDir(), toolEnv);

        AcceptanceMatrix matrix = AcceptanceMatrix.loadFromCheckout(ctx.kordaRoot());
        expectedSteps = matrix.expectedTypescriptSteps();
        expectedCoreSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr", ".jar");
        expectedSpringSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr-spring", ".jar");

        tlsCa = LabWorkspaceSupport.generateTestTlsCa(ctx.attemptDir().resolve("tls"));
        mirror = LabWorkspaceSupport.startCentralMirror(ctx.attemptDir().resolve("mirror-cache"));
        rawClassesDir = LabWorkspaceSupport.compileRawPeer(ctx.kordaRoot(), ctx.attemptDir());
        dotnetDir = LabWorkspaceSupport.prepareDotnetWorkspace(ctx.kordaRoot(), ctx.attemptDir(), true, toolEnv);
        tsDir = LabWorkspaceSupport.prepareTsWorkspace(ctx.kordaRoot(), ctx.attemptDir(), toolEnv);
        tsPackageLockSha = DigestSets.sha256Hex(tsDir.resolve("package-lock.json"));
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
     * Runs the complete TypeScript 11.0.0 driver FIRST against dual-bound (HTTPS+HTTP) {@code ReferenceHost}
     * ({@code kestrel}) through dual loopback relays in upstream {@code https;http} order.
     *
     * @throws Exception if launch, dual relays, driver run, or teardown fails
     */
    @Test
    @Order(1)
    void referenceHostTsInteropBaseline() throws Exception {
        List<String> tlsArgs = List.of(
                "--tls-cert", tlsCa.serverCertPem().toString(),
                "--tls-key", tlsCa.serverKeyPem().toString());
        try (LabWorkspaceSupport.ManagedHost refHost = LabWorkspaceSupport.ManagedHost.startReferenceHost(
                     dotnetDir, ctx.attemptDir(), tlsArgs, tlsCa, toolEnv, "ref-ts");
             LabWorkspaceSupport.ManagedRelay httpsRelay = LabWorkspaceSupport.ManagedRelay.startRelay(
                     rawClassesDir, refHost, ctx.attemptDir(), tlsCa, toolEnv, "ref-ts-https");
             StressRelayCluster httpRelay = StressRelayCluster.start(
                     rawClassesDir, URI.create(refHost.httpUri()),
                     ctx.attemptDir().resolve("relays/ref-ts-http"), 1, toolEnv)) {

            assertTrue(refHost.httpsUri() != null && refHost.httpUri() != null,
                    "ReferenceHost must bind both HTTPS and HTTP listeners");
            String attempt = UUID.randomUUID().toString();
            Path logDir = ctx.attemptDir().resolve("logs/ts-kestrel");
            Path obsPath = logDir.resolve("observations.jsonl");
            String dualBaseUrl = httpsRelay.relayUri() + ";" + httpRelay.slots().getFirst().relayUri();

            LabWorkspaceSupport.CommandResult res = runTsDriver(refHost, httpsRelay, dualBaseUrl, attempt, obsPath, logDir);
            assertEquals(0, res.exitCode(), () -> "ReferenceHost TS driver failed:\n" + res.stderr());

            Map<String, Object> summary = verifyTsSummary(res.stderr(), obsPath, attempt, "kestrel");
            refObsSha = (String) summary.get("observationSha256");

            ObservationEvent.rejectUnredactedSecrets("ref-ts-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("ref-ts-stderr", res.stderr());
            refEvents = ObservationEvent.parseJsonlFile(obsPath);
            AcceptanceMatrix.requireExactSetEquality(
                    "kestrel-ts", expectedSteps, refEvents.stream().map(ObservationEvent::stepKey).toList());

            assertEquals(0L, awaitAfterTransportCuts(refHost), "Residual active connections on ReferenceHost (TS)");
            httpRelay.shutdownAllAndVerifyExit();
            long stopMs = refHost.shutdownGracefullyAndVerifyExit();
            assertTrue(stopMs <= DifferentialComparator.MAX_STOP_ELAPSED_MS,
                    "ReferenceHost shutdown exceeded 10 s: " + stopMs);
            assertFalse(refHost.isAlive(), "ReferenceHost survived shutdown");
            ObservationEvent.rejectUnredactedSecrets("ref-ts-host-stderr", refHost.readStderr());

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
     * Launches dual-bound (HTTPS+HTTP) secured {@code mvc} and {@code boot} hosts with {@code --enable-query-token}
     * and dual loopback relays, executes the identical TypeScript driver, checks cleanup and redaction, and
     * compares observations against {@code kestrel}.
     *
     * @throws Exception if any host, relay, driver, teardown, or comparison fails
     */
    @Test
    @Order(2)
    void javaHostsTsInteropAndDifferentialComparison() throws Exception {
        int limit = LabWorkspaceSupport.currentLivePairLimit();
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
            for (LabWorkspaceSupport.BuiltHostInfo built : List.of(builtMvc, builtBoot)) {
                ProfileResult res = runAndCompareJavaHost(built);
                PROFILE_RESULTS.put(res.profile(), res);
            }
        }

        for (String profile : List.of("mvc", "boot")) {
            ProfileResult pr = PROFILE_RESULTS.get(profile);
            assertTrue(pr != null && pr.verdict().passed(),
                    () -> "TS differential comparison failed for " + profile + ": "
                            + (pr == null ? "missing" : pr.verdict()));
        }
    }

    /**
     * Proves all 10 SR-I12 mutations fail closed on copies of the real TypeScript observations and writes
     * {@code ts-interop-evidence.json}.
     *
     * @throws Exception if any mutation fails to detect its defect or evidence writing fails
     */
    @Test
    @Order(3)
    void srI12MutationsFailClosedAndEmitEvidence() throws Exception {
        ProfileResult mvc = PROFILE_RESULTS.get("mvc");
        ProfileResult boot = PROFILE_RESULTS.get("boot");
        List<String> mutationChecks = verifyAllTenSrI12Mutations(expectedSteps, refProvenance, refEvents,
                mvc.provenance(), mvc.events());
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
            pm.put("comparisonNote", pr.verdict().reproductionHint());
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
        evidence.put("tsPackageLockSha256", tsPackageLockSha);
        evidence.put("coreJarSha256", expectedCoreSha);
        evidence.put("springJarSha256", expectedSpringSha);
        evidence.put("referenceObservationSha256", refObsSha);
        evidence.put("referenceObservationCount", (long) refEvents.size());
        evidence.put("expectedStepCount", (long) expectedSteps.size());
        evidence.put("mirrorKordaUpstreamForwardedRequests", (long) mirror.kordaUpstreamForwardedCount());
        evidence.put("profiles", profilesMap);
        evidence.put("mutationsVerified", mutationChecks);

        LabWorkspaceSupport.writeEvidenceJson(ctx.attemptDir(), "ts-interop", evidence);
    }

    /**
     * Wraps {@link #runAndCompareJavaHost(LabWorkspaceSupport.BuiltHostInfo)} for concurrent execution.
     *
     * @param built standalone host descriptor
     * @return profile result
     */
    private static ProfileResult runAndCompareJavaHostUnchecked(LabWorkspaceSupport.BuiltHostInfo built) {
        try {
            return runAndCompareJavaHost(built);
        } catch (Exception ex) {
            throw new IllegalStateException("Java host TS interop failed for " + built.profile(), ex);
        }
    }

    /**
     * Launches one dual-bound (HTTPS+HTTP) Java host, dual loopback relays, executes the TypeScript driver,
     * checks active connections, secret redaction, clean shutdown, and differential comparison.
     *
     * @param built standalone host descriptor
     * @return comparison result
     * @throws Exception if launch, driver execution, cleanup, or comparison fails
     */
    private static ProfileResult runAndCompareJavaHost(LabWorkspaceSupport.BuiltHostInfo built) throws Exception {
        String profile = built.profile();
        List<String> args = List.of(
                "--security-enabled",
                "--enable-query-token",
                "--tls-cert", tlsCa.serverCertPem().toString(),
                "--tls-key", tlsCa.serverKeyPem().toString());
        try (LabWorkspaceSupport.ManagedHost host = LabWorkspaceSupport.ManagedHost.startJavaHost(
                     ctx.manifest(), built, ctx.attemptDir(), built.securedClasspath(),
                     args, tlsCa, "ts-" + profile);
             LabWorkspaceSupport.ManagedRelay httpsRelay = LabWorkspaceSupport.ManagedRelay.startRelay(
                     rawClassesDir, host, ctx.attemptDir(), tlsCa, toolEnv, "ts-" + profile + "-https");
             StressRelayCluster httpRelay = StressRelayCluster.start(
                     rawClassesDir, URI.create(host.httpUri()),
                     ctx.attemptDir().resolve("relays/ts-" + profile + "-http"), 1, toolEnv)) {

            assertTrue(host.httpsUri() != null && host.httpUri() != null,
                    profile + " host must bind both HTTPS and HTTP listeners");
            assertEquals(expectedCoreSha, host.readiness().libraryHashes().get("signalr"));
            assertEquals(expectedSpringSha, host.readiness().libraryHashes().get("signalr-spring"));
            assertEquals(ctx.manifest().tools().java(), host.readiness().runtimeVersions().get("java"));

            String attempt = UUID.randomUUID().toString();
            Path logDir = ctx.attemptDir().resolve("logs/ts-" + profile);
            Path obsPath = logDir.resolve("observations.jsonl");
            String dualBaseUrl = httpsRelay.relayUri() + ";" + httpRelay.slots().getFirst().relayUri();

            LabWorkspaceSupport.CommandResult res = runTsDriver(host, httpsRelay, dualBaseUrl, attempt, obsPath, logDir);
            assertEquals(0, res.exitCode(), () -> profile + " TS driver failed:\n" + res.stderr());

            Map<String, Object> summary = verifyTsSummary(res.stderr(), obsPath, attempt, profile);
            long baselinePassed = (Long) summary.get("baselinePassed");
            long negativePassed = (Long) summary.get("negativeControlsPassed");
            String obsSha = (String) summary.get("observationSha256");

            ObservationEvent.rejectUnredactedSecrets("ts-" + profile + "-stdout", res.stdout());
            ObservationEvent.rejectUnredactedSecrets("ts-" + profile + "-stderr", res.stderr());
            List<ObservationEvent> events = ObservationEvent.parseJsonlFile(obsPath);
            AcceptanceMatrix.requireExactSetEquality(
                    profile + "-ts", expectedSteps, events.stream().map(ObservationEvent::stepKey).toList());

            assertEquals(0L, awaitAfterTransportCuts(host), "Residual active connections on TS " + profile);
            httpRelay.shutdownAllAndVerifyExit();
            long stopMs = host.shutdownGracefullyAndVerifyExit();
            assertTrue(stopMs <= DifferentialComparator.MAX_STOP_ELAPSED_MS,
                    profile + " shutdown exceeded 10 s: " + stopMs);
            assertFalse(host.isAlive(), profile + " survived shutdown");
            ObservationEvent.rejectUnredactedSecrets("ts-" + profile + "-host-stderr", host.readStderr());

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
                    expectedSteps, refProvenance, refEvents, candProv, events,
                    Set.of(DifferentialComparator.SR_RUN_UPLOAD_ERROR_LABEL));
            return new ProfileResult(profile, candProv, events, obsSha, baselinePassed, negativePassed, stopMs, verdict);
        }
    }

    /**
     * Executes the built TypeScript driver against {@code host} using dual {@code https;http} relay URIs
     * and the private per-attempt CA certificate.
     *
     * @param host target running host
     * @param httpsRelay TLS-terminating primary relay
     * @param dualBaseUrl semicolon-separated {@code httpsRelayUri;httpRelayUri}
     * @param attempt driver attempt UUID
     * @param obsPath JSONL output file path
     * @param logDir log directory
     * @return command result
     * @throws IOException if launching Node fails
     */
    private static LabWorkspaceSupport.CommandResult runTsDriver(
            LabWorkspaceSupport.ManagedHost host,
            LabWorkspaceSupport.ManagedRelay httpsRelay,
            String dualBaseUrl,
            String attempt,
            Path obsPath,
            Path logDir) throws IOException {
        RoleChallenge.ReadinessLine ready = host.readiness();
        List<String> cmd = List.of(
                "node", "dist/index.js",
                "--base-url", dualBaseUrl,
                "--control-url", host.baseUrl(),
                "--control-token-file", host.controlTokenFile().toString(),
                "--relay-control-url", httpsRelay.controlUri(),
                "--relay-control-token-file", httpsRelay.controlTokenFile().toString(),
                "--expected-role", ready.role(),
                "--expected-profile", ready.profile(),
                "--expected-pid", Long.toString(ready.pid()),
                "--expected-challenge", ready.challenge(),
                "--expected-run-nonce", ready.runNonce(),
                "--vectors-dir", ctx.attemptDir().resolve("vectors").toString(),
                "--expected-vectors-digest", ctx.manifest().fixtures(),
                "--ca-cert", tlsCa.caCertPem().toString(),
                "--run-id", ctx.manifest().runId(),
                "--attempt", attempt,
                "--profile", ready.profile(),
                "--seed", SCENARIO_SEED,
                "--transport", "All",
                "--protocol", "all",
                "--suite", "all",
                "--output", obsPath.toString());
        return LabWorkspaceSupport.runCommandRaw(cmd, tsDir, toolEnv, logDir, Duration.ofMinutes(4));
    }

    /**
     * Parses and validates the TypeScript driver stderr summary JSON against its emitted JSONL observation file.
     *
     * @param stderr captured stderr text
     * @param obsPath emitted JSONL path
     * @param attempt expected attempt UUID
     * @param profile expected host profile
     * @return parsed summary map
     * @throws IOException if reading or hashing fails
     */
    private static Map<String, Object> verifyTsSummary(
            String stderr, Path obsPath, String attempt, String profile) throws IOException {
        Map<String, Object> summary = JsonStrict.parseObject(stderr.strip());
        assertEquals(ctx.manifest().runId(), summary.get("runId"));
        assertEquals(attempt, summary.get("attempt"));
        assertEquals(profile, summary.get("profile"));
        assertEquals(30L, summary.get("baselineTotal"));
        assertEquals(30L, summary.get("baselinePassed"));
        assertEquals(9L, summary.get("negativeControlsTotal"));
        assertEquals(9L, summary.get("negativeControlsPassed"));
        assertEquals(39L, summary.get("totalCases"));
        assertEquals(39L, summary.get("passedCases"));
        assertEquals(0L, summary.get("failedCases"));
        assertEquals(List.of(), summary.get("failures"));
        Map<?, ?> integrity = (Map<?, ?>) summary.get("integrity");
        assertEquals(ctx.manifest().fixtures(), integrity.get("vectorsDigest"));
        assertEquals(579L, integrity.get("vectorCaseCount"));
        assertEquals(tsPackageLockSha, integrity.get("packageLockSha256"));
        assertEquals(DigestSets.sha256Hex(obsPath), summary.get("observationSha256"));
        assertEquals((long) Files.readAllLines(obsPath, StandardCharsets.UTF_8).size(), summary.get("observationCount"));
        return summary;
    }

    /**
     * Verifies Node runtime version equals exact {@code v24.23.0}.
     *
     * @param attemptDir attempt directory for logs
     * @param env isolated tool environment
     * @throws IOException if invoking Node fails
     */
    private static void verifyNodeToolchain(Path attemptDir, Map<String, String> env) throws IOException {
        LabWorkspaceSupport.CommandResult ver = LabWorkspaceSupport.runCommandChecked(
                List.of("node", "-v"), attemptDir, env,
                attemptDir.resolve("logs/node-version"), Duration.ofSeconds(30));
        assertEquals("v24.23.0", ver.stdout().trim(), "Pinned Node v24.23.0 required");
    }

    /**
     * Proves all 10 SR-I12 mutations fail closed on copies of the real TypeScript observations.
     *
     * @param keys frozen expected step keys
     * @param refProv reference provenance
     * @param refStream reference events
     * @param candProv candidate provenance
     * @param candStream candidate events
     * @return verified mutation names
     */
    private static List<String> verifyAllTenSrI12Mutations(
            Set<AcceptanceMatrix.StepKey> keys,
            DifferentialComparator.PeerProvenance refProv,
            List<ObservationEvent> refStream,
            DifferentialComparator.PeerProvenance candProv,
            List<ObservationEvent> candStream) {
        List<String> verified = new ArrayList<>();

        Set<String> tsEquiv = Set.of(DifferentialComparator.SR_RUN_UPLOAD_ERROR_LABEL);
        DifferentialComparator.PeerProvenance subProv = new DifferentialComparator.PeerProvenance(
                "reference-host", "kestrel", candProv.pid(), candProv.expectedPid(),
                candProv.challenge(), candProv.expectedChallenge(), candProv.javaVersion(),
                candProv.expectedJavaVersion(), candProv.coreJarSha256(), candProv.expectedCoreJarSha256(),
                candProv.springJarSha256(), candProv.expectedSpringJarSha256(), 0, 0L, 0, candProv.stopElapsedMs());
        assertDefect(DifferentialComparator.DefectCode.SUBSTITUTED_ENDPOINT_ROLE,
                DifferentialComparator.compare(keys, refProv, refStream, subProv, candStream, tsEquiv));
        verified.add("substituted_endpoint_role");

        List<ObservationEvent> lost = new ArrayList<>(candStream);
        ObservationEvent first = lost.get(1);
        lost.set(1, withFields(first, "lost_completion", "timeout", first.connectionAlias(), first.transport(), first.encoding(), first.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.LOST_COMPLETION,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, lost, tsEquiv));
        verified.add("lost_completion");

        List<ObservationEvent> repeated = new ArrayList<>(candStream);
        ObservationEvent rep = repeated.get(1);
        repeated.set(1, withFields(rep, "repeated_stream_item", rep.outcome(), rep.connectionAlias(), rep.transport(), rep.encoding(), 1L));
        assertDefect(DifferentialComparator.DefectCode.REPEATED_STREAM_ITEM,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, repeated, tsEquiv));
        verified.add("repeated_stream_item");

        List<ObservationEvent> wrongCodec = new ArrayList<>(candStream);
        int codecIdx = findIndex(wrongCodec, e -> e.encoding() != null);
        ObservationEvent ce = wrongCodec.get(codecIdx);
        String flipped = "json".equals(ce.encoding()) ? "messagepack" : "json";
        wrongCodec.set(codecIdx, withFields(ce, ce.event(), ce.outcome(), ce.connectionAlias(), ce.transport(), flipped, ce.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.WRONG_CODEC,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, wrongCodec, tsEquiv));
        verified.add("wrong_codec");

        List<ObservationEvent> downTx = new ArrayList<>(candStream);
        int txIdx = findIndex(downTx, e -> "WebSockets".equals(e.transport()));
        ObservationEvent te = downTx.get(txIdx);
        downTx.set(txIdx, withFields(te, te.event(), te.outcome(), te.connectionAlias(), "LongPolling", te.encoding(), te.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.DOWNGRADED_TRANSPORT,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, downTx, tsEquiv));
        verified.add("downgraded_transport");

        List<ObservationEvent> sameId = new ArrayList<>(candStream);
        int ordIdx = findIndex(sameId, e -> "SR-I11-ordinary-reconnect".equals(e.caseId()));
        ObservationEvent oe = sameId.get(ordIdx);
        sameId.set(ordIdx, withFields(oe, "unchanged_id", oe.outcome(), oe.connectionAlias(), oe.transport(), oe.encoding(), oe.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, sameId, tsEquiv));
        verified.add("unchanged_id_on_ordinary_reconnect");

        List<ObservationEvent> changedId = new ArrayList<>(candStream);
        int stIdx = findIndex(changedId, e -> e.caseId().startsWith("SR-I11-stateful-ws"));
        ObservationEvent se = changedId.get(stIdx);
        changedId.set(stIdx, withFields(se, "changed_id", se.outcome(), se.connectionAlias(), se.transport(), se.encoding(), se.ordinal()));
        assertDefect(DifferentialComparator.DefectCode.CHANGED_ID_ON_STATEFUL_REPLAY,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, changedId, tsEquiv));
        verified.add("changed_id_on_stateful_replay");

        List<ObservationEvent> missing = new ArrayList<>(candStream.subList(0, candStream.size() - 1));
        assertDefect(DifferentialComparator.DefectCode.MISSING_CASE_ROW,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, missing, tsEquiv));
        verified.add("missing_case_row");

        List<ObservationEvent> duplicate = new ArrayList<>(candStream);
        duplicate.add(candStream.getFirst());
        assertDefect(DifferentialComparator.DefectCode.DUPLICATE_CASE_ROW,
                DifferentialComparator.compare(keys, refProv, refStream, candProv, duplicate, tsEquiv));
        verified.add("duplicate_case_row");

        DifferentialComparator.PeerProvenance aliveProv = new DifferentialComparator.PeerProvenance(
                candProv.role(), candProv.profile(), candProv.pid(), candProv.expectedPid(),
                candProv.challenge(), candProv.expectedChallenge(), candProv.javaVersion(),
                candProv.expectedJavaVersion(), candProv.coreJarSha256(), candProv.expectedCoreJarSha256(),
                candProv.springJarSha256(), candProv.expectedSpringJarSha256(), 1, 0L, 0, candProv.stopElapsedMs());
        assertDefect(DifferentialComparator.DefectCode.SURVIVING_PROCESS_OR_LEAK,
                DifferentialComparator.compare(keys, refProv, refStream, aliveProv, candStream, tsEquiv));
        verified.add("surviving_process");

        return verified;
    }

    /**
     * Asserts that {@code verdict} failed with the expected defect code.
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
     * @param predicate match predicate
     * @return zero-based index
     */
    private static int findIndex(List<ObservationEvent> events, java.util.function.Predicate<ObservationEvent> predicate) {
        for (int i = 0; i < events.size(); i++) {
            if (predicate.test(events.get(i))) {
                return i;
            }
        }
        throw new IllegalStateException("No matching observation event found for TS SR-I12 mutation");
    }

    /**
     * Returns a copy of {@code e} with selected fields replaced for mutation testing.
     *
     * @param e source event
     * @param event replacement event name
     * @param outcome replacement outcome
     * @param connAlias replacement connection alias
     * @param transport replacement transport
     * @param encoding replacement encoding
     * @param ordinal replacement ordinal
     * @return mutated event copy
     */
    private static ObservationEvent withFields(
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
     * Waits for active connections to drop to zero after intentional relay transport cuts, allowing the
     * 90-second long-poll wait strictly when remaining entries belong to {@code /authRefreshHub} or {@code /lab}.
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
     * Polls {@code host.activeConnectionCount()} up to {@code budget} for active connections to reach zero.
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
