package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.izuloom.korda.release.junit.internal.LaunchConfigCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.io.TempDir;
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
 * Acceptance tests covering R13, R14, R29, and R37 extension ownership, 1,000,000-operation single
 * setup/teardown execution, auto-close refusal, swallowed errors, zero-callback failure, foreign
 * parameter resolvers, container teardown failures, and missing environment/toolVersion checks.
 */
class ExtensionOwnershipTest {

    private static final String TARGET = "linux-x64";
    private static final String ENV_DIGEST = "4".repeat(64);
    private static final String TOOL_VERSION = "junit-test-1.0";

    /** Creates the extension ownership test instance. */
    ExtensionOwnershipTest() {}

    /**
     * R13 & R29: executes 1,000,000 operations inside a single {@link ReleaseScenario} method with
     * exactly one setup, one teardown, one test descriptor, and one sealed PASS evidence file.
     *
     * @param tempDir temporary test directory
     * @throws Exception on unexpected failure
     */
    @Test
    void r13AndR29ExecuteOneMillionOperationsWithSingleSetupAndTeardown(@TempDir Path tempDir)
            throws Exception {
        MillionOpsFixture.SETUPS.set(0);
        MillionOpsFixture.TEARDOWNS.set(0);
        MillionOpsFixture.OPS.set(0);

        LaunchResult res =
                runSuite(
                        tempDir.resolve("million"),
                        MillionOpsFixture.class,
                        Map.of("million.ops", 1_000_000L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);

        assertEquals(1, res.startedTests.size());
        assertEquals(1, res.succeededTests.size());
        assertEquals(0, res.failedTests.size());
        assertEquals(1, MillionOpsFixture.SETUPS.get());
        assertEquals(1, MillionOpsFixture.TEARDOWNS.get());
        assertEquals(1_000_000L, MillionOpsFixture.OPS.get());

        Path evFile = res.evidenceFileFor(res.startedTests.get(0));
        assertTrue(Files.isRegularFile(evFile));
        String json = Files.readString(evFile, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"verdict\":\"PASS\""));
        assertTrue(json.contains("\"succeeded\":1000000"));
    }

    /**
     * R29: turning off {@code junit.jupiter.extensions.store.close.autocloseable.enabled} must
     * fail with {@link ExtensionConfigurationException} and emit zero evidence.
     *
     * @param tempDir temporary test directory
     * @throws Exception on unexpected failure
     */
    @Test
    void r29RefusesDisabledStoreAutoClose(@TempDir Path tempDir) throws Exception {
        LaunchResult res =
                runSuite(
                        tempDir.resolve("noclose"),
                        SimplePassFixture.class,
                        Map.of("simple.pass", 4L),
                        false,
                        ENV_DIGEST,
                        TOOL_VERSION);

        assertEquals(1, res.failedTests.size());
        assertTrue(res.firstFailure instanceof ExtensionConfigurationException);
        assertEquals(0L, countJsonFiles(res.outputDir));
    }

    /**
     * R14 & R29: verifies swallowed assertion error inside callback still fails and writes FAIL
     * evidence, zero-callback scenario fails on close, and foreign resolvers on ordinary tests
     * remain untouched.
     *
     * @param tempDir temporary test directory
     * @throws Exception on unexpected failure
     */
    @Test
    void r14HandlesSwallowedErrorZeroCallbackAndForeignResolver(@TempDir Path tempDir)
            throws Exception {
        // 1. Swallowed assertion error inside test method is still persisted as FAIL by Runner.
        LaunchResult swallowed =
                runSuite(
                        tempDir.resolve("swallowed"),
                        SwallowedErrorFixture.class,
                        Map.of("swallow.case", 4L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);
        assertEquals(1, swallowed.startedTests.size());
        Path swFile = swallowed.evidenceFileFor(swallowed.startedTests.get(0));
        assertTrue(Files.isRegularFile(swFile));
        String swJson = Files.readString(swFile, StandardCharsets.UTF_8);
        assertTrue(swJson.contains("\"verdict\":\"FAIL\""), swJson);

        // 2. Zero-callback scenario fails on context close.
        LaunchResult zero =
                runSuite(
                        tempDir.resolve("zero"),
                        ZeroCallbackFixture.class,
                        Map.of("zero.case", 4L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);
        assertEquals(1, zero.failedTests.size());

        // 3. Method failure + teardown failure preserves primary exception and records evidence.
        LaunchResult thrown =
                runSuite(
                        tempDir.resolve("thrown"),
                        ThrownMethodFixture.class,
                        Map.of("thrown.case", 4L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);
        assertEquals(1, thrown.failedTests.size());
        assertTrue(thrown.firstFailure instanceof IllegalStateException);
        assertEquals("primary-method-boom", thrown.firstFailure.getMessage());

        // 4. Ordinary test with a foreign ParameterResolver still executes normally outside release filter.
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(ForeignResolverOrdinaryFixture.class))
                        .build();
        AtomicInteger ordinaryPassed = new AtomicInteger();
        launcher.execute(
                req,
                new TestExecutionListener() {
                    /**
                     * Counts passing ordinary test executions.
                     *
                     * @param id finished test identifier
                     * @param result execution result
                     */
                    @Override
                    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                        if (id.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                            ordinaryPassed.incrementAndGet();
                        }
                    }
                });
        assertEquals(1, ordinaryPassed.get());
    }

    /**
     * R29: container {@code @AfterAll} failure must be observed by the host listener even when the
     * leaf {@link ReleaseScenario} callback passed, preventing silent promotion.
     *
     * @param tempDir temporary test directory
     * @throws Exception on unexpected failure
     */
    @Test
    void r29ObservesContainerFailureOverridingPassingLeaf(@TempDir Path tempDir) throws Exception {
        LaunchResult res =
                runSuite(
                        tempDir.resolve("container-fail"),
                        FailingContainerFixture.class,
                        Map.of("container.leaf", 4L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);
        assertEquals(1, res.succeededTests.size());
        assertEquals(1, res.failedContainers.size());
    }

    /**
     * R29 & R37: verifies separate launches never reuse a prior runner, and omitting
     * {@code environmentDigest} or passing an invalid {@code toolVersion} blocks execution with
     * zero accepted evidence.
     *
     * @param tempDir temporary test directory
     * @throws Exception on unexpected failure
     */
    @Test
    void r37IsolatesSeparateLaunchesAndRejectsBadEnvironmentOrToolVersion(@TempDir Path tempDir)
            throws Exception {
        // Two separate launches produce distinct isolated evidence outputs.
        LaunchResult first =
                runSuite(
                        tempDir.resolve("launch1"),
                        SimplePassFixture.class,
                        Map.of("simple.pass", 4L),
                        true,
                        ENV_DIGEST,
                        TOOL_VERSION);
        LaunchResult second =
                runSuite(
                        tempDir.resolve("launch2"),
                        SimplePassFixture.class,
                        Map.of("simple.pass", 4L),
                        true,
                        "5".repeat(64),
                        "junit-test-2.0");
        assertEquals(1, first.succeededTests.size());
        assertEquals(1, second.succeededTests.size());
        String j1 = Files.readString(first.evidenceFileFor(first.startedTests.get(0)), StandardCharsets.UTF_8);
        String j2 = Files.readString(second.evidenceFileFor(second.startedTests.get(0)), StandardCharsets.UTF_8);
        assertNotEquals(j1, j2);
        assertTrue(j2.contains("junit-test-2.0"));

        // Corrupt plan file omitting environmentDigest -> fails with IOException and zero evidence.
        Path badEnvDir = Files.createDirectories(tempDir.resolve("bad-env"));
        LaunchResult badEnv = runWithMutatedPlanJson(badEnvDir, s -> s.replace("\"environmentDigest\":\"" + ENV_DIGEST + "\",", ""));
        assertEquals(1, badEnv.failedTests.size());
        assertTrue(badEnv.firstFailure instanceof IOException);
        assertEquals(0L, countJsonFiles(badEnv.outputDir));

        // Corrupt plan file with malformed toolVersion -> fails with IOException and zero evidence.
        Path badToolDir = Files.createDirectories(tempDir.resolve("bad-tool"));
        LaunchResult badTool = runWithMutatedPlanJson(badToolDir, s -> s.replace(TOOL_VERSION, "bad tool!"));
        assertEquals(1, badTool.failedTests.size());
        assertTrue(badTool.firstFailure instanceof IOException);
        assertEquals(0L, countJsonFiles(badTool.outputDir));
    }

    /**
     * Runs {@link SimplePassFixture} after applying {@code mutator} to the generated
     * {@code korda.release.plan} file.
     *
     * @param dir isolated work directory
     * @param mutator mutation function for the plan JSON
     * @return launch execution summary
     * @throws Exception on unexpected setup error
     */
    private static LaunchResult runWithMutatedPlanJson(
            Path dir, java.util.function.UnaryOperator<String> mutator) throws Exception {
        Path outputDir = Files.createDirectories(dir.resolve("out"));
        Files.createDirectories(outputDir.resolve("runner"));
        Files.createDirectories(dir.resolve("fixtures"));
        Path planFile = dir.resolve("plan.json");
        Path idFile = dir.resolve("identity.json");

        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(SimplePassFixture.class))
                        .filters(TagFilter.includeTags("release"))
                        .configurationParameter("junit.jupiter.extensions.store.close.autocloseable.enabled", "true")
                        .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                        .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                        .configurationParameter("korda.release.output", outputDir.toAbsolutePath().toString())
                        .build();
        TestPlan plan = launcher.discover(req);
        ScenarioManifest manifest = ScenarioDiscovery.inspect(plan, Set.of("simple.pass"));
        writeLaunchFiles(dir.resolve("payload"), planFile, idFile, manifest, Map.of("simple.pass", 4L), ENV_DIGEST, TOOL_VERSION);
        String original = Files.readString(planFile, StandardCharsets.UTF_8);
        Files.writeString(planFile, mutator.apply(original), StandardCharsets.UTF_8);
        return executePlan(launcher, plan, outputDir);
    }

    /**
     * Prepares isolated launch files, inspects the discovered {@link TestPlan}, and executes it
     * once while collecting listener observations.
     *
     * @param dir isolated launch root
     * @param suiteClass fixture test class
     * @param iterationsById required iteration counts per scenario ID
     * @param autoCloseEnabled value for {@code junit.jupiter.extensions.store.close.autocloseable.enabled}
     * @param envDigest environment fingerprint
     * @param toolVersion tool version string
     * @return observed launch result
     * @throws Exception on setup failure
     */
    private static LaunchResult runSuite(
            Path dir,
            Class<?> suiteClass,
            Map<String, Long> iterationsById,
            boolean autoCloseEnabled,
            String envDigest,
            String toolVersion)
            throws Exception {
        Files.createDirectories(dir);
        Path outputDir = Files.createDirectories(dir.resolve("out"));
        Files.createDirectories(outputDir.resolve("runner"));
        Files.createDirectories(dir.resolve("fixtures"));
        Path planFile = dir.resolve("plan.json");
        Path idFile = dir.resolve("identity.json");

        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(suiteClass))
                        .filters(TagFilter.includeTags("release"))
                        .configurationParameter(
                                "junit.jupiter.extensions.store.close.autocloseable.enabled",
                                Boolean.toString(autoCloseEnabled))
                        .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                        .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                        .configurationParameter("korda.release.output", outputDir.toAbsolutePath().toString())
                        .build();

        TestPlan plan = launcher.discover(req);
        ScenarioManifest manifest = ScenarioDiscovery.inspect(plan, iterationsById.keySet());
        writeLaunchFiles(dir.resolve("payload"), planFile, idFile, manifest, iterationsById, envDigest, toolVersion);
        return executePlan(launcher, plan, outputDir);
    }

    /**
     * Executes an already-discovered {@link TestPlan} once and records listener outcomes.
     *
     * @param launcher platform launcher
     * @param plan pre-inspected test plan
     * @param outputDir evidence output directory
     * @return collected execution result
     */
    private static LaunchResult executePlan(Launcher launcher, TestPlan plan, Path outputDir) {
        List<String> started = new ArrayList<>();
        List<String> succeeded = new ArrayList<>();
        List<String> failedTests = new ArrayList<>();
        List<String> failedContainers = new ArrayList<>();
        Throwable[] firstFailure = new Throwable[1];
        boolean[] sawDistinctPlanObject = new boolean[1];

        launcher.execute(
                plan,
                new TestExecutionListener() {
                    /**
                     * Records whether listener received a distinct {@link TestPlan} reference (R37).
                     *
                     * @param testPlan active listener test plan
                     */
                    @Override
                    public void testPlanExecutionStarted(TestPlan testPlan) {
                        sawDistinctPlanObject[0] = (testPlan != plan);
                    }

                    /**
                     * Records started test leaves.
                     *
                     * @param id started test identifier
                     */
                    @Override
                    public void executionStarted(TestIdentifier id) {
                        if (id.isTest()) {
                            started.add(id.getUniqueId());
                        }
                    }

                    /**
                     * Records terminal outcomes for both test leaves and containers.
                     *
                     * @param id finished identifier
                     * @param result terminal execution result
                     */
                    @Override
                    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                        if (id.isTest()) {
                            if (result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                                succeeded.add(id.getUniqueId());
                            } else {
                                failedTests.add(id.getUniqueId());
                                if (firstFailure[0] == null) {
                                    firstFailure[0] = result.getThrowable().orElse(null);
                                }
                            }
                        } else if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                            failedContainers.add(id.getUniqueId());
                        }
                    }
                });
        return new LaunchResult(
                outputDir, started, succeeded, failedTests, failedContainers, firstFailure[0]);
    }

    /**
     * Writes canonical {@code plan.json} and {@code identity.json} files using
     * {@link LaunchConfigCodec}.
     *
     * @param payloadRoot disposable payload root
     * @param planFile output plan path
     * @param idFile output identity path
     * @param manifest validated scenario manifest
     * @param iterationsById required iteration counts per scenario ID
     * @param envDigest environment fingerprint
     * @param toolVersion tool version
     * @throws Exception if writing fails
     */
    private static void writeLaunchFiles(
            Path payloadRoot,
            Path planFile,
            Path idFile,
            ScenarioManifest manifest,
            Map<String, Long> iterationsById,
            String envDigest,
            String toolVersion)
            throws Exception {
        Path f = payloadRoot.resolve("x/a/1/a-1.jar");
        Files.createDirectories(f.getParent());
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        Files.write(f, bytes);
        CandidateSet cand =
                CandidateSet.manifest(
                        "rel-ext",
                        "d".repeat(40),
                        payloadRoot,
                        List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, LaunchConfigCodec.sha256Hex("abc"))));

        Map<ScenarioKey, Settings> floors = new LinkedHashMap<>();
        Map<ScenarioKey, Map<String, String>> anns = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : iterationsById.entrySet()) {
            ScenarioKey k = new ScenarioKey(e.getKey(), TARGET);
            floors.put(
                    k,
                    new Settings(
                            Mode.COUNT,
                            Level.NORMAL,
                            OptionalLong.of(e.getValue()),
                            Optional.empty(),
                            1,
                            OptionalInt.empty(),
                            0,
                            Duration.ofSeconds(30),
                            Duration.ofMinutes(30),
                            0L,
                            Set.of()));
            anns.put(k, Map.of("iterations", Long.toString(e.getValue())));
        }
        Policy temp =
                new Policy(
                        "0".repeat(64),
                        floors.keySet(),
                        floors,
                        Set.of("scenario"),
                        Duration.ofMinutes(1),
                        1);
        Policy policy =
                new Policy(
                        LaunchConfigCodec.policyDigest(temp),
                        floors.keySet(),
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
        Identity id =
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

        LaunchConfigCodec.LaunchPlanFile launch =
                new LaunchConfigCodec.LaunchPlanFile(policy, plan, TARGET, manifest, envDigest, toolVersion);
        Files.writeString(planFile, LaunchConfigCodec.canonicalLaunchPlanJson(launch), StandardCharsets.UTF_8);
        Files.writeString(idFile, LaunchConfigCodec.canonicalIdentityJson(id), StandardCharsets.UTF_8);
    }

    /**
     * Counts {@code .json} evidence files directly inside {@code dir}.
     *
     * @param dir output directory
     * @return number of JSON files
     * @throws IOException on I/O error
     */
    private static long countJsonFiles(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        }
    }

    /**
     * Captured listener summary for one test launch.
     *
     * @param outputDir evidence output directory
     * @param startedTests unique IDs of started test leaves
     * @param succeededTests unique IDs of passing test leaves
     * @param failedTests unique IDs of failing test leaves
     * @param failedContainers unique IDs of failing containers
     * @param firstFailure first observed leaf failure throwable, if any
     */
    private record LaunchResult(
            Path outputDir,
            List<String> startedTests,
            List<String> succeededTests,
            List<String> failedTests,
            List<String> failedContainers,
            Throwable firstFailure) {

        /**
         * Returns the expected worker evidence path for {@code uniqueId}.
         *
         * @param uniqueId test leaf unique ID
         * @return expected JSON file path
         */
        private Path evidenceFileFor(String uniqueId) {
            return outputDir.resolve(LaunchConfigCodec.sha256Hex(uniqueId) + ".json");
        }
    }

    /** Fixture running 1,000,000 callbacks with setup/teardown counters (R13 & R29). */
    static final class MillionOpsFixture {
        static final AtomicInteger SETUPS = new AtomicInteger();
        static final AtomicInteger TEARDOWNS = new AtomicInteger();
        static final AtomicLong OPS = new AtomicLong();

        /** Creates fixture instance. */
        MillionOpsFixture() {}

        /** Records per-method setup count. */
        @BeforeEach
        void before() {
            SETUPS.incrementAndGet();
        }

        /** Records per-method teardown count. */
        @AfterEach
        void after() {
            TEARDOWNS.incrementAndGet();
        }

        /**
         * Executes 1,000,000 fast callbacks under a single method invocation.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "million.ops", iterations = 1_000_000L)
        void runMillion(ReleaseContext ctx) {
            ctx.verifyEach(op -> OPS.incrementAndGet());
        }
    }

    /** Simple passing fixture for reuse and negative-config checks. */
    static final class SimplePassFixture {
        /** Creates fixture instance. */
        SimplePassFixture() {}

        /**
         * Executes 4 no-op callbacks.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "simple.pass", iterations = 4)
        void simple(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }
    }

    /** Fixture swallowing an assertion error thrown inside a {@code verifyEach} callback (R14). */
    static final class SwallowedErrorFixture {
        /** Creates fixture instance. */
        SwallowedErrorFixture() {}

        /**
         * Swallows the failure thrown from {@code verifyEach}; runner must still persist FAIL.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "swallow.case", iterations = 4)
        void swallowed(ReleaseContext ctx) {
            try {
                ctx.verifyEach(
                        op -> {
                            if (op.index() == 1L) {
                                throw new AssertionError("deliberate-swallowed-failure");
                            }
                        });
            } catch (Throwable ignored) {
                // Intentionally swallowed to prove the runner recorded the failure independently.
            }
        }
    }

    /** Fixture that never invokes {@code verifyEach} or {@code replay} (R14). */
    static final class ZeroCallbackFixture {
        /** Creates fixture instance. */
        ZeroCallbackFixture() {}

        /**
         * Returns without running any callback so context close fails.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "zero.case", iterations = 4)
        void unused(ReleaseContext ctx) {
            assertFalse(ctx == null);
        }
    }

    /** Fixture throwing a direct exception from the test method body (R29). */
    static final class ThrownMethodFixture {
        /** Creates fixture instance. */
        ThrownMethodFixture() {}

        /**
         * Throws an exception after running callbacks so {@code afterEach} preserves primary failure.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "thrown.case", iterations = 4)
        void failsInBody(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
            throw new IllegalStateException("primary-method-boom");
        }
    }

    /** Fixture with a passing leaf whose container fails in {@link AfterAll} (R29). */
    static final class FailingContainerFixture {
        /** Creates fixture instance. */
        FailingContainerFixture() {}

        /**
         * Passing release leaf scenario.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "container.leaf", iterations = 4)
        void leaf(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /** Fails the enclosing test class container after leaf completion. */
        @AfterAll
        static void failContainer() {
            throw new AssertionError("container-teardown-failure");
        }
    }

    /** Foreign {@link ParameterResolver} used to prove ordinary tests are unaffected (R14). */
    static final class ForeignStringResolver implements ParameterResolver {
        /** Creates foreign resolver. */
        ForeignStringResolver() {}

        /**
         * Supports {@link String} parameters.
         *
         * @param parameterContext parameter metadata
         * @param extensionContext extension context
         * @return true for String
         */
        @Override
        public boolean supportsParameter(
                ParameterContext parameterContext, ExtensionContext extensionContext) {
            return parameterContext.getParameter().getType() == String.class;
        }

        /**
         * Resolves a fixed token.
         *
         * @param parameterContext parameter metadata
         * @param extensionContext extension context
         * @return fixed string value
         */
        @Override
        public Object resolveParameter(
                ParameterContext parameterContext, ExtensionContext extensionContext) {
            return "foreign-token";
        }
    }

    /** Ordinary non-release test class using a foreign parameter resolver (R14). */
    @ExtendWith(ForeignStringResolver.class)
    static final class ForeignResolverOrdinaryFixture {
        /** Creates fixture instance. */
        ForeignResolverOrdinaryFixture() {}

        /**
         * Verifies the foreign resolver injects its parameter cleanly.
         *
         * @param value injected string value
         */
        @Test
        @org.junit.jupiter.api.Tag("fixture-ordinary")
        void ordinaryWithForeignResolver(String value) {
            assertEquals("foreign-token", value);
        }
    }
}
