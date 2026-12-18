package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Decision;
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
import java.util.HexFormat;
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
 * Standalone external consumer verifying one-pass JUnit 6.1.3 discovery, manifest validation,
 * {@link ReleaseScenario} execution, and isolated worker evidence emission.
 */
public final class ReleaseVerificationJunitConsumer {

    private static final String TARGET = "linux-x64";
    private static final String SCENARIO_ID = "bytes.roundtrip";
    private static final String ENV_DIGEST = "1".repeat(64);
    private static final String TOOL_VERSION = "junit-consumer-1.0";

    /** Prevents instantiation of this standalone consumer entry point. */
    private ReleaseVerificationJunitConsumer() {}

    /**
     * Executes a complete one-pass discovery and execution check using the public
     * {@code release-verification-junit} and {@code release-verification} APIs.
     *
     * @param args unused command-line arguments
     * @throws Exception if discovery, execution, or evidence verification fails
     */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("korda-rvj-consumer-").toRealPath();
        try {
            Path payloadRoot = Files.createDirectories(root.resolve("payload"));
            Path sampleFile = payloadRoot.resolve("x/a/1/a-1.jar");
            Files.createDirectories(sampleFile.getParent());
            byte[] sampleBytes = "abc".getBytes(StandardCharsets.UTF_8);
            Files.write(sampleFile, sampleBytes);
            String sampleSha = sha256(sampleBytes);
            CandidateSet candidate =
                    CandidateSet.manifest(
                            "rel-consumer",
                            "a".repeat(40),
                            payloadRoot,
                            List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, sampleSha)));

            ScenarioKey key = new ScenarioKey(SCENARIO_ID, TARGET);
            Settings floor =
                    new Settings(
                            Mode.COUNT,
                            Level.NORMAL,
                            OptionalLong.of(8L),
                            Optional.empty(),
                            1,
                            OptionalInt.empty(),
                            0,
                            Duration.ofSeconds(30),
                            Duration.ofMinutes(30),
                            0L,
                            Set.of());
            String policyDigest = computePolicyDigest(key, floor);
            Policy policy =
                    new Policy(
                            policyDigest,
                            Set.of(key),
                            Map.of(key, floor),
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
                            Map.of(key, Map.of("iterations", "8")),
                            Map.of(),
                            Map.of());
            Identity identity =
                    new Identity(
                            candidate.releaseId(),
                            candidate.commit(),
                            "tag1",
                            "p1",
                            "j1",
                            1,
                            candidate.digest(),
                            policy.digest(),
                            plan.planDigest());

            Path workerRoot = Files.createDirectories(root.resolve("worker"));
            Path outputDir = Files.createDirectories(workerRoot.resolve("out"));
            Files.createDirectories(outputDir.resolve("runner"));
            Files.createDirectories(workerRoot.resolve("fixtures"));
            Path planFile = workerRoot.resolve("plan.json");
            Path idFile = workerRoot.resolve("identity.json");

            Launcher launcher = LauncherFactory.create();
            LauncherDiscoveryRequest discoverReq =
                    LauncherDiscoveryRequestBuilder.request()
                            .selectors(DiscoverySelectors.selectClass(SampleSuite.class))
                            .filters(TagFilter.includeTags("release"))
                            .configurationParameter("junit.jupiter.extensions.store.close.autocloseable.enabled", "true")
                            .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                            .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                            .configurationParameter("korda.release.output", outputDir.toAbsolutePath().toString())
                            .build();

            TestPlan testPlan = launcher.discover(discoverReq);
            ScenarioManifest manifest = ScenarioDiscovery.inspect(testPlan, Set.of(SCENARIO_ID));
            if (!manifest.requiredIds().equals(Set.of(SCENARIO_ID))) {
                throw new IllegalStateException("Unexpected manifest requiredIds: " + manifest.requiredIds());
            }

            Files.writeString(planFile, buildLaunchPlanJson(policy, plan, manifest), StandardCharsets.UTF_8);
            Files.writeString(idFile, buildIdentityJson(identity), StandardCharsets.UTF_8);

            AtomicInteger started = new AtomicInteger();
            AtomicInteger succeeded = new AtomicInteger();
            String[] uniqueIdHolder = new String[1];
            TestExecutionListener listener =
                    new TestExecutionListener() {
                        /**
                         * Tracks test leaf starts and captures the executed unique ID.
                         *
                         * @param testIdentifier started test identifier
                         */
                        @Override
                        public void executionStarted(TestIdentifier testIdentifier) {
                            if (testIdentifier.isTest()) {
                                started.incrementAndGet();
                                uniqueIdHolder[0] = testIdentifier.getUniqueId();
                            }
                        }

                        /**
                         * Counts successful test leaf completions.
                         *
                         * @param testIdentifier finished test identifier
                         * @param result terminal execution result
                         */
                        @Override
                        public void executionFinished(
                                TestIdentifier testIdentifier, TestExecutionResult result) {
                            if (testIdentifier.isTest()
                                    && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                                succeeded.incrementAndGet();
                            }
                        }
                    };

            SampleSuite.ORDINARY_CALLS.set(0);
            launcher.execute(testPlan, listener);

            if (started.get() != 1 || succeeded.get() != 1 || SampleSuite.ORDINARY_CALLS.get() != 0) {
                throw new IllegalStateException(
                        "Unexpected execution counts: started="
                                + started.get()
                                + " succeeded="
                                + succeeded.get()
                                + " ordinary="
                                + SampleSuite.ORDINARY_CALLS.get());
            }
            Path evidenceFile = outputDir.resolve(sha256(uniqueIdHolder[0].getBytes(StandardCharsets.UTF_8)) + ".json");
            if (!Files.isRegularFile(evidenceFile)) {
                throw new IllegalStateException("Missing worker evidence file: " + evidenceFile);
            }
            String json = Files.readString(evidenceFile, StandardCharsets.UTF_8);
            if (!json.contains("\"verdict\":\"PASS\"") || !json.contains("\"succeeded\":8")) {
                throw new IllegalStateException("Unexpected evidence JSON: " + json);
            }
            Decision ignored = new Decision(io.github.izuloom.korda.release.Verdict.PASS, List.of(), sha256("[]".getBytes(StandardCharsets.UTF_8)));
            if (ignored.verdict() != io.github.izuloom.korda.release.Verdict.PASS) {
                throw new IllegalStateException("Unreachable decision check");
            }
        } finally {
            deleteRecursively(root);
        }
    }

    /**
     * Sample JUnit 6 fixture combining one {@link ReleaseScenario} method with an untagged ordinary
     * test that must remain unexecuted under release filtering.
     */
    public static final class SampleSuite {
        static final AtomicInteger ORDINARY_CALLS = new AtomicInteger();

        /** Creates a new sample suite instance. */
        public SampleSuite() {}

        /**
         * Verifies deterministic round-trip decimal formatting for every operation seed.
         *
         * @param ctx managed release verification context
         */
        @ReleaseScenario(id = SCENARIO_ID, iterations = 8)
        public void roundtrip(ReleaseContext ctx) {
            ctx.verifyEach(
                    op -> {
                        if (op.seed() != Long.parseLong(Long.toString(op.seed()))) {
                            throw new AssertionError("Seed round-trip mismatch");
                        }
                    });
        }

        /**
         * Ordinary untagged test excluded by release tag filtering.
         */
        @org.junit.jupiter.api.Test
        public void ordinaryTestMustNotRun() {
            ORDINARY_CALLS.incrementAndGet();
            throw new AssertionError("Ordinary test must not execute during release verification");
        }
    }

    /**
     * Computes lowercase SHA-256 hex for raw bytes.
     *
     * @param bytes raw input bytes
     * @return lowercase 64-hex SHA-256 string
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Computes the canonical policy payload SHA-256 for a single-key scenario policy.
     *
     * @param key scenario key
     * @param floor floor settings
     * @return lowercase 64-hex policy digest
     * @throws Exception if SHA-256 is unavailable
     */
    private static String computePolicyDigest(ScenarioKey key, Settings floor) throws Exception {
        String json =
                "{\"required\":[{\"id\":\"" + key.id() + "\",\"target\":\"" + key.target() + "\"}],"
                        + "\"floors\":[{\"key\":{\"id\":\"" + key.id() + "\",\"target\":\"" + key.target() + "\"},"
                        + "\"value\":" + settingsJson(floor) + "}],"
                        + "\"requiredProducers\":[\"scenario\"],"
                        + "\"maxAge\":\"PT1M\",\"maxWorkers\":1}";
        return sha256(json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Renders a {@link Settings} record in canonical compact JSON.
     *
     * @param s settings value
     * @return canonical JSON string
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
     * Serializes the {@code korda.release.plan} JSON envelope.
     *
     * @param policy validated policy
     * @param plan validated release plan
     * @param manifest validated scenario manifest
     * @return canonical compact JSON string
     */
    private static String buildLaunchPlanJson(
            Policy policy, ReleasePlan plan, ScenarioManifest manifest) {
        ScenarioKey key = policy.required().iterator().next();
        Settings floor = policy.floors().get(key);
        var resolved = plan.scenarios().get(0);
        StringBuilder origins = new StringBuilder("{");
        List<String> originKeys = resolved.origins().keySet().stream().sorted().toList();
        for (int i = 0; i < originKeys.size(); i++) {
            if (i > 0) {
                origins.append(',');
            }
            String k = originKeys.get(i);
            origins.append('"').append(k).append("\":\"").append(resolved.origins().get(k)).append('"');
        }
        origins.append('}');
        String desc = manifest.methodsById().get(SCENARIO_ID);
        return "{\"schemaVersion\":1,"
                + "\"policy\":{\"digest\":\"" + policy.digest() + "\","
                + "\"required\":[{\"id\":\"" + key.id() + "\",\"target\":\"" + key.target() + "\"}],"
                + "\"floors\":[{\"key\":{\"id\":\"" + key.id() + "\",\"target\":\"" + key.target() + "\"},"
                + "\"value\":" + settingsJson(floor) + "}],"
                + "\"requiredProducers\":[\"scenario\"],\"maxAge\":\"PT1M\",\"maxWorkers\":1},"
                + "\"plan\":{\"scenarios\":[{\"key\":{\"id\":\"" + key.id() + "\",\"target\":\"" + key.target() + "\"},"
                + "\"effective\":" + settingsJson(resolved.effective()) + ",\"origins\":" + origins + "}],"
                + "\"policyDigest\":\"" + plan.policyDigest() + "\",\"planDigest\":\"" + plan.planDigest() + "\"},"
                + "\"target\":\"" + TARGET + "\","
                + "\"manifest\":{\"methodsById\":{\"" + SCENARIO_ID + "\":\"" + desc + "\"},"
                + "\"requiredIds\":[\"" + SCENARIO_ID + "\"]},"
                + "\"environmentDigest\":\"" + ENV_DIGEST + "\","
                + "\"toolVersion\":\"" + TOOL_VERSION + "\"}";
    }

    /**
     * Serializes an {@link Identity} record in canonical compact JSON.
     *
     * @param id execution identity
     * @return canonical JSON string
     */
    private static String buildIdentityJson(Identity id) {
        return "{\"releaseId\":\"" + id.releaseId()
                + "\",\"commit\":\"" + id.commit()
                + "\",\"tag\":\"" + id.tag()
                + "\",\"pipeline\":\"" + id.pipeline()
                + "\",\"job\":\"" + id.job()
                + "\",\"attempt\":" + id.attempt()
                + ",\"candidateDigest\":\"" + id.candidateDigest()
                + "\",\"policyDigest\":\"" + id.policyDigest()
                + "\",\"planDigest\":\"" + id.planDigest() + "\"}";
    }

    /**
     * Deletes a temporary directory tree created during consumer verification.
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
