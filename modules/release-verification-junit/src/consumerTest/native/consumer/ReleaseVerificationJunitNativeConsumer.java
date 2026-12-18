package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.junit.ReleaseScenario;
import io.github.izuloom.korda.release.junit.ScenarioDiscovery;
import io.github.izuloom.korda.release.junit.ScenarioManifest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Positive GraalVM Native Image consumer (R15) executing two {@link ReleaseScenario} methods via
 * JUnit Platform Launcher 6.1.3 and comparing native executed descriptors, operation counts, and
 * evidence files against the sealed manifest.
 */
public final class ReleaseVerificationJunitNativeConsumer {

    private static final String TARGET = "linux-x64";
    private static final String ID_ROUNDTRIP = "bytes.roundtrip";
    private static final String ID_CHECKSUM = "bytes.checksum";
    private static final String ENV_DIGEST = "3".repeat(64);
    private static final String TOOL_VERSION = "junit-native-1.0";

    /** Prevents instantiation of this native entry point. */
    private ReleaseVerificationJunitNativeConsumer() {}

    /**
     * Executes both registered {@link ReleaseScenario} methods through JUnit 6 and verifies
     * descriptor parity, operation counts, and sealed evidence output.
     *
     * @param args unused command-line arguments
     * @throws Exception if discovery, execution, or evidence checks fail
     */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("korda-rvj-native-").toRealPath();
        try {
            Path payloadRoot = Files.createDirectories(root.resolve("payload"));
            Path sample = payloadRoot.resolve("x/a/1/a-1.jar");
            Files.createDirectories(sample.getParent());
            byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
            Files.write(sample, data);
            CandidateSet cand =
                    CandidateSet.manifest(
                            "rel-native",
                            "c".repeat(40),
                            payloadRoot,
                            List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, sha256(data))));

            Path workerRoot = Files.createDirectories(root.resolve("worker"));
            Path outputDir = Files.createDirectories(workerRoot.resolve("out"));
            Files.createDirectories(outputDir.resolve("runner"));
            Files.createDirectories(workerRoot.resolve("fixtures"));
            Path planFile = workerRoot.resolve("plan.json");
            Path idFile = workerRoot.resolve("identity.json");

            Launcher launcher = LauncherFactory.create();
            LauncherDiscoveryRequest req =
                    LauncherDiscoveryRequestBuilder.request()
                            .selectors(
                                    DiscoverySelectors.selectMethod(
                                            NativeSuite.class, "roundtrip", ReleaseContext.class.getName()),
                                    DiscoverySelectors.selectMethod(
                                            NativeSuite.class, "checksum", ReleaseContext.class.getName()))
                            .filters(TagFilter.includeTags("release"))
                            .configurationParameter("junit.jupiter.extensions.store.close.autocloseable.enabled", "true")
                            .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                            .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                            .configurationParameter("korda.release.output", outputDir.toAbsolutePath().toString())
                            .build();

            TestPlan testPlan = launcher.discover(req);
            Set<String> required = Set.of(ID_ROUNDTRIP, ID_CHECKSUM);
            ScenarioManifest manifest = ScenarioDiscovery.inspect(testPlan, required);

            String expectedRoundtripDesc =
                    NativeSuite.class.getName()
                            + "#roundtrip(Lio/github/izuloom/korda/release/ReleaseContext;)V";
            String expectedChecksumDesc =
                    NativeSuite.class.getName()
                            + "#checksum(Lio/github/izuloom/korda/release/ReleaseContext;)V";
            if (!expectedRoundtripDesc.equals(manifest.methodsById().get(ID_ROUNDTRIP))
                    || !expectedChecksumDesc.equals(manifest.methodsById().get(ID_CHECKSUM))) {
                throw new IllegalStateException("Manifest descriptor mismatch: " + manifest.methodsById());
            }

            ScenarioKey keyChecksum = new ScenarioKey(ID_CHECKSUM, TARGET);
            ScenarioKey keyRoundtrip = new ScenarioKey(ID_ROUNDTRIP, TARGET);
            Settings floor4 = countFloor(4L);
            Settings floor8 = countFloor(8L);
            List<ScenarioKey> sortedKeys = List.of(keyChecksum, keyRoundtrip);
            Map<ScenarioKey, Settings> floors = new LinkedHashMap<>();
            floors.put(keyChecksum, floor4);
            floors.put(keyRoundtrip, floor8);
            String policyPayload = buildPolicyPayload(sortedKeys, floors);
            Policy policy =
                    new Policy(
                            sha256(policyPayload.getBytes(StandardCharsets.UTF_8)),
                            Set.copyOf(sortedKeys),
                            floors,
                            Set.of("scenario"),
                            Duration.ofMinutes(1),
                            1);
            Settings defaults =
                    new Settings(
                            Mode.COUNT,
                            Level.NORMAL,
                            OptionalLong.empty(),
                            Optional.empty(),
                            1,
                            OptionalInt.empty(),
                            0,
                            Duration.ofSeconds(30),
                            Duration.ofMinutes(30),
                            0L,
                            Set.of());
            ReleasePlan plan =
                    ReleasePlan.resolve(
                            policy,
                            defaults,
                            Map.of(
                                    keyChecksum, Map.of("iterations", "4"),
                                    keyRoundtrip, Map.of("iterations", "8")),
                            Map.of(),
                            Map.of());
            Identity identity =
                    new Identity(
                            cand.releaseId(),
                            cand.commit(),
                            "tag1",
                            "p1",
                            "j1",
                            1,
                            cand.digest(),
                            policy.digest(),
                            plan.planDigest());

            writeLaunchFiles(planFile, idFile, policy, policyPayload, plan, identity, manifest);

            List<String> executedUniqueIds = new ArrayList<>();
            AtomicInteger passed = new AtomicInteger();
            NativeSuite.OP_COUNTER.set(0);
            launcher.execute(
                    testPlan,
                    new TestExecutionListener() {
                        /**
                         * Captures started test leaf unique IDs.
                         *
                         * @param id started test identifier
                         */
                        @Override
                        public void executionStarted(TestIdentifier id) {
                            if (id.isTest()) {
                                executedUniqueIds.add(id.getUniqueId());
                            }
                        }

                        /**
                         * Records passing test leaf completions.
                         *
                         * @param id finished test identifier
                         * @param result terminal execution result
                         */
                        @Override
                        public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                            if (id.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                                passed.incrementAndGet();
                            }
                        }
                    });

            if (executedUniqueIds.size() != 2 || passed.get() != 2 || NativeSuite.OP_COUNTER.get() != 12) {
                throw new IllegalStateException(
                        "Native execution mismatch: leaves="
                                + executedUniqueIds.size()
                                + " passed="
                                + passed.get()
                                + " ops="
                                + NativeSuite.OP_COUNTER.get());
            }
            for (String uid : executedUniqueIds) {
                Path ev = outputDir.resolve(sha256(uid.getBytes(StandardCharsets.UTF_8)) + ".json");
                if (!Files.isRegularFile(ev)) {
                    throw new IllegalStateException("Missing native evidence file: " + ev);
                }
                String text = Files.readString(ev, StandardCharsets.UTF_8);
                if (!text.contains("\"verdict\":\"PASS\"")) {
                    throw new IllegalStateException("Native evidence not PASS: " + text);
                }
            }
            System.out.println("R15_NATIVE_PASS ops=" + NativeSuite.OP_COUNTER.get()
                    + " imageCode=" + System.getProperty("org.graalvm.nativeimage.imagecode", "jvm"));
        } finally {
            deleteRecursively(root);
        }
    }

    /** Application-owned release test suite explicitly registered for Native Image reflection. */
    public static final class NativeSuite {
        static final AtomicInteger OP_COUNTER = new AtomicInteger();

        /** Creates a native suite instance. */
        public NativeSuite() {}

        /**
         * Verifies decimal seed round-trip across 8 operations.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = ID_ROUNDTRIP, iterations = 8)
        public void roundtrip(ReleaseContext ctx) {
            ctx.verifyEach(
                    op -> {
                        OP_COUNTER.incrementAndGet();
                        if (op.seed() != Long.parseLong(Long.toString(op.seed()))) {
                            throw new AssertionError("Seed round-trip mismatch");
                        }
                    });
        }

        /**
         * Verifies deterministic SHA-256 hashing across 4 operations.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = ID_CHECKSUM, iterations = 4)
        public void checksum(ReleaseContext ctx) {
            ctx.verifyEach(
                    op -> {
                        OP_COUNTER.incrementAndGet();
                        String hex = sha256(Long.toString(op.seed()).getBytes(StandardCharsets.UTF_8));
                        if (hex.length() != 64) {
                            throw new AssertionError("Unexpected digest length");
                        }
                    });
        }
    }

    /**
     * Constructs a COUNT-mode floor {@link Settings} record for {@code iterations}.
     *
     * @param iterations required operation count
     * @return floor settings
     */
    private static Settings countFloor(long iterations) {
        return new Settings(
                Mode.COUNT,
                Level.NORMAL,
                OptionalLong.of(iterations),
                Optional.empty(),
                1,
                OptionalInt.empty(),
                0,
                Duration.ofSeconds(30),
                Duration.ofMinutes(30),
                0L,
                Set.of());
    }

    /**
     * Builds the canonical five-field policy payload JSON string.
     *
     * @param keys sorted scenario keys
     * @param floors map from scenario key to floor settings
     * @return canonical policy payload JSON
     */
    private static String buildPolicyPayload(List<ScenarioKey> keys, Map<ScenarioKey, Settings> floors) {
        StringBuilder req = new StringBuilder("[");
        StringBuilder fl = new StringBuilder("[");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                req.append(',');
                fl.append(',');
            }
            ScenarioKey k = keys.get(i);
            String kJson = "{\"id\":\"" + k.id() + "\",\"target\":\"" + k.target() + "\"}";
            req.append(kJson);
            fl.append("{\"key\":").append(kJson).append(",\"value\":").append(settingsJson(floors.get(k))).append('}');
        }
        req.append(']');
        fl.append(']');
        return "{\"required\":" + req + ",\"floors\":" + fl
                + ",\"requiredProducers\":[\"scenario\"],\"maxAge\":\"PT1M\",\"maxWorkers\":1}";
    }

    /**
     * Writes the launch plan and identity JSON files for native execution.
     *
     * @param planFile plan file path
     * @param idFile identity file path
     * @param policy validated policy
     * @param policyPayload canonical policy payload JSON
     * @param plan validated release plan
     * @param identity execution identity
     * @param manifest validated scenario manifest
     * @throws IOException if writing fails
     */
    private static void writeLaunchFiles(
            Path planFile,
            Path idFile,
            Policy policy,
            String policyPayload,
            ReleasePlan plan,
            Identity identity,
            ScenarioManifest manifest)
            throws IOException {
        StringBuilder scenariosJson = new StringBuilder("[");
        for (int i = 0; i < plan.scenarios().size(); i++) {
            if (i > 0) {
                scenariosJson.append(',');
            }
            var r = plan.scenarios().get(i);
            scenariosJson.append("{\"key\":{\"id\":\"").append(r.key().id())
                    .append("\",\"target\":\"").append(r.key().target()).append("\"},\"effective\":")
                    .append(settingsJson(r.effective())).append(",\"origins\":{");
            List<String> okeys = r.origins().keySet().stream().sorted().toList();
            for (int j = 0; j < okeys.size(); j++) {
                if (j > 0) {
                    scenariosJson.append(',');
                }
                scenariosJson.append('"').append(okeys.get(j)).append("\":\"")
                        .append(r.origins().get(okeys.get(j))).append('"');
            }
            scenariosJson.append("}}");
        }
        scenariosJson.append(']');

        StringBuilder methodsJson = new StringBuilder("{");
        StringBuilder reqIdsJson = new StringBuilder("[");
        List<String> sortedIds = manifest.requiredIds().stream().sorted().toList();
        for (int i = 0; i < sortedIds.size(); i++) {
            if (i > 0) {
                methodsJson.append(',');
                reqIdsJson.append(',');
            }
            String id = sortedIds.get(i);
            methodsJson.append('"').append(id).append("\":\"").append(manifest.methodsById().get(id)).append('"');
            reqIdsJson.append('"').append(id).append('"');
        }
        methodsJson.append('}');
        reqIdsJson.append(']');

        String planJson =
                "{\"schemaVersion\":1,\"policy\":{\"digest\":\"" + policy.digest() + "\","
                        + policyPayload.substring(1)
                        + ",\"plan\":{\"scenarios\":" + scenariosJson
                        + ",\"policyDigest\":\"" + plan.policyDigest()
                        + "\",\"planDigest\":\"" + plan.planDigest() + "\"},"
                        + "\"target\":\"" + TARGET + "\","
                        + "\"manifest\":{\"methodsById\":" + methodsJson + ",\"requiredIds\":" + reqIdsJson + "},"
                        + "\"environmentDigest\":\"" + ENV_DIGEST + "\","
                        + "\"toolVersion\":\"" + TOOL_VERSION + "\"}";

        String idJson =
                "{\"releaseId\":\"" + identity.releaseId()
                        + "\",\"commit\":\"" + identity.commit()
                        + "\",\"tag\":\"" + identity.tag()
                        + "\",\"pipeline\":\"" + identity.pipeline()
                        + "\",\"job\":\"" + identity.job()
                        + "\",\"attempt\":" + identity.attempt()
                        + ",\"candidateDigest\":\"" + identity.candidateDigest()
                        + "\",\"policyDigest\":\"" + identity.policyDigest()
                        + "\",\"planDigest\":\"" + identity.planDigest() + "\"}";

        Files.writeString(planFile, planJson, StandardCharsets.UTF_8);
        Files.writeString(idFile, idJson, StandardCharsets.UTF_8);
    }

    /**
     * Serializes a {@link Settings} record in canonical compact JSON.
     *
     * @param s settings value
     * @return compact JSON string
     */
    private static String settingsJson(Settings s) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"mode\":\"").append(s.mode().name())
                .append("\",\"level\":\"").append(s.level().name()).append('"');
        if (s.iterations().isPresent()) {
            sb.append(",\"iterations\":").append(s.iterations().getAsLong());
        }
        if (s.duration().isPresent()) {
            sb.append(",\"duration\":\"").append(s.duration().get()).append('"');
        }
        sb.append(",\"parallelism\":").append(s.parallelism());
        if (s.ratePerSecond().isPresent()) {
            sb.append(",\"ratePerSecond\":").append(s.ratePerSecond().getAsInt());
        }
        sb.append(",\"tolerancePpm\":").append(s.tolerancePpm())
                .append(",\"opTimeout\":\"").append(s.opTimeout())
                .append("\",\"deadline\":\"").append(s.deadline())
                .append("\",\"seed\":").append(s.seed())
                .append(",\"resources\":[]}");
        return sb.toString();
    }

    /**
     * Computes lowercase SHA-256 hex for raw bytes.
     *
     * @param bytes raw bytes
     * @return lowercase 64-hex digest
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Recursively deletes a temporary work tree.
     *
     * @param root directory to remove
     * @throws IOException if cleanup fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }
}
