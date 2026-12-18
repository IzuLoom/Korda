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
import org.junit.jupiter.api.Disabled;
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
 * External integration probe exercising R28, R29, and R37 against the sealed
 * {@code release-verification-junit} candidate and {@code release-verification} upstream.
 */
public final class ReleaseVerificationJunitIntegration {

    private static final String TARGET = "linux-x64";
    private static final String ID_ONE = "bytes.roundtrip";
    private static final String ID_TWO = "bytes.second";
    private static final String ENV_DIGEST = "2".repeat(64);
    private static final String TOOL_VERSION = "junit-integ-1.0";

    /** Prevents instantiation of this integration entry point. */
    private ReleaseVerificationJunitIntegration() {}

    /**
     * Runs R28 disabled-leaf detection, R37 single-use TestPlan enforcement, and full two-scenario
     * passing execution with independent listener reconciliation.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("korda-rvj-integ-").toRealPath();
        try {
            verifyDisabledLeafIncomplete(root.resolve("disabled-run"));
            verifyTwoEnabledScenariosAndOnePass(root.resolve("enabled-run"));
        } finally {
            deleteRecursively(root);
        }
    }

    /**
     * Verifies R28/R37 on a fixture with one enabled release method, one disabled release method,
     * and one ordinary failing test: expects 2 discovered, 1 started, 1 succeeded, 1 skipped, 0
     * ordinary calls, and only 1 evidence file (leaving the two-method target incomplete).
     *
     * @param dir isolated work directory
     * @throws Exception on unexpected failure
     */
    private static void verifyDisabledLeafIncomplete(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path outputDir = Files.createDirectories(dir.resolve("out"));
        Files.createDirectories(outputDir.resolve("runner"));
        Files.createDirectories(dir.resolve("fixtures"));
        Path planFile = dir.resolve("plan.json");
        Path idFile = dir.resolve("identity.json");

        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                buildRequest(DisabledSecondSuite.class, planFile, idFile, outputDir);
        TestPlan plan = launcher.discover(req);
        ScenarioManifest manifest = ScenarioDiscovery.inspect(plan, Set.of(ID_ONE, ID_TWO));
        writeLaunchFiles(dir.resolve("payload"), planFile, idFile, manifest, List.of(ID_ONE, ID_TWO));

        AtomicInteger started = new AtomicInteger();
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        DisabledSecondSuite.ORDINARY_CALLED.set(0);

        launcher.execute(
                plan,
                new TestExecutionListener() {
                    /**
                     * Records test leaf start events.
                     *
                     * @param id started test identifier
                     */
                    @Override
                    public void executionStarted(TestIdentifier id) {
                        if (id.isTest()) {
                            started.incrementAndGet();
                        }
                    }

                    /**
                     * Records test leaf skip events.
                     *
                     * @param id skipped test identifier
                     * @param reason skip reason text
                     */
                    @Override
                    public void executionSkipped(TestIdentifier id, String reason) {
                        if (id.isTest()) {
                            skipped.incrementAndGet();
                        }
                    }

                    /**
                     * Records successful test leaf finishes.
                     *
                     * @param id finished test identifier
                     * @param result terminal execution result
                     */
                    @Override
                    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                        if (id.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                            succeeded.incrementAndGet();
                        }
                    }
                });

        if (manifest.methodsById().size() != 2
                || started.get() != 1
                || succeeded.get() != 1
                || skipped.get() != 1
                || DisabledSecondSuite.ORDINARY_CALLED.get() != 0) {
            throw new IllegalStateException(
                    "R28 disabled mismatch: started="
                            + started.get()
                            + " succeeded="
                            + succeeded.get()
                            + " skipped="
                            + skipped.get());
        }
        long evidenceCount;
        try (var s = Files.list(outputDir)) {
            evidenceCount = s.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        }
        if (evidenceCount != 1L) {
            throw new IllegalStateException("Expected 1 evidence file for 1 started leaf, saw " + evidenceCount);
        }
    }

    /**
     * Verifies R37 with both release methods enabled: expects 2 starts, 2 completions, 2 sealed
     * evidence files, and refuses a second execution of the same {@link TestPlan}.
     *
     * @param dir isolated work directory
     * @throws Exception on unexpected failure
     */
    private static void verifyTwoEnabledScenariosAndOnePass(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path outputDir = Files.createDirectories(dir.resolve("out"));
        Files.createDirectories(outputDir.resolve("runner"));
        Files.createDirectories(dir.resolve("fixtures"));
        Path planFile = dir.resolve("plan.json");
        Path idFile = dir.resolve("identity.json");

        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                buildRequest(BothEnabledSuite.class, planFile, idFile, outputDir);
        TestPlan plan = launcher.discover(req);
        ScenarioManifest manifest = ScenarioDiscovery.inspect(plan, Set.of(ID_ONE, ID_TWO));
        writeLaunchFiles(dir.resolve("payload"), planFile, idFile, manifest, List.of(ID_ONE, ID_TWO));

        List<String> startedIds = new ArrayList<>();
        AtomicInteger succeeded = new AtomicInteger();
        launcher.execute(
                plan,
                new TestExecutionListener() {
                    /**
                     * Captures every started test leaf unique ID.
                     *
                     * @param id started test identifier
                     */
                    @Override
                    public void executionStarted(TestIdentifier id) {
                        if (id.isTest()) {
                            startedIds.add(id.getUniqueId());
                        }
                    }

                    /**
                     * Counts successful test leaf finishes.
                     *
                     * @param id finished test identifier
                     * @param result terminal execution result
                     */
                    @Override
                    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                        if (id.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                            succeeded.incrementAndGet();
                        }
                    }
                });

        if (startedIds.size() != 2 || succeeded.get() != 2) {
            throw new IllegalStateException(
                    "Expected 2 started and 2 succeeded leaves, saw " + startedIds.size() + "/" + succeeded.get());
        }
        for (String uid : startedIds) {
            Path evFile = outputDir.resolve(sha256(uid.getBytes(StandardCharsets.UTF_8)) + ".json");
            if (!Files.isRegularFile(evFile)) {
                throw new IllegalStateException("Missing evidence file for " + uid);
            }
        }
        // R37: reusing the already-executed TestPlan must be refused by JUnit Platform.
        boolean secondRejected = false;
        try {
            launcher.execute(plan);
        } catch (RuntimeException expected) {
            secondRejected = true;
        }
        if (!secondRejected) {
            throw new IllegalStateException("Second execution of the same TestPlan must fail");
        }
    }

    /**
     * Fixture with one enabled release method, one disabled release method, and one failing
     * ordinary test.
     */
    public static final class DisabledSecondSuite {
        static final AtomicInteger ORDINARY_CALLED = new AtomicInteger();

        /** Creates a fixture instance. */
        public DisabledSecondSuite() {}

        /**
         * First enabled scenario.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = ID_ONE, iterations = 4)
        public void first(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /**
         * Second deliberately disabled scenario.
         *
         * @param ctx managed release context
         */
        @Disabled("deliberately disabled for R28")
        @ReleaseScenario(id = ID_TWO, iterations = 4)
        public void second(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /**
         * Ordinary untagged test that must not run under release filtering.
         */
        @org.junit.jupiter.api.Test
        public void ordinaryFailingTest() {
            ORDINARY_CALLED.incrementAndGet();
            throw new AssertionError("Must not run");
        }
    }

    /** Fixture with both required release scenarios enabled. */
    public static final class BothEnabledSuite {
        /** Creates a fixture instance. */
        public BothEnabledSuite() {}

        /**
         * First enabled scenario.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = ID_ONE, iterations = 4)
        public void first(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /**
         * Second enabled scenario.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = ID_TWO, iterations = 4)
        public void second(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }
    }

    /**
     * Builds a release-filtered discovery request wired to the given launch files.
     *
     * @param suiteClass fixture class
     * @param planFile launch plan path
     * @param idFile identity path
     * @param outputDir evidence output directory
     * @return discovery request
     */
    private static LauncherDiscoveryRequest buildRequest(
            Class<?> suiteClass, Path planFile, Path idFile, Path outputDir) {
        return LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(suiteClass))
                .filters(TagFilter.includeTags("release"))
                .configurationParameter("junit.jupiter.extensions.store.close.autocloseable.enabled", "true")
                .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                .configurationParameter("korda.release.output", outputDir.toAbsolutePath().toString())
                .build();
    }

    /**
     * Writes matching {@code korda.release.plan} and {@code korda.release.identity} JSON files for
     * the given scenario identifiers.
     *
     * @param payloadRoot disposable payload directory
     * @param planFile target plan JSON path
     * @param idFile target identity JSON path
     * @param manifest validated scenario manifest
     * @param ids ordered scenario identifiers
     * @throws Exception if writing fails
     */
    private static void writeLaunchFiles(
            Path payloadRoot,
            Path planFile,
            Path idFile,
            ScenarioManifest manifest,
            List<String> ids)
            throws Exception {
        Path f = payloadRoot.resolve("x/a/1/a-1.jar");
        Files.createDirectories(f.getParent());
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        Files.write(f, bytes);
        CandidateSet cand =
                CandidateSet.manifest(
                        "rel-integ",
                        "b".repeat(40),
                        payloadRoot,
                        List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, sha256(bytes))));

        Settings floor =
                new Settings(
                        Mode.COUNT,
                        Level.NORMAL,
                        OptionalLong.of(4L),
                        Optional.empty(),
                        1,
                        OptionalInt.empty(),
                        0,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(30),
                        0L,
                        Set.of());
        List<ScenarioKey> keys = ids.stream().sorted().map(id -> new ScenarioKey(id, TARGET)).toList();
        Map<ScenarioKey, Settings> floors = new LinkedHashMap<>();
        Map<ScenarioKey, Map<String, String>> anns = new LinkedHashMap<>();
        for (ScenarioKey k : keys) {
            floors.put(k, floor);
            anns.put(k, Map.of("iterations", "4"));
        }
        String policyPayload = buildPolicyPayload(keys, floor);
        Policy policy =
                new Policy(
                        sha256(policyPayload.getBytes(StandardCharsets.UTF_8)),
                        Set.copyOf(keys),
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
        ReleasePlan plan = ReleasePlan.resolve(policy, defaults, anns, Map.of(), Map.of());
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
     * Builds the canonical five-field policy payload JSON string.
     *
     * @param keys sorted scenario keys
     * @param floor common floor settings
     * @return canonical policy payload JSON
     */
    private static String buildPolicyPayload(List<ScenarioKey> keys, Settings floor) {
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
            fl.append("{\"key\":").append(kJson).append(",\"value\":").append(settingsJson(floor)).append('}');
        }
        req.append(']');
        fl.append(']');
        return "{\"required\":" + req + ",\"floors\":" + fl
                + ",\"requiredProducers\":[\"scenario\"],\"maxAge\":\"PT1M\",\"maxWorkers\":1}";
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
