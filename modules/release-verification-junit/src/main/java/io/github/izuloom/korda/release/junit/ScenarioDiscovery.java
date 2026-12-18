package io.github.izuloom.korda.release.junit;

import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.junit.internal.LaunchConfigCodec;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.TestTag;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Synchronous, read-only JUnit Platform discovery utility validating {@link ReleaseScenario} test
 * leaves against a launch target's protected scenario identifier roster.
 *
 * <p>{@link #inspect(TestPlan, Set)} validates a caller-owned {@link TestPlan} without executing,
 * rediscovering, or closing the {@link Launcher}. {@link #discover(Launcher,
 * LauncherDiscoveryRequest, Set)} delegates directly to {@code inspect(launcher.discover(request),
 * requiredIds)}. Discovery never implies execution; the host must verify actual starts, listener
 * outcomes, and sealed evidence separately.
 */
public final class ScenarioDiscovery {

    private static final String RELEASE_TAG = "release";
    private static final long MAX_ITERATIONS = 1_000_000_000L;
    private static final long MAX_DURATION_SECONDS = 86_400L;
    private static final int MAX_PARALLELISM = 256;
    private static final int MAX_RATE_PER_SECOND = 1_000_000;

    /** Prevents instantiation of this stateless discovery utility. */
    private ScenarioDiscovery() {
        throw new UnsupportedOperationException("ScenarioDiscovery cannot be instantiated");
    }

    /**
     * Inspects a borrowed {@link TestPlan} without executing or mutating it, verifying that all
     * release-tagged Jupiter test leaves are well-formed {@link ReleaseScenario} methods matching
     * {@code requiredIds} one-to-one.
     *
     * @param plan borrowed JUnit Platform test plan discovered by the host
     * @param requiredIds non-empty set of protected scenario identifiers expected for this launch
     * @return immutable {@link ScenarioManifest} mapping each required identifier to its binary JVM
     *     method descriptor
     * @throws NullPointerException if {@code plan}, {@code requiredIds}, or any element is null
     * @throws IllegalArgumentException if {@code requiredIds} is empty or contains malformed IDs
     * @throws IllegalStateException if any release-tagged test is dynamic, templated, unresolvable,
     *     malformed, duplicated, ambiguous, extra, or missing relative to {@code requiredIds}
     */
    public static ScenarioManifest inspect(TestPlan plan, Set<String> requiredIds) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(requiredIds, "requiredIds");
        Set<String> expected = validateRequiredIds(requiredIds);

        Map<String, String> found = new LinkedHashMap<>();
        Set<String> seenDescriptors = new LinkedHashSet<>();

        for (TestIdentifier root : plan.getRoots()) {
            inspectIdentifier(root, found, seenDescriptors);
            for (TestIdentifier descendant : plan.getDescendants(root)) {
                inspectIdentifier(descendant, found, seenDescriptors);
            }
        }

        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(found.keySet());
        Set<String> extra = new LinkedHashSet<>(found.keySet());
        extra.removeAll(expected);

        if (!missing.isEmpty() || !extra.isEmpty()) {
            throw new IllegalStateException(
                    "Discovered release scenarios do not match requiredIds (missing="
                            + missing
                            + ", extra="
                            + extra
                            + ")");
        }

        return new ScenarioManifest(found, expected);
    }

    /**
     * Discovers a {@link TestPlan} using the borrowed {@code launcher} and {@code request}, then
     * validates and returns its {@link ScenarioManifest} without executing tests or closing
     * {@code launcher}.
     *
     * @param launcher borrowed JUnit Platform launcher
     * @param request discovery request configured by the host
     * @param requiredIds non-empty set of protected scenario identifiers expected for this launch
     * @return immutable {@link ScenarioManifest} matching {@code requiredIds}
     * @throws NullPointerException if any argument or required ID element is null
     * @throws IllegalArgumentException if {@code requiredIds} is empty or contains malformed IDs
     * @throws IllegalStateException if discovery produces malformed, duplicate, extra, or missing
     *     release scenarios
     */
    public static ScenarioManifest discover(
            Launcher launcher, LauncherDiscoveryRequest request, Set<String> requiredIds) {
        Objects.requireNonNull(launcher, "launcher");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(requiredIds, "requiredIds");
        validateRequiredIds(requiredIds);
        return inspect(launcher.discover(request), requiredIds);
    }

    /**
     * Validates and copies the non-empty protected scenario identifier set.
     *
     * @param requiredIds raw required identifier set
     * @return validated set preserving distinct identifiers
     */
    private static Set<String> validateRequiredIds(Set<String> requiredIds) {
        Set<String> copy = new LinkedHashSet<>(requiredIds.size());
        for (String id : requiredIds) {
            Objects.requireNonNull(id, "requiredIds element");
            LaunchConfigCodec.requireIdentifier(id, "requiredId");
            copy.add(id);
        }
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("requiredIds must not be empty");
        }
        return copy;
    }

    /**
     * Inspects one {@link TestIdentifier} from a {@link TestPlan}, validating release-tagged
     * test leaves and rejecting release-tagged containers, templates, or dynamic sources.
     *
     * @param identifier test or container identifier
     * @param found accumulator mapping scenario ID to binary JVM method descriptor
     * @param seenDescriptors set of already-bound method descriptors
     */
    private static void inspectIdentifier(
            TestIdentifier identifier, Map<String, String> found, Set<String> seenDescriptors) {
        boolean releaseTagged = hasReleaseTag(identifier);
        Optional<TestSource> sourceOpt = identifier.getSource();
        if (!identifier.isTest()) {
            if (releaseTagged && isMethodBasedContainer(identifier, sourceOpt)) {
                throw new IllegalStateException(
                        "Unsupported dynamic or templated release scenario container: "
                                + identifier.getUniqueId());
            }
            if (sourceOpt.isPresent() && sourceOpt.get() instanceof MethodSource ms) {
                Method method = resolveMethodOrNull(ms);
                if (method != null && AnnotationSupport.isAnnotated(method, ReleaseScenario.class)) {
                    throw new IllegalStateException(
                            "@ReleaseScenario cannot be combined with template or dynamic factory: "
                                    + identifier.getUniqueId());
                }
            }
            return;
        }

        if (!releaseTagged) {
            if (sourceOpt.isPresent() && sourceOpt.get() instanceof MethodSource ms) {
                Method method = resolveMethodOrNull(ms);
                if (method != null && AnnotationSupport.isAnnotated(method, ReleaseScenario.class)) {
                    throw new IllegalStateException(
                            "@ReleaseScenario test leaf is missing required release tag: "
                                    + identifier.getUniqueId());
                }
            }
            return;
        }

        if (identifier.getType() != TestDescriptor.Type.TEST
                || isTemplateOrDynamicUniqueId(identifier.getUniqueId())) {
            throw new IllegalStateException(
                    "Unsupported dynamic or templated release scenario leaf: "
                            + identifier.getUniqueId());
        }

        TestSource source = sourceOpt.orElseThrow(() -> new IllegalStateException(
                "Release-tagged test leaf lacks a MethodSource: " + identifier.getUniqueId()));
        if (!(source instanceof MethodSource methodSource)) {
            throw new IllegalStateException(
                    "Release-tagged test leaf must use MethodSource, saw "
                            + source.getClass().getName()
                            + " for "
                            + identifier.getUniqueId());
        }

        Method method = resolveMethodOrThrow(methodSource, identifier.getUniqueId());
        Class<?> testClass = resolveClassOrThrow(methodSource, identifier.getUniqueId());
        ReleaseScenario scenario = requireScenarioAnnotation(method, testClass, identifier.getUniqueId());
        validateMethodShape(method, identifier.getUniqueId());
        validateScenarioAttributes(scenario, identifier.getUniqueId());

        String descriptor = testClass.getName() + "#" + method.getName() + LaunchConfigCodec.SCENARIO_METHOD_SIG;
        if (!seenDescriptors.add(descriptor)) {
            throw new IllegalStateException(
                    "Duplicate or ambiguous test method descriptor in plan: " + descriptor);
        }
        String prior = found.putIfAbsent(scenario.id(), descriptor);
        if (prior != null) {
            throw new IllegalStateException(
                    "Duplicate @ReleaseScenario id '"
                            + scenario.id()
                            + "' bound to both "
                            + prior
                            + " and "
                            + descriptor);
        }
    }

    /**
     * Checks whether the given identifier carries the {@code release} tag.
     *
     * @param identifier test plan node
     * @return {@code true} if tagged {@code release}
     */
    private static boolean hasReleaseTag(TestIdentifier identifier) {
        for (TestTag tag : identifier.getTags()) {
            if (RELEASE_TAG.equals(tag.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detects method-backed containers such as {@code @TestFactory}, {@code @ParameterizedTest},
     * {@code @RepeatedTest}, or {@code @TestTemplate} that violate the single-leaf contract.
     *
     * @param identifier container node
     * @param sourceOpt optional source descriptor
     * @return {@code true} if the container represents a dynamic or templated method
     */
    private static boolean isMethodBasedContainer(TestIdentifier identifier, Optional<TestSource> sourceOpt) {
        return (sourceOpt.isPresent() && sourceOpt.get() instanceof MethodSource)
                || isTemplateOrDynamicUniqueId(identifier.getUniqueId());
    }

    /**
     * Checks whether a JUnit unique ID contains template or dynamic factory segments.
     *
     * @param uniqueId JUnit Platform unique ID string
     * @return {@code true} if the ID denotes a template, invocation, or dynamic test
     */
    private static boolean isTemplateOrDynamicUniqueId(String uniqueId) {
        return uniqueId.contains("[test-template:")
                || uniqueId.contains("[test-template-invocation:")
                || uniqueId.contains("[test-factory:")
                || uniqueId.contains("[dynamic-test:")
                || uniqueId.contains("[dynamic-container:");
    }

    /**
     * Resolves the Java {@link Method} of a {@link MethodSource}, returning {@code null} on failure.
     *
     * @param source method source
     * @return resolved method or {@code null}
     */
    private static Method resolveMethodOrNull(MethodSource source) {
        try {
            return source.getJavaMethod();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Resolves the Java {@link Method} of a {@link MethodSource}, failing with
     * {@link IllegalStateException} if resolution fails.
     *
     * @param source method source
     * @param uniqueId test identifier for diagnostics
     * @return resolved method
     */
    private static Method resolveMethodOrThrow(MethodSource source, String uniqueId) {
        try {
            return Objects.requireNonNull(source.getJavaMethod(), "javaMethod");
        } catch (RuntimeException ex) {
            throw new IllegalStateException(
                    "Failed to resolve Java method for release scenario " + uniqueId, ex);
        }
    }

    /**
     * Resolves the concrete test class of a {@link MethodSource}, failing with
     * {@link IllegalStateException} if resolution fails.
     *
     * @param source method source
     * @param uniqueId test identifier for diagnostics
     * @return concrete test class
     */
    private static Class<?> resolveClassOrThrow(MethodSource source, String uniqueId) {
        try {
            return Objects.requireNonNull(source.getJavaClass(), "javaClass");
        } catch (RuntimeException ex) {
            throw new IllegalStateException(
                    "Failed to resolve Java class for release scenario " + uniqueId, ex);
        }
    }

    /**
     * Extracts the required {@link ReleaseScenario} annotation and rejects inherited or interface
     * annotation ambiguity.
     *
     * @param method resolved test method
     * @param testClass concrete test class
     * @param uniqueId test identifier for diagnostics
     * @return validated {@link ReleaseScenario} annotation
     */
    private static ReleaseScenario requireScenarioAnnotation(
            Method method, Class<?> testClass, String uniqueId) {
        ReleaseScenario direct = method.getDeclaredAnnotation(ReleaseScenario.class);
        if (direct == null) {
            throw new IllegalStateException(
                    "Release-tagged test leaf lacks direct @ReleaseScenario annotation: " + uniqueId);
        }
        // Reject inherited ambiguity when a superclass or interface declares another @ReleaseScenario
        // with the same method name and parameter signature.
        List<ReleaseScenario> inheritedMatches = new ArrayList<>();
        collectSuperScenarios(testClass.getSuperclass(), method, inheritedMatches);
        for (Class<?> iface : testClass.getInterfaces()) {
            collectSuperScenarios(iface, method, inheritedMatches);
        }
        for (ReleaseScenario other : inheritedMatches) {
            if (!other.equals(direct) || !method.getDeclaringClass().equals(testClass)) {
                throw new IllegalStateException(
                        "Inherited-ambiguous @ReleaseScenario declaration for " + uniqueId);
            }
        }
        return direct;
    }

    /**
     * Collects {@link ReleaseScenario} annotations on matching methods in supertypes to detect
     * inheritance ambiguity.
     *
     * @param type candidate supertype or null
     * @param target concrete test method
     * @param matches accumulator for supertype annotations
     */
    private static void collectSuperScenarios(
            Class<?> type, Method target, List<ReleaseScenario> matches) {
        if (type == null || type == Object.class) {
            return;
        }
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().equals(target.getName())
                    && m.getParameterCount() == target.getParameterCount()
                    && !m.equals(target)) {
                ReleaseScenario ann = m.getDeclaredAnnotation(ReleaseScenario.class);
                if (ann != null) {
                    matches.add(ann);
                }
            }
        }
        collectSuperScenarios(type.getSuperclass(), target, matches);
        for (Class<?> iface : type.getInterfaces()) {
            collectSuperScenarios(iface, target, matches);
        }
    }

    /**
     * Validates that the scenario test method is non-static, non-private, {@code void}-returning,
     * and accepts exactly one {@link ReleaseContext} parameter.
     *
     * @param method resolved method
     * @param uniqueId test identifier for diagnostics
     */
    static void validateMethodShape(Method method, String uniqueId) {
        int mods = method.getModifiers();
        if (Modifier.isStatic(mods)) {
            throw new IllegalStateException("@ReleaseScenario method must not be static: " + uniqueId);
        }
        if (Modifier.isPrivate(mods)) {
            throw new IllegalStateException("@ReleaseScenario method must not be private: " + uniqueId);
        }
        if (method.getReturnType() != void.class) {
            throw new IllegalStateException("@ReleaseScenario method must return void: " + uniqueId);
        }
        if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != ReleaseContext.class) {
            throw new IllegalStateException(
                    "@ReleaseScenario method must take exactly one ReleaseContext parameter: " + uniqueId);
        }
    }

    /**
     * Validates {@link ReleaseScenario} annotation attributes and mode compatibility per REL-1.
     *
     * @param scenario scenario annotation
     * @param uniqueId test identifier for diagnostics
     */
    static void validateScenarioAttributes(ReleaseScenario scenario, String uniqueId) {
        try {
            LaunchConfigCodec.requireIdentifier(scenario.id(), "scenario id");
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid @ReleaseScenario id on " + uniqueId, ex);
        }
        if (scenario.level() == null || scenario.mode() == null) {
            throw new IllegalStateException("Null level or mode on " + uniqueId);
        }
        int parallelism = scenario.parallelism();
        if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
            throw new IllegalStateException("Invalid parallelism " + parallelism + " on " + uniqueId);
        }
        long iterations = scenario.iterations();
        if (iterations != -1L && (iterations < 1L || iterations > MAX_ITERATIONS)) {
            throw new IllegalStateException("Invalid iterations " + iterations + " on " + uniqueId);
        }
        long durationSeconds = scenario.durationSeconds();
        if (durationSeconds != -1L && (durationSeconds < 1L || durationSeconds > MAX_DURATION_SECONDS)) {
            throw new IllegalStateException("Invalid durationSeconds " + durationSeconds + " on " + uniqueId);
        }
        int rate = scenario.ratePerSecond();
        if (rate != -1 && (rate < 1 || rate > MAX_RATE_PER_SECOND)) {
            throw new IllegalStateException("Invalid ratePerSecond " + rate + " on " + uniqueId);
        }
        Mode mode = scenario.mode();
        switch (mode) {
            case ONCE -> {
                if ((iterations != -1L && iterations != 1L)
                        || durationSeconds != -1L
                        || parallelism != 1
                        || rate != -1) {
                    throw new IllegalStateException("Invalid ONCE mode settings on " + uniqueId);
                }
            }
            case COUNT -> {
                if (durationSeconds != -1L) {
                    throw new IllegalStateException("COUNT mode forbids durationSeconds on " + uniqueId);
                }
            }
            case DURATION -> {
                if (iterations != -1L || durationSeconds <= 0L) {
                    throw new IllegalStateException("DURATION mode requires positive durationSeconds and no iterations on " + uniqueId);
                }
            }
            case BOTH -> {
                if (durationSeconds <= 0L) {
                    throw new IllegalStateException("BOTH mode requires positive durationSeconds on " + uniqueId);
                }
            }
        }
    }

    /**
     * Converts a validated {@link ReleaseScenario} annotation to a REL-1.1 annotation setting map
     * suitable for {@link io.github.izuloom.korda.release.ReleasePlan#resolve}, dropping only the
     * three {@code -1} sentinels and rendering explicit {@code durationSeconds} as an ISO duration.
     *
     * @param scenario validated scenario annotation
     * @return immutable map of REL-1 setting key names to canonical string values
     */
    static Map<String, String> toAnnotationSettings(ReleaseScenario scenario) {
        Objects.requireNonNull(scenario, "scenario");
        Map<String, String> map = new LinkedHashMap<>();
        map.put("level", scenario.level().name());
        map.put("mode", scenario.mode().name());
        map.put("parallelism", Integer.toString(scenario.parallelism()));
        if (scenario.iterations() != -1L) {
            map.put("iterations", Long.toString(scenario.iterations()));
        }
        if (scenario.durationSeconds() != -1L) {
            map.put("duration", Duration.ofSeconds(scenario.durationSeconds()).toString());
        }
        if (scenario.ratePerSecond() != -1) {
            map.put("ratePerSecond", Integer.toString(scenario.ratePerSecond()));
        }
        return Map.copyOf(map);
    }
}
