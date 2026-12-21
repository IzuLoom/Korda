package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import lab.runner.AcceptanceMatrix;
import lab.runner.DifferentialComparator;
import lab.runner.LabWorkspaceSupport;
import lab.runner.ObservationEvent;
import lab.runner.ProtocolVerdictEvaluator;
import lab.runner.ProtocolVerdictEvaluator.DefectCode;
import lab.runner.ProtocolVerdictEvaluator.VectorObservation;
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
 * Tagged {@code protocolTest} qualification suite implementing SR-P02 through SR-P12:
 * compiles and runs {@code SealedCoreProtocolProbe} strictly against the sealed {@code signalr-<version>.jar},
 * {@code jackson-core-3.1.8.jar}, and {@code msgpack-core-0.9.12.jar} under both default and unsafe-denied
 * JDK 27 processes, cross-checks all 32 {@code F01}–{@code F16} frames bidirectionally with {@code dotnet/Codec},
 * executes {@code RawPeerCli} ({@code sr-p10}, {@code sr-p12}, and {@code live}) first against {@code ReferenceHost}
 * ({@code kestrel}) then against sealed {@code mvc} and {@code boot} hosts with {@code DEV-07}-scoped comparison,
 * verifies the {@code SR-P12} mutations on independent Codec and raw-peer observations, and writes {@code protocol-evidence.json}
 * plus schema-1 {@code receipt.json}.
 */
@Tag("protocolTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class ProtocolQualificationSuiteTest {
    private static final int EXPECTED_TESTS = 4;
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();
    private static final Map<String, Object> EVIDENCE = new LinkedHashMap<>();

    private static LabWorkspaceSupport.AttemptContext ctx;
    private static AcceptanceMatrix matrix;
    private static LabWorkspaceSupport.MirrorServer mirror;
    private static Path rawClassesDir;
    private static Path dotnetDir;
    private static Map<String, String> toolEnv;
    private static String coreJarSha;
    private static String springJarSha;
    private static List<Map<String, Object>> fVectors;
    private static final Map<String, String> defaultEncodedHex = new LinkedHashMap<>();
    private static final List<VectorObservation> CODEC_OBSERVATIONS = new ArrayList<>();
    private static final List<AcceptanceMatrix.StepKey> OBSERVED_PROBE_STEPS = new ArrayList<>();

    /** JUnit test watcher enforcing fail-closed PASS receipt emission. */
    @RegisterExtension
    static final TestWatcher OUTCOME_WATCHER = new TestWatcher() {
        /** Increments passed count on test success. @param context JUnit context */
        @Override
        public void testSuccessful(ExtensionContext context) {
            PASSED_COUNT.incrementAndGet();
        }

        /** Latches failure so no PASS receipt can be emitted. @param context JUnit context @param cause error */
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }

        /** Latches abort so no PASS receipt can be emitted. @param context JUnit context @param cause abort cause */
        @Override
        public void testAborted(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }
    };

    /** Creates the tagged SR-P02..SR-P12 protocol qualification suite. */
    public ProtocolQualificationSuiteTest() {}

    /**
     * Opens the sealed manifest attempt, initializes the loopback Central mirror, compiles {@code raw},
     * builds disposable {@code dotnet/{Codec,Driver,ReferenceHost}}, and loads the reviewed matrix.
     *
     * @throws Exception if environment preparation fails
     */
    @BeforeAll
    static void setUp() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        EVIDENCE.clear();
        defaultEncodedHex.clear();
        CODEC_OBSERVATIONS.clear();
        OBSERVED_PROBE_STEPS.clear();

        ctx = LabWorkspaceSupport.openAttempt("protocolTest");
        matrix = AcceptanceMatrix.loadFromCheckout(ctx.kordaRoot());
        coreJarSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr", ".jar");
        springJarSha = LabWorkspaceSupport.manifestArtifactSha256(ctx.manifest(), "signalr-spring", ".jar");
        mirror = LabWorkspaceSupport.startCentralMirror(ctx.attemptDir().resolve("mirror-cache"));
        toolEnv = LabWorkspaceSupport.isolatedToolEnv(ctx.attemptDir());
        rawClassesDir = LabWorkspaceSupport.compileRawPeer(ctx.kordaRoot(), ctx.attemptDir());
        dotnetDir = LabWorkspaceSupport.prepareDotnetWorkspace(ctx.kordaRoot(), ctx.attemptDir(), true, toolEnv);
        fVectors = loadWireFVectors(ctx.kordaRoot().resolve("tests/signalr/vectors/wire-f-cases.json"));

        EVIDENCE.put("schema", 1L);
        EVIDENCE.put("runId", ctx.manifest().runId());
        EVIDENCE.put("attemptId", ctx.attemptId());
        EVIDENCE.put("korda", ctx.manifest().korda());
        EVIDENCE.put("version", ctx.manifest().version());
        EVIDENCE.put("toolsJava", ctx.manifest().tools().java());
        EVIDENCE.put("manifestSha256", ctx.manifestSha256());
        EVIDENCE.put("upstream", ctx.manifest().upstream());
        EVIDENCE.put("coreJarSha256", coreJarSha);
        EVIDENCE.put("skippedCount", 0L);
        EVIDENCE.put("skippedVariants", List.of());
    }

    /**
     * Closes the loopback mirror, re-verifies the sealed candidate manifest, writes {@code protocol-evidence.json},
     * and atomically writes schema-1 {@code receipt.json} strictly when all tests passed.
     *
     * @throws IOException if cleanup, evidence writing, or receipt writing fails
     */
    @AfterAll
    static void tearDown() throws IOException {
        try {
            if (mirror != null) {
                EVIDENCE.put("mirrorKordaUpstreamForwardedRequests", (long) mirror.kordaUpstreamForwardedCount());
                mirror.close();
            }
        } finally {
            if (ctx != null) {
                RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
            }
        }
        boolean passed = !ANY_FAILURE.get() && PASSED_COUNT.get() == EXPECTED_TESTS;
        EVIDENCE.put("passedTests", (long) PASSED_COUNT.get());
        EVIDENCE.put("expectedTests", (long) EXPECTED_TESTS);
        EVIDENCE.put("status", passed ? "PASS" : "FAIL");
        if (ctx != null) {
            LabWorkspaceSupport.writeEvidenceJson(ctx.attemptDir(), "protocol", EVIDENCE);
            if (passed) {
                LabWorkspaceSupport.writeSchema1Receipt(ctx);
            }
        }
    }

    /**
     * Compiles {@code SealedCoreProtocolProbe.java} strictly against sealed {@code signalr-<version>.jar},
     * {@code jackson-core-3.1.8.jar}, and {@code msgpack-core-0.9.12.jar}, executes it under both default
     * JDK 27 flags and {@code --sun-misc-unsafe-memory-access=deny -Dmsgpack.universal-buffer=true},
     * and asserts byte-identical encoded output, identical rejection categories, and exact matrix step equality.
     *
     * @throws Exception if compilation, execution, or byte comparison fails
     */
    @Test
    @Order(1)
    void sealedCoreProbeDualJdk27ModesProduceIdenticalBytesAndRejections() throws Exception {
        Path probeDir = ctx.attemptDir().resolve("probe");
        Path depsDir = probeDir.resolve("deps");
        Path classesDir = probeDir.resolve("classes");
        Files.createDirectories(depsDir);
        Files.createDirectories(classesDir);

        Path coreJar = ctx.runDir().resolve("repo/io/github/izuloom/korda/signalr")
            .resolve(ctx.manifest().version())
            .resolve("signalr-" + ctx.manifest().version() + ".jar");
        assertEquals(coreJarSha, DigestSets.sha256Hex(coreJar));

        Path jacksonJar = downloadViaMirror(mirror.baseUri(),
            "/tools/jackson/core/jackson-core/3.1.8/jackson-core-3.1.8.jar",
            depsDir.resolve("jackson-core-3.1.8.jar"));
        Path msgpackJar = downloadViaMirror(mirror.baseUri(),
            "/org/msgpack/msgpack-core/0.9.12/msgpack-core-0.9.12.jar",
            depsDir.resolve("msgpack-core-0.9.12.jar"));
        assertEquals(0, mirror.kordaUpstreamForwardedCount());

        Path template = ctx.kordaRoot().resolve("tests/signalr/src/testFixtures/resources/lab/accept/SealedCoreProtocolProbe.java.txt");
        Path probeSource = probeDir.resolve("SealedCoreProtocolProbe.java");
        Files.copy(template, probeSource);

        String cp = coreJar + ":" + jacksonJar + ":" + msgpackJar;
        String javacBin = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        LabWorkspaceSupport.runCommandChecked(
            List.of(javacBin, "--release", "27", "-proc:none", "-cp", cp, "-d", classesDir.toString(), probeSource.toString()),
            probeDir, toolEnv, probeDir.resolve("logs/compile"), Duration.ofMinutes(2));

        Path vectorsTsv = probeDir.resolve("vectors.tsv");
        List<String> vecLines = new ArrayList<>();
        for (Map<String, Object> v : fVectors) {
            vecLines.add(String.join("\t",
                (String) v.get("caseId"),
                (String) v.get("variant"),
                (String) v.get("unframedHex"),
                (String) v.get("framedHex"),
                (String) v.get("framedSha256")));
        }
        Files.writeString(vectorsTsv, String.join("\n", vecLines) + "\n", StandardCharsets.UTF_8);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String runCp = classesDir + ":" + cp;
        Path outDefault = probeDir.resolve("out-default.tsv");
        Path outUnsafeDeny = probeDir.resolve("out-unsafe-deny.tsv");

        LabWorkspaceSupport.runCommandChecked(
            List.of(javaBin, "-cp", runCp, "SealedCoreProtocolProbe", coreJarSha, vectorsTsv.toString(), outDefault.toString()),
            probeDir, toolEnv, probeDir.resolve("logs/run-default"), Duration.ofMinutes(2));
        LabWorkspaceSupport.runCommandChecked(
            List.of(javaBin, "--sun-misc-unsafe-memory-access=deny", "-Dmsgpack.universal-buffer=true",
                "-cp", runCp, "SealedCoreProtocolProbe", coreJarSha, vectorsTsv.toString(), outUnsafeDeny.toString()),
            probeDir, toolEnv, probeDir.resolve("logs/run-unsafe-deny"), Duration.ofMinutes(2));

        byte[] defaultBytes = Files.readAllBytes(outDefault);
        byte[] unsafeBytes = Files.readAllBytes(outUnsafeDeny);
        assertEquals(DigestSets.sha256Hex(defaultBytes), DigestSets.sha256Hex(unsafeBytes),
            "Default and unsafe-denied JDK 27 probe runs must emit identical bytes and rejection categories");

        OBSERVED_PROBE_STEPS.clear();
        for (String mode : List.of("default", "unsafe-deny")) {
            Path file = "default".equals(mode) ? outDefault : outUnsafeDeny;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t");
                if ("STEP".equals(parts[0])) {
                    assertEquals("PASS", parts[3], line);
                    OBSERVED_PROBE_STEPS.add(new AcceptanceMatrix.StepKey(parts[1], mode, parts[2]));
                } else if ("VEC".equals(parts[0]) && "default".equals(mode)) {
                    String key = parts[1] + "::" + parts[2];
                    assertNull(defaultEncodedHex.putIfAbsent(key, parts[3]), "Duplicate Java vector " + key);
                }
            }
        }
        assertEquals(22, OBSERVED_PROBE_STEPS.size(), "Expected 11 sealed-core probe steps per JDK 27 mode");
        assertEquals(32, defaultEncodedHex.size());
        EVIDENCE.put("probeDefaultSha256", DigestSets.sha256Hex(defaultBytes));
        EVIDENCE.put("probeUnsafeDenySha256", DigestSets.sha256Hex(unsafeBytes));
    }

    /**
     * Cross-checks Java-encoded {@code F01}–{@code F16} wire vectors bidirectionally against {@code dotnet/Codec}
     * {@code decode}, {@code encode}, and {@code handshake} commands.
     *
     * @throws Exception if dotnet Codec execution fails
     */
    @Test
    @Order(2)
    void bidirectionalDotnetCodecRoundTripsAll32FVectors() throws Exception {
        Map<String, Map<String, Object>> fixtures = new LinkedHashMap<>();
        for (Map<String, Object> v : fVectors) {
            String key = v.get("caseId") + "::" + v.get("variant");
            assertNull(fixtures.putIfAbsent(key, v), "Duplicate fixture " + key);
        }
        assertEquals(fixtures.keySet(), defaultEncodedHex.keySet(), "Java vector inventory");
        for (var frame : defaultEncodedHex.entrySet()) {
            String key = frame.getKey();
            String[] parts = key.split("::", 2);
            String caseId = parts[0];
            String variant = parts[1];
            String javaHex = frame.getValue();
            Map<String, Object> v = fixtures.get(key);
            assertEquals(v.get("framedHex"), javaHex, "Java encoded hex mismatch for " + key);
            // Cross-check Java-encoded bytes using the independent Microsoft Codec decoder.
            String binder = (String) v.get("binder");
            String codecBinder = switch (binder == null ? "default" : binder) {
                case "string-single-arg" -> "string";
                case "custom" -> "custom";
                case "empty" -> "empty";
                default -> "object";
            };
            LabWorkspaceSupport.CommandResult res = LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "run", "--project", "Codec/Codec.csproj", "--no-build", "--",
                    "decode", "--protocol", variant, "--input-hex", javaHex, "--binder", codecBinder),
                dotnetDir, toolEnv, ctx.attemptDir().resolve("logs/codec-decode-" + caseId + "-" + variant),
                Duration.ofSeconds(60));
            Map<String, Object> decoded = JsonStrict.parseObject(res.stdout().trim());
            assertEquals(Boolean.TRUE, decoded.get("parsed"),
                "Microsoft Codec failed to decode Java bytes for " + key + ": " + res.stdout());
            assertEquals(v.get("framedLength"), decoded.get("consumedBytes"),
                "Microsoft Codec consumedBytes mismatch for " + key);
            assertEquals(0L, decoded.get("remainingBytes"),
                "Microsoft Codec left unexpected trailing bytes for " + key);
            CODEC_OBSERVATIONS.add(decodedVector(key, variant, javaHex, decoded));
        }
        // Cross-check Microsoft Codec encode -> exact F12 Ping bytes produced by Java.
        for (String proto : List.of("json", "messagepack")) {
            LabWorkspaceSupport.CommandResult enc = LabWorkspaceSupport.runCommandChecked(
                List.of("dotnet", "run", "--project", "Codec/Codec.csproj", "--no-build", "--",
                    "encode", "--protocol", proto, "--message-json", "{\"type\":6}"),
                dotnetDir, toolEnv, ctx.attemptDir().resolve("logs/codec-encode-f12-" + proto),
                Duration.ofSeconds(60));
            Map<String, Object> encObj = JsonStrict.parseObject(enc.stdout().trim());
            assertEquals(defaultEncodedHex.get("F12::" + proto), encObj.get("framedHex"),
                "Microsoft Codec F12 encode mismatch against Java for " + proto);
        }
        // Verify dotnet Codec handshake decode-request and encode-response (7b7d1e).
        LabWorkspaceSupport.CommandResult hsReq = LabWorkspaceSupport.runCommandChecked(
            List.of("dotnet", "run", "--project", "Codec/Codec.csproj", "--no-build", "--",
                "handshake", "--mode", "decode-request", "--input-hex",
                java.util.HexFormat.of().formatHex("{\"protocol\":\"json\",\"version\":2}\u001e".getBytes(StandardCharsets.UTF_8))),
            dotnetDir, toolEnv, ctx.attemptDir().resolve("logs/codec-hs-req"), Duration.ofSeconds(60));
        Map<String, Object> hsReqObj = JsonStrict.parseObject(hsReq.stdout().trim());
        assertEquals(Boolean.TRUE, hsReqObj.get("parsed"));
        assertEquals("json", hsReqObj.get("protocol"));
        assertEquals(2L, hsReqObj.get("version"));
        LabWorkspaceSupport.CommandResult hsResp = LabWorkspaceSupport.runCommandChecked(
            List.of("dotnet", "run", "--project", "Codec/Codec.csproj", "--no-build", "--",
                "handshake", "--mode", "encode-response"),
            dotnetDir, toolEnv, ctx.attemptDir().resolve("logs/codec-hs-resp"), Duration.ofSeconds(60));
        assertEquals("7b7d1e", JsonStrict.parseObject(hsResp.stdout().trim()).get("framedHex"));
        OBSERVED_PROBE_STEPS.add(new AcceptanceMatrix.StepKey("SR-P01", "default", "dotnet-codec-bidirectional"));
        OBSERVED_PROBE_STEPS.add(new AcceptanceMatrix.StepKey("SR-P01", "unsafe-deny", "dotnet-codec-bidirectional"));
        AcceptanceMatrix.requireExactSetEquality("SealedCoreProtocolProbe",
            matrix.expectedProtocolProbeSteps(), OBSERVED_PROBE_STEPS);
        EVIDENCE.put("codecCrossCheckedVectors", (long) CODEC_OBSERVATIONS.size());
    }

    /**
     * Runs {@code RawPeerCli --mode sr-p10}, {@code --mode sr-p12}, and {@code --mode live} first against
     * {@code ReferenceHost} ({@code kestrel}), then against sealed {@code mvc} and {@code boot} hosts,
     * compares {@code kestrel} versus each Java profile using {@link DifferentialComparator} scoped to
     * exact {@code DEV-07}, and verifies 0 active connections and exit 0 within 10 seconds on every peer.
     *
     * @throws Exception if host builds, raw probes, comparisons, or shutdown checks fail
     */
    @Test
    @Order(3)
    void rawPeerLiveComparesReferenceAgainstSealedMvcAndBootWithDev07() throws Exception {
        // Standalone deterministic sr-p10 and sr-p12 runs.
        for (String mode : List.of("sr-p10", "sr-p12")) {
            Path logDir = ctx.attemptDir().resolve("logs/raw-" + mode);
            String attempt = UUID.randomUUID().toString();
            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            LabWorkspaceSupport.CommandResult res = LabWorkspaceSupport.runCommandChecked(
                List.of(javaBin, "-cp", rawClassesDir.toString(), "lab.raw.RawPeerCli",
                    "--mode", mode, "--output", logDir.resolve("obs.jsonl").toString(),
                    "--run-id", ctx.manifest().runId(), "--attempt", attempt),
                ctx.attemptDir(), toolEnv, logDir, Duration.ofMinutes(2));
            Map<String, Object> summary = JsonStrict.parseObject(res.stdout().trim());
            assertEquals(Boolean.TRUE, summary.get("ok"), "RawPeerCli failed in mode " + mode);
            assertEquals(mode, summary.get("mode"));
            assertEquals(ctx.manifest().runId(), summary.get("runId"));
            assertEquals(attempt, summary.get("attempt"));
            Path output = logDir.resolve("obs.jsonl");
            assertEquals(DigestSets.sha256Hex(output), summary.get("observationStreamSha256"));
            List<ObservationEvent> events = ObservationEvent.parseJsonlFile(output);
            assertEquals(1L, summary.get("observationCount"));
            assertEquals(1, events.size());
            ObservationEvent event = events.getFirst();
            assertEquals(ctx.manifest().runId(), event.runId());
            assertEquals(attempt, event.attempt());
            assertEquals(mode.toUpperCase(java.util.Locale.ROOT), event.caseId());
            assertEquals("deterministic", event.profile());
            assertEquals("raw-self-verify", event.source());
            assertEquals("raw-peer", event.processRole());
            assertEquals("self_verify_passed", event.event());
            assertEquals("pass", event.outcome());
            List<?> checks = (List<?>) summary.get("checks");
            assertEquals(checks.size(), event.dispatchCount());
            if ("sr-p12".equals(mode)) {
                EVIDENCE.put("srP12RawMutationsVerified", verifyRawControls(checks));
            } else {
                assertEquals(8, checks.size());
            }
        }

        // 1. ReferenceHost (kestrel) FIRST.
        List<ObservationEvent> refEvents;
        DifferentialComparator.PeerProvenance refProv;
        try (LabWorkspaceSupport.ManagedHost refHost = LabWorkspaceSupport.ManagedHost.startReferenceHost(
                dotnetDir, ctx.attemptDir(), List.of(), null, toolEnv, "ref-kestrel")) {
            refEvents = runRawLive(refHost, "kestrel");
            long activeAfter = awaitZeroActiveConnections(refHost,
                lab.bootstrap.ProcessLauncher.protocolTimeoutDeadline(Duration.ofSeconds(30)));
            if (activeAfter != 0L) {
                throw new AssertionError("ReferenceHost retained active connections=" + activeAfter
                    + ": " + refHost.observations().get("activeConnections"));
            }
            long stopMs = refHost.shutdownGracefullyAndVerifyExit();
            refProv = DifferentialComparator.PeerProvenance.reference(
                refHost.readiness().role(), refHost.readiness().profile(),
                refHost.pid(), refHost.pid(), refHost.readiness().challenge(), refHost.readiness().challenge(),
                0, activeAfter, 0, stopMs);
        }

        // 2. Sealed MVC and Boot hosts cold-built from run.json repository.
        Map<String, Object> hostVerdicts = new LinkedHashMap<>();
        for (String profile : AcceptanceMatrix.DIFFERENTIAL_PROFILES) {
            LabWorkspaceSupport.BuiltHostInfo built = LabWorkspaceSupport.buildSpringHostCold(
                ctx.kordaRoot(), ctx.manifest(), ctx.runDir(), ctx.attemptDir(), mirror.baseUri(), profile);
            assertEquals(coreJarSha, built.coreSha256());
            assertEquals(springJarSha, built.springSha256());
            try (LabWorkspaceSupport.ManagedHost javaHost = LabWorkspaceSupport.ManagedHost.startJavaHost(
                    ctx.manifest(), built, ctx.attemptDir(), built.unsecuredClasspath(), List.of(), null,
                    "java-" + profile)) {
                List<ObservationEvent> candEvents = runRawLive(javaHost, profile);
                // RawProbes closes its SSE socket without a Hub Close frame, so clientTimeout (30 s) + 5 s allowance applies.
                long activeAfter = awaitZeroActiveConnections(javaHost,
                    lab.bootstrap.ProcessLauncher.protocolTimeoutDeadline(Duration.ofSeconds(30)));
                if (activeAfter != 0L) {
                    throw new AssertionError(profile + " host retained active connections=" + activeAfter
                        + ": " + javaHost.observations().get("activeConnections"));
                }
                long stopMs = javaHost.shutdownGracefullyAndVerifyExit();
                DifferentialComparator.PeerProvenance candProv = new DifferentialComparator.PeerProvenance(
                    javaHost.readiness().role(), javaHost.readiness().profile(),
                    javaHost.pid(), javaHost.pid(),
                    javaHost.readiness().challenge(), javaHost.readiness().challenge(),
                    javaHost.readiness().runtimeVersions().get("java"), ctx.manifest().tools().java(),
                    javaHost.readiness().libraryHashes().get("signalr"), coreJarSha,
                    javaHost.readiness().libraryHashes().get("signalr-spring"), springJarSha,
                    0, activeAfter, 0, stopMs);

                DifferentialComparator.ComparisonVerdict verdict = DifferentialComparator.compare(
                    matrix.expectedRawLiveSteps(), refProv, refEvents, candProv, candEvents,
                    Set.of(
                        DifferentialComparator.DEV_07,
                        DifferentialComparator.NORMALIZE_JSON_UNICODE_ESCAPING,
                        DifferentialComparator.NORMALIZE_RANDOM_CONN_ID));
                assertTrue(verdict.passed(), () -> "Raw live differential failed for " + profile + ": " + verdict);
                hostVerdicts.put(profile, "PASS");
            }
        }
        assertEquals(0, mirror.kordaUpstreamForwardedCount());
        EVIDENCE.put("rawLiveComparisons", hostVerdicts);
    }

    /**
     * Confirms all nine independent raw mutations, including write ownership and foreign-token rejection,
     * before accepting the raw peer's untouched control. Neither transport property is a wire-vector field.
     *
     * @param checks ordered raw-peer control results
     * @return number of rejected mutations, excluding the final clean pass
     */
    static long verifyRawControls(List<?> checks) {
        List<String> defects = List.of("MISSING_VECTOR", "DUPLICATE_VECTOR_KEY", "SHA256_MISMATCH",
            "FRAMING_OFFSET_MISMATCH", "NULL_VS_ABSENT_COMPLETION", "REVERSED_STREAM_ITEMS",
            "WRONG_WRITE_RELEASE", "ACCEPTED_FOREIGN_TOKEN", "MISSING_READ_MARKED_PASSED");
        assertEquals(defects.size() + 1, checks.size());
        for (int i = 0; i < defects.size(); i++) {
            String prefix = "SR-P12 negative control rejected as expected: " + defects.get(i) + " (";
            assertTrue(((String) checks.get(i)).startsWith(prefix), "Expected " + defects.get(i));
        }
        assertEquals("SR-P12 clean untouched control passed", checks.getLast());
        return checks.size() - 1L;
    }

    /**
     * Projects the reviewed fixture onto the fields exposed by the Microsoft Codec. Wire digests cover
     * fields such as invocation headers and argument bytes that Codec reports only in aggregate.
     *
     * @param vector frozen entry from {@code wire-f-cases.json}
     * @return protocol expectation independent of the sealed Java encoder and the live Codec process
     */
    static VectorObservation expectedVector(Map<String, Object> vector) {
        Map<?, ?> fields = (Map<?, ?>) vector.get("semanticFields");
        Map<String, Object> message = new TreeMap<>();
        message.put("class", vector.get("messageType") + "Message");
        message.put("type", fields.get("type"));
        for (String field : List.of("invocationId", "target", "item", "allowReconnect", "sequenceId")) {
            if (fields.containsKey(field)) {
                message.put(field, fields.get(field));
            }
        }
        if (fields.containsKey("arguments")) {
            message.put("argumentCount", ((List<?>) fields.get("arguments")).size());
            message.put("streamIdCount", fields.get("streamIds") instanceof List<?> ids ? ids.size() : 0);
        }
        if (fields.containsKey("errorPresent")) {
            message.put("error", fields.get("error"));
        }
        String kind = "none";
        if (fields.containsKey("completionKind")) {
            message.put("hasResult", fields.get("resultPresent"));
            message.put("result", fields.get("result"));
            kind = switch ((String) fields.get("completionKind")) {
                case "result" -> fields.get("result") == null ? "null" : "value";
                case "void" -> "void";
                case "error" -> "error";
                default -> throw new AssertionError("Unknown completion in " + vector.get("sourceKey"));
            };
        }
        List<String> items = Boolean.TRUE.equals(fields.get("itemPresent"))
            ? List.of(JsonStrict.stringify(fields.get("item"))) : List.of();
        return new VectorObservation((String) vector.get("sourceKey"), (String) vector.get("variant"),
            (String) vector.get("framedSha256"), Math.toIntExact((Long) vector.get("expectedConsumedLength")),
            kind, items, null, 0, true, true, JsonStrict.stringify(message));
    }

    /**
     * Reads the independent decoder's message, preserving explicit nulls and its actual consumed offset.
     *
     * @param key Java probe case and codec key
     * @param codec decoder selected on the Codec command line
     * @param hex framed bytes emitted by the sealed Java encoder
     * @param decoded parsed stdout from the Microsoft Codec process
     * @return observation constructed without consulting the frozen expectation
     */
    static VectorObservation decodedVector(String key, String codec, String hex, Map<String, Object> decoded) {
        Map<String, Object> message = new TreeMap<>();
        ((Map<?, ?>) decoded.get("message")).forEach((name, value) -> message.put((String) name, value));
        assertEquals(decoded.get("messageType"), message.get("class"), key);
        String kind = "none";
        if (Long.valueOf(3).equals(message.get("type"))) {
            if (message.get("error") != null) {
                kind = "error";
            } else if (Boolean.TRUE.equals(message.get("hasResult"))) {
                kind = message.get("result") == null ? "null" : "value";
            } else {
                kind = "void";
            }
        }
        List<String> items = message.containsKey("item") ? List.of(JsonStrict.stringify(message.get("item"))) : List.of();
        boolean passed = Boolean.TRUE.equals(decoded.get("parsed")) && decoded.get("error") == null
            && Long.valueOf(0).equals(decoded.get("remainingBytes"));
        return new VectorObservation("design/wire-cases.md::" + key, codec,
            DigestSets.sha256Hex(HexFormat.of().parseHex(hex)), Math.toIntExact((Long) decoded.get("consumedBytes")),
            kind, items, null, 0, true, passed, JsonStrict.stringify(message));
    }

    /** Checks the untouched output before and after corrupting separate copies of the 32 actual decoder reports. */
    @Test
    @Order(4)
    void srP12MutationsFailAgainstLiveVerifiedVectorBundle() {
        List<VectorObservation> expected = fVectors.stream().map(ProtocolQualificationSuiteTest::expectedVector).toList();
        List<String> verified = verifyCodecControls(expected, List.copyOf(CODEC_OBSERVATIONS));
        EVIDENCE.put("srP12LiveMutations", verified);
        EVIDENCE.put("srP12LiveMutationsVerified", (long) verified.size());
    }

    /**
     * Corrupts one property at a time, including exchanging F07 and F09 completion shapes and reversing the
     * F04 and F05 stream items. Retains the original observations so a clean replay must still pass.
     *
     * @param expected frozen wire expectations
     * @param observed actual sealed Java frames and independent Microsoft reads
     * @return exact defect codes observed in order
     */
    static List<String> verifyCodecControls(List<VectorObservation> expected, List<VectorObservation> observed) {
        var clean = ProtocolVerdictEvaluator.evaluate(expected, observed);
        assertTrue(clean.passed(), clean::toString);
        List<String> verified = new ArrayList<>();
        for (DefectCode defect : List.of(DefectCode.EMPTY_INVENTORY, DefectCode.MISSING_VECTOR,
                DefectCode.DUPLICATE_VECTOR_KEY, DefectCode.UNEXPECTED_VECTOR, DefectCode.VECTOR_SHA256_MISMATCH,
                DefectCode.FRAMING_OFFSET_MISMATCH, DefectCode.NULL_VS_VOID_COMPLETION_MISMATCH,
                DefectCode.STREAM_ITEM_ORDER_MISMATCH, DefectCode.MISSING_READ_MARKED_PASSED,
                DefectCode.VECTOR_NOT_PASSED, DefectCode.CROSS_CODEC_DISAGREEMENT)) {
            List<VectorObservation> corrupted = new ArrayList<>(observed);
            switch (defect) {
                case EMPTY_INVENTORY -> corrupted.clear();
                case MISSING_VECTOR -> corrupted.removeFirst();
                case DUPLICATE_VECTOR_KEY -> corrupted.set(1, corrupted.getFirst());
                case UNEXPECTED_VECTOR -> corrupted.add(mutate(corrupted.getFirst(), defect, null));
                case NULL_VS_VOID_COMPLETION_MISMATCH -> swapEvidence(corrupted, defect, "F07", "F09");
                case STREAM_ITEM_ORDER_MISMATCH -> swapEvidence(corrupted, defect, "F04", "F05");
                default -> corrupted.set(0, mutate(corrupted.getFirst(), defect, null));
            }
            var verdict = ProtocolVerdictEvaluator.evaluate(expected, corrupted);
            assertFalse(verdict.passed(), defect.name());
            assertEquals(defect, verdict.defectCode(), verdict::toString);
            verified.add(verdict.defectCode().name());
        }
        var replay = ProtocolVerdictEvaluator.evaluate(expected, observed);
        assertTrue(replay.passed(), replay::toString);
        return List.copyOf(verified);
    }

    /**
     * Swaps only the relevant evidence between two real JSON reports, leaving vector identities intact.
     *
     * @param rows mutable copy of the observed reports
     * @param defect completion-shape or stream-order control
     * @param first first case identifier
     * @param second second case identifier
     */
    private static void swapEvidence(List<VectorObservation> rows, DefectCode defect, String first, String second) {
        List<String> keys = rows.stream().map(VectorObservation::key).toList();
        int a = keys.indexOf("design/wire-cases.md::" + first + "::json");
        int b = keys.indexOf("design/wire-cases.md::" + second + "::json");
        VectorObservation left = rows.get(a);
        VectorObservation right = rows.get(b);
        rows.set(a, mutate(left, defect, right));
        rows.set(b, mutate(right, defect, left));
    }

    /**
     * Creates one targeted corruption without changing unrelated observations.
     *
     * @param row observed vector
     * @param defect intended negative control
     * @param other counterpart for stream and completion swaps, otherwise null
     * @return copy with one field changed
     */
    private static VectorObservation mutate(VectorObservation row, DefectCode defect, VectorObservation other) {
        return new VectorObservation(
            defect == DefectCode.UNEXPECTED_VECTOR ? "design/wire-cases.md::F99::json" : row.key(),
            row.codec(),
            defect == DefectCode.VECTOR_SHA256_MISMATCH ? "f".repeat(64) : row.sha256(),
            defect == DefectCode.FRAMING_OFFSET_MISMATCH ? row.consumedOffset() - 1 : row.consumedOffset(),
            defect == DefectCode.NULL_VS_VOID_COMPLETION_MISMATCH ? other.completionKind() : row.completionKind(),
            defect == DefectCode.STREAM_ITEM_ORDER_MISMATCH ? other.streamItems() : row.streamItems(),
            row.leaseOwner(), row.foreignTokenHttpStatus(),
            defect != DefectCode.MISSING_READ_MARKED_PASSED && row.readExecuted(),
            defect != DefectCode.VECTOR_NOT_PASSED && row.markedPassed(),
            defect == DefectCode.CROSS_CODEC_DISAGREEMENT ? "{}" : row.semanticFingerprint());
    }

    /**
     * Runs {@code RawPeerCli --mode live} against a live challenged host and validates its 8-suite,
     * 58-check, 23-observation JSONL output with {@link ObservationEvent}.
     *
     * @param host live host handle
     * @param profile target profile label
     * @return parsed 23-event observation stream
     * @throws IOException if execution or observation reading fails
     */
    private static List<ObservationEvent> runRawLive(LabWorkspaceSupport.ManagedHost host, String profile)
            throws IOException {
        String attempt = UUID.randomUUID().toString();
        Path logDir = ctx.attemptDir().resolve("logs/raw-live-" + profile);
        Path obsPath = logDir.resolve("observations.jsonl");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        LabWorkspaceSupport.CommandResult res = LabWorkspaceSupport.runCommandChecked(
            List.of(javaBin, "-Djava.util.concurrent.ForkJoinPool.common.parallelism=2",
                "-cp", rawClassesDir.toString(), "lab.raw.RawPeerCli",
                "--mode", "live",
                "--base-url", host.baseUrl(),
                "--control-token-file", host.controlTokenFile().toString(),
                "--output", obsPath.toString(),
                "--run-id", ctx.manifest().runId(),
                "--attempt", attempt,
                "--profile", profile),
            ctx.attemptDir(), toolEnv, logDir, Duration.ofMinutes(2));

        Map<String, Object> summary = JsonStrict.parseObject(res.stdout().trim());
        assertEquals(Boolean.TRUE, summary.get("ok"));
        assertEquals("live", summary.get("mode"));
        assertEquals(ctx.manifest().runId(), summary.get("runId"));
        assertEquals(attempt, summary.get("attempt"));
        assertEquals(58L, summary.get("totalChecks"));
        assertEquals(23L, summary.get("observationCount"));
        assertEquals(DigestSets.sha256Hex(obsPath), summary.get("observationStreamSha256"));

        Map<String, Integer> remainingSuites = new HashMap<>(matrix.rawLiveSuiteChecks());
        for (Object item : (List<?>) summary.get("suites")) {
            Map<?, ?> suite = (Map<?, ?>) item;
            assertEquals(Boolean.TRUE, suite.get("passed"));
            Integer expectedChecks = remainingSuites.remove(suite.get("suite"));
            assertTrue(expectedChecks != null, "Unexpected or duplicate raw suite: " + suite.get("suite"));
            assertEquals(expectedChecks.longValue(), suite.get("checksExecuted"));
        }
        assertTrue(remainingSuites.isEmpty(), "Missing raw suites: " + remainingSuites.keySet());

        List<ObservationEvent> events = ObservationEvent.readDriverStream(
            obsPath, ctx.manifest().runId(), attempt, profile, "raw-peer");
        AcceptanceMatrix.requireExactSetEquality("raw-live-" + profile, matrix.expectedRawLiveSteps(),
            events.stream().map(ObservationEvent::stepKey).toList());
        return events;
    }

    /**
     * Loads the 32 reviewed {@code F01}–{@code F16} entries from {@code vectors/wire-f-cases.json}.
     *
     * @param file path to {@code wire-f-cases.json}
     * @return list of 32 vector maps
     * @throws IOException if reading fails
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loadWireFVectors(Path file) throws IOException {
        Map<String, Object> root = JsonStrict.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        List<Object> cases = (List<Object>) root.get("cases");
        List<Map<String, Object>> out = new ArrayList<>(cases.size());
        for (Object c : cases) {
            out.add((Map<String, Object>) c);
        }
        assertEquals(32, out.size());
        return out;
    }

    /**
     * Downloads an external probe dependency strictly through the run-private loopback Central mirror.
     *
     * @param mirrorUri loopback mirror base URI
     * @param repoPath leading-slash Maven path
     * @param dest target JAR path inside the attempt directory
     * @return written JAR path
     * @throws IOException if download or write fails
     * @throws InterruptedException if interrupted
     */
    private static Path downloadViaMirror(URI mirrorUri, String repoPath, Path dest)
            throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(URI.create(mirrorUri + repoPath)).timeout(Duration.ofSeconds(30)).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, resp.statusCode(), "Failed downloading " + repoPath + " via mirror");
        Files.write(dest, resp.body());
        return dest;
    }

    /**
     * Polls {@code GET /__lab/observations} until active connections drain to zero or {@code timeout} expires.
     *
     * @param host live host handle
     * @param timeout maximum monotonic drain wait
     * @return final observed active connection count
     * @throws IOException if querying observations fails
     * @throws InterruptedException if interrupted while polling
     */
    private static long awaitZeroActiveConnections(LabWorkspaceSupport.ManagedHost host, Duration timeout)
            throws IOException, InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        long count = host.activeConnectionCount();
        while (count != 0L && System.nanoTime() < end) {
            Thread.sleep(50);
            count = host.activeConnectionCount();
        }
        return count;
    }
}
