package io.github.izuloom.korda.release.junit;

import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceSink;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.WorkerInput;
import io.github.izuloom.korda.release.junit.internal.LaunchConfigCodec;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * Stateless JUnit Jupiter extension binding {@link ReleaseScenario} test methods to a
 * launch-scoped {@link ScenarioRunner} and per-method {@link ReleaseContext}.
 *
 * <p>This extension carries no mutable instance fields and no {@link ThreadLocal} state. The owned
 * {@link ScenarioRunner} is stored in the root {@link ExtensionContext.Store} under namespace
 * {@code (ReleaseExtension.class, planDigest, pipeline, job, attempt, target)} and key
 * {@code "runner"} so Jupiter closes it automatically at launch end. Per-method context handles are
 * stored in the test store under the same namespace keyed by {@link ExtensionContext#getUniqueId()}.
 */
public final class ReleaseExtension
        implements BeforeEachCallback, ParameterResolver, AfterEachCallback {

    private static final String PROP_PLAN = "korda.release.plan";
    private static final String PROP_IDENTITY = "korda.release.identity";
    private static final String PROP_OUTPUT = "korda.release.output";
    private static final String PROP_AUTO_CLOSE =
            "junit.jupiter.extensions.store.close.autocloseable.enabled";
    private static final ExtensionContext.Namespace LOOKUP_NAMESPACE =
            ExtensionContext.Namespace.create(ReleaseExtension.class);

    /**
     * Constructs a stateless {@code ReleaseExtension} without performing I/O or allocation.
     */
    public ReleaseExtension() {
        // Stateless by contract; all launch state lives in ExtensionContext.Store.
    }

    /**
     * Validates launch configuration, method descriptor, and trusted launch files, obtains the
     * launch-scoped {@link ScenarioRunner}, and opens one {@link ReleaseContext} for this test
     * method.
     *
     * @param context JUnit Jupiter test extension context
     * @throws ExtensionConfigurationException if launch configuration is missing, disabled, or
     *     inconsistent with the test descriptor
     * @throws IOException if trusted launch files or directories cannot be read or validated
     * @throws Exception if opening the scenario context fails
     */
    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        requireStoreAutoCloseEnabled(context);

        Path planPath = requireAbsoluteConfigPath(context, PROP_PLAN);
        Path identityPath = requireAbsoluteConfigPath(context, PROP_IDENTITY);
        Path outputDir = requireAbsoluteConfigPath(context, PROP_OUTPUT);

        LaunchConfigCodec.LaunchPlanFile launchPlan = LaunchConfigCodec.readLaunchPlanFile(planPath);
        Identity identity = LaunchConfigCodec.readIdentityFile(identityPath);

        validateIdentityBinding(launchPlan, identity);
        WorkerDirectories dirs = validateWorkerDirectories(outputDir);

        Method testMethod = context.getRequiredTestMethod();
        Class<?> testClass = context.getRequiredTestClass();
        String uniqueId = context.getUniqueId();
        ReleaseScenario scenario = testMethod.getDeclaredAnnotation(ReleaseScenario.class);
        if (scenario == null) {
            throw new ExtensionConfigurationException(
                    "ReleaseExtension requires @ReleaseScenario on " + uniqueId);
        }
        try {
            ScenarioDiscovery.validateMethodShape(testMethod, uniqueId);
            ScenarioDiscovery.validateScenarioAttributes(scenario, uniqueId);
        } catch (IllegalStateException ex) {
            throw new ExtensionConfigurationException(ex.getMessage(), ex);
        }

        String actualDescriptor =
                testClass.getName() + "#" + testMethod.getName() + LaunchConfigCodec.SCENARIO_METHOD_SIG;
        String expectedDescriptor = launchPlan.manifest().methodsById().get(scenario.id());
        if (expectedDescriptor == null || !expectedDescriptor.equals(actualDescriptor)) {
            throw new ExtensionConfigurationException(
                    "Method descriptor '"
                            + actualDescriptor
                            + "' does not match sealed manifest for scenario '"
                            + scenario.id()
                            + "'");
        }

        ScenarioKey key = new ScenarioKey(scenario.id(), launchPlan.target());
        boolean inPlan = launchPlan.plan().scenarios().stream().anyMatch(r -> r.key().equals(key));
        if (!inPlan) {
            throw new ExtensionConfigurationException(
                    "Scenario key " + key + " is absent from launch plan");
        }

        ExtensionContext.Namespace launchNamespace =
                ExtensionContext.Namespace.create(
                        ReleaseExtension.class,
                        launchPlan.plan().planDigest(),
                        identity.pipeline(),
                        identity.job(),
                        identity.attempt(),
                        launchPlan.target());

        RunnerHolder holder =
                context.getRoot()
                        .getStore(launchNamespace)
                        .computeIfAbsent(
                                "runner",
                                k -> createRunnerHolder(launchPlan, identity, dirs),
                                RunnerHolder.class);

        holder.verifyConsistentLaunch(launchPlan, identity, outputDir);
        ReleaseContext releaseContext = holder.openContext(key, uniqueId);
        MethodState state = new MethodState(launchNamespace, testMethod, releaseContext);

        context.getStore(launchNamespace).put(uniqueId, state);
        context.getStore(LOOKUP_NAMESPACE).put(uniqueId, launchNamespace);
    }

    /**
     * Returns {@code true} only for parameter index zero of the current {@link ReleaseScenario}
     * test method when its exact declared parameter type is {@link ReleaseContext}.
     *
     * @param parameterContext parameter metadata under inspection
     * @param extensionContext active JUnit extension context
     * @return {@code true} if this extension resolves the parameter, {@code false} otherwise
     * @throws ParameterResolutionException never thrown for ordinary mismatches
     */
    @Override
    public boolean supportsParameter(
            ParameterContext parameterContext, ExtensionContext extensionContext)
            throws ParameterResolutionException {
        Objects.requireNonNull(parameterContext, "parameterContext");
        Objects.requireNonNull(extensionContext, "extensionContext");
        if (parameterContext.getIndex() != 0) {
            return false;
        }
        if (parameterContext.getParameter().getType() != ReleaseContext.class) {
            return false;
        }
        if (!(parameterContext.getDeclaringExecutable() instanceof Method declaringMethod)) {
            return false;
        }
        Optional<Method> testMethod = extensionContext.getTestMethod();
        if (testMethod.isEmpty() || !testMethod.get().equals(declaringMethod)) {
            return false;
        }
        return declaringMethod.isAnnotationPresent(ReleaseScenario.class)
                && declaringMethod.getParameterCount() == 1;
    }

    /**
     * Returns the already-open {@link ReleaseContext} bound to the current test method.
     *
     * @param parameterContext parameter metadata being resolved
     * @param extensionContext active JUnit extension context
     * @return open {@link ReleaseContext} for the active test method
     * @throws ParameterResolutionException if the parameter is unsupported, missing from the test
     *     store, or already closed
     */
    @Override
    public Object resolveParameter(
            ParameterContext parameterContext, ExtensionContext extensionContext)
            throws ParameterResolutionException {
        Objects.requireNonNull(parameterContext, "parameterContext");
        Objects.requireNonNull(extensionContext, "extensionContext");
        if (!supportsParameter(parameterContext, extensionContext)) {
            throw new ParameterResolutionException(
                    "ReleaseExtension resolves only parameter 0 (ReleaseContext) of the active @ReleaseScenario method");
        }
        MethodState state = lookupMethodState(extensionContext);
        if (state == null) {
            throw new ParameterResolutionException(
                    "No open ReleaseContext is bound for " + extensionContext.getUniqueId());
        }
        if (!state.testMethod.equals(parameterContext.getDeclaringExecutable())) {
            throw new ParameterResolutionException(
                    "ReleaseContext binding does not match declaring executable");
        }
        if (state.closed) {
            throw new ParameterResolutionException(
                    "ReleaseContext is already closed for " + extensionContext.getUniqueId());
        }
        return state.releaseContext;
    }

    /**
     * Records any test execution exception on the active {@link ReleaseContext}, closes it once,
     * preserves the primary failure, and attaches any teardown error as suppressed.
     *
     * @param context active JUnit extension context
     * @throws Exception if closing the context fails when no primary test exception occurred
     */
    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        MethodState state = lookupMethodState(context);
        if (state == null || state.closed) {
            return;
        }
        Throwable primary = context.getExecutionException().orElse(null);
        Throwable teardownFailure = null;
        try {
            if (primary != null) {
                try {
                    state.releaseContext.fail("ASSERTION", sanitizeThrowable(primary));
                } catch (RuntimeException failEx) {
                    teardownFailure = chain(teardownFailure, failEx);
                }
            }
        } finally {
            state.closed = true;
            try {
                state.releaseContext.close();
            } catch (RuntimeException closeEx) {
                teardownFailure = chain(teardownFailure, closeEx);
            }
        }
        if (teardownFailure != null) {
            if (primary != null) {
                primary.addSuppressed(teardownFailure);
            } else if (teardownFailure instanceof Exception ex) {
                throw ex;
            } else if (teardownFailure instanceof Error err) {
                throw err;
            } else {
                throw new RuntimeException(teardownFailure);
            }
        }
    }

    /**
     * Rejects configurations that explicitly disable automatic closing of {@link AutoCloseable}
     * resources in JUnit Jupiter stores.
     *
     * @param context extension context providing configuration parameters
     */
    private static void requireStoreAutoCloseEnabled(ExtensionContext context) {
        Optional<String> setting = context.getConfigurationParameter(PROP_AUTO_CLOSE);
        if (setting.isPresent() && !"true".equalsIgnoreCase(setting.get().trim())) {
            throw new ExtensionConfigurationException(
                    PROP_AUTO_CLOSE + " must not be disabled (saw '" + setting.get() + "')");
        }
    }

    /**
     * Reads one required absolute path configuration parameter from Jupiter configuration.
     *
     * @param context extension context
     * @param key configuration parameter key
     * @return validated absolute normalized path
     */
    private static Path requireAbsoluteConfigPath(ExtensionContext context, String key) {
        String raw = context.getConfigurationParameter(key).map(String::trim).orElse("");
        if (raw.isEmpty()) {
            throw new ExtensionConfigurationException("Missing required configuration parameter: " + key);
        }
        Path path;
        try {
            path = Path.of(raw);
        } catch (RuntimeException ex) {
            throw new ExtensionConfigurationException("Invalid path for " + key + ": " + raw, ex);
        }
        if (!path.isAbsolute()) {
            throw new ExtensionConfigurationException(
                    "Configuration parameter " + key + " must be an absolute path: " + raw);
        }
        return path.normalize();
    }

    /**
     * Verifies that the launch plan and identity files agree on policy digest and plan digest.
     *
     * @param launchPlan parsed launch plan file
     * @param identity parsed identity file
     */
    private static void validateIdentityBinding(
            LaunchConfigCodec.LaunchPlanFile launchPlan, Identity identity) {
        if (!identity.policyDigest().equals(launchPlan.policy().digest())) {
            throw new ExtensionConfigurationException(
                    "Identity policyDigest disagrees with launch plan policy digest");
        }
        if (!identity.planDigest().equals(launchPlan.plan().planDigest())) {
            throw new ExtensionConfigurationException(
                    "Identity planDigest disagrees with launch plan digest");
        }
    }

    /**
     * Validates the R37 isolated worker directory layout ({@code <output>}, child {@code runner/},
     * and sibling {@code fixtures/} under the same protected parent).
     *
     * @param outputDir isolated output directory path from {@code korda.release.output}
     * @return verified worker directory triple
     * @throws IOException if any directory is missing, symbolic, or invalid
     */
    private static WorkerDirectories validateWorkerDirectories(Path outputDir) throws IOException {
        LaunchConfigCodec.requireNoSymlinkAncestors(outputDir);
        if (!Files.isDirectory(outputDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Isolated korda.release.output directory does not exist: " + outputDir);
        }
        Path parent = outputDir.getParent();
        if (parent == null) {
            throw new IOException("korda.release.output must have a protected parent directory: " + outputDir);
        }
        Path runnerDir = outputDir.resolve("runner");
        Path fixturesDir = parent.resolve("fixtures");
        LaunchConfigCodec.requireNoSymlinkAncestors(runnerDir);
        LaunchConfigCodec.requireNoSymlinkAncestors(fixturesDir);
        if (!Files.isDirectory(runnerDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing required runner/ directory under korda.release.output: " + runnerDir);
        }
        if (!Files.isDirectory(fixturesDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing required sibling fixtures/ directory: " + fixturesDir);
        }
        return new WorkerDirectories(outputDir, runnerDir, fixturesDir);
    }

    /**
     * Creates the root-store-owned {@link RunnerHolder} wrapping a fresh {@link ScenarioRunner}.
     *
     * @param launchPlan validated launch plan envelope
     * @param identity validated execution identity
     * @param dirs verified worker directories
     * @return auto-closeable launch runner holder
     */
    private static RunnerHolder createRunnerHolder(
            LaunchConfigCodec.LaunchPlanFile launchPlan, Identity identity, WorkerDirectories dirs) {
        ConcurrentHashMap<ScenarioKey, String> uniqueIdsByKey = new ConcurrentHashMap<>();
        EvidenceSink sink =
                (Evidence item) -> {
                    String uid = uniqueIdsByKey.get(item.key());
                    if (uid == null) {
                        throw new IOException("Missing uniqueId correlation for scenario key " + item.key());
                    }
                    String fileName = LaunchConfigCodec.sha256Hex(uid) + ".json";
                    LaunchConfigCodec.writeEvidenceAtomically(dirs.outputDir.resolve(fileName), item);
                };
        WorkerInput workerInput =
                new WorkerInput(
                        dirs.fixturesDir,
                        dirs.runnerDir,
                        launchPlan.environmentDigest(),
                        launchPlan.toolVersion());
        Policy policy = launchPlan.policy();
        ReleasePlan plan = launchPlan.plan();
        ScenarioRunner runner = ScenarioRunner.create(policy, plan, identity, workerInput, sink);
        return new RunnerHolder(
                runner,
                uniqueIdsByKey,
                policy.digest(),
                plan.planDigest(),
                identity,
                launchPlan.target(),
                launchPlan.environmentDigest(),
                launchPlan.toolVersion(),
                dirs.outputDir);
    }

    /**
     * Looks up the per-method state stored in the test {@link ExtensionContext.Store}.
     *
     * @param context active test extension context
     * @return bound {@link MethodState} or {@code null} if {@code beforeEach} did not bind one
     */
    private static MethodState lookupMethodState(ExtensionContext context) {
        String uniqueId = context.getUniqueId();
        ExtensionContext.Namespace launchNamespace =
                context.getStore(LOOKUP_NAMESPACE).get(uniqueId, ExtensionContext.Namespace.class);
        if (launchNamespace == null) {
            return null;
        }
        return context.getStore(launchNamespace).get(uniqueId, MethodState.class);
    }

    /**
     * Chains secondary teardown exceptions without discarding the first teardown failure.
     *
     * @param first prior teardown exception or null
     * @param next newly caught teardown exception
     * @return primary teardown exception with {@code next} suppressed if needed
     */
    private static Throwable chain(Throwable first, Throwable next) {
        if (first == null) {
            return next;
        }
        if (first != next) {
            first.addSuppressed(next);
        }
        return first;
    }

    /**
     * Produces a redacted, bounded failure detail containing only the throwable class name.
     *
     * @param throwable observed test execution exception
     * @return sanitized failure descriptor
     */
    private static String sanitizeThrowable(Throwable throwable) {
        return "test_failed:" + throwable.getClass().getSimpleName();
    }

    /**
     * Verified isolated directory layout for one release verification worker.
     *
     * @param outputDir evidence output directory ({@code korda.release.output})
     * @param runnerDir empty {@code runner/} subdirectory passed to {@link WorkerInput}
     * @param fixturesDir immutable sibling {@code fixtures/} directory passed to {@link WorkerInput}
     */
    private record WorkerDirectories(Path outputDir, Path runnerDir, Path fixturesDir) {}

    /**
     * Per-method binding stored in the test-scoped {@link ExtensionContext.Store}.
     */
    private static final class MethodState {
        private final ExtensionContext.Namespace launchNamespace;
        private final Method testMethod;
        private final ReleaseContext releaseContext;
        private boolean closed;

        /**
         * Creates a method-scoped state record for one test invocation.
         *
         * @param launchNamespace launch store namespace
         * @param testMethod bound test method
         * @param releaseContext open release context
         */
        private MethodState(
                ExtensionContext.Namespace launchNamespace,
                Method testMethod,
                ReleaseContext releaseContext) {
            this.launchNamespace = launchNamespace;
            this.testMethod = testMethod;
            this.releaseContext = releaseContext;
        }
    }

    /**
     * Root-store-owned {@link AutoCloseable} wrapper holding the shared launch
     * {@link ScenarioRunner} and unique-ID correlation table.
     */
    private static final class RunnerHolder implements AutoCloseable {
        private final ScenarioRunner runner;
        private final ConcurrentHashMap<ScenarioKey, String> uniqueIdsByKey;
        private final String policyDigest;
        private final String planDigest;
        private final Identity identity;
        private final String target;
        private final String environmentDigest;
        private final String toolVersion;
        private final Path outputDir;

        /**
         * Initializes a launch-scoped runner holder bound to immutable launch metadata.
         *
         * @param runner owned scenario runner
         * @param uniqueIdsByKey scenario-key-to-uniqueId correlation map
         * @param policyDigest bound policy digest
         * @param planDigest bound plan digest
         * @param identity bound execution identity
         * @param target bound target identifier
         * @param environmentDigest bound environment fingerprint
         * @param toolVersion bound tool version
         * @param outputDir bound output directory
         */
        private RunnerHolder(
                ScenarioRunner runner,
                ConcurrentHashMap<ScenarioKey, String> uniqueIdsByKey,
                String policyDigest,
                String planDigest,
                Identity identity,
                String target,
                String environmentDigest,
                String toolVersion,
                Path outputDir) {
            this.runner = runner;
            this.uniqueIdsByKey = uniqueIdsByKey;
            this.policyDigest = policyDigest;
            this.planDigest = planDigest;
            this.identity = identity;
            this.target = target;
            this.environmentDigest = environmentDigest;
            this.toolVersion = toolVersion;
            this.outputDir = outputDir;
        }

        /**
         * Verifies that subsequent test methods in the same launch present identical launch files.
         *
         * @param launchPlan parsed launch plan
         * @param id parsed identity
         * @param out output directory
         */
        private void verifyConsistentLaunch(
                LaunchConfigCodec.LaunchPlanFile launchPlan, Identity id, Path out) {
            if (!policyDigest.equals(launchPlan.policy().digest())
                    || !planDigest.equals(launchPlan.plan().planDigest())
                    || !identity.equals(id)
                    || !target.equals(launchPlan.target())
                    || !environmentDigest.equals(launchPlan.environmentDigest())
                    || !toolVersion.equals(launchPlan.toolVersion())
                    || !outputDir.equals(out)) {
                throw new ExtensionConfigurationException(
                        "Conflicting launch configuration within a single Jupiter launch");
            }
        }

        /**
         * Records the unique-ID correlation and opens one {@link ReleaseContext} for {@code key}.
         *
         * @param key scenario key
         * @param uniqueId JUnit test unique ID
         * @return open {@link ReleaseContext}
         */
        private ReleaseContext openContext(ScenarioKey key, String uniqueId) {
            String existing = uniqueIdsByKey.putIfAbsent(key, uniqueId);
            if (existing != null) {
                throw new IllegalStateException("Scenario key already opened in this launch: " + key);
            }
            try {
                return runner.open(key);
            } catch (RuntimeException ex) {
                uniqueIdsByKey.remove(key, uniqueId);
                throw ex;
            }
        }

        /**
         * Closes the owned {@link ScenarioRunner} when the root JUnit store shuts down.
         */
        @Override
        public void close() {
            runner.close();
        }
    }
}
