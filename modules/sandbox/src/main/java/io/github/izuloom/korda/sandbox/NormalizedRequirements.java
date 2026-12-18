package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private normalization and deterministic capability-proof reduction engine backing
 * {@link Admission#decide(SandboxSpec, WorkspaceLease, CapabilityReport, Instant)}.
 */
final class NormalizedRequirements {

    /** Hard numeric limit features whose unmet mandatory gaps yield {@code LIMIT_UNENFORCEABLE}. */
    static final EnumSet<Feature> NUMERIC_FEATURES =
            EnumSet.of(
                    Feature.CPU,
                    Feature.MEMORY,
                    Feature.PIDS,
                    Feature.DISK,
                    Feature.VRAM,
                    Feature.WALL);

    /** Maximum diagnostic issue window from {@code now} (30 seconds). */
    private static final long DIAGNOSTIC_WINDOW_MILLIS = 30_000L;

    /** Prevents instantiation of this stateless helper. */
    private NormalizedRequirements() {}

    /**
     * Normalizes {@code spec}'s requested requirements with mandatory baseline pins derived from
     * {@code spec} and {@code lease}, returning them sorted by exact ASCII {@link Feature#name()}.
     *
     * @param spec validated sandbox specification
     * @param lease matching active workspace lease
     * @return immutable list of normalized effective requirements sorted by {@link Feature#name()}
     * @throws IllegalArgumentException if any supplied baseline value conflicts with pinned metadata or {@link Mode#ONE_SHOT} supplies {@link Feature#REUSE}
     */
    static List<Requirement> normalize(SandboxSpec spec, WorkspaceLease lease) {
        EnumMap<Feature, Requirement> byFeature = new EnumMap<>(Feature.class);
        for (Requirement req : spec.requirements()) {
            byFeature.put(req.feature(), req);
        }

        String mappingDigest = lease.mappingDigest();
        String toolDigest = spec.toolDigest();
        String envDigest = SandboxValidation.environmentKeysDigest(spec.environmentKeys());
        long ttlMillis = spec.ttl().toMillis();

        // Mandatory baseline: FILESYSTEM must match lease.mappingDigest().
        Requirement fsReq = byFeature.get(Feature.FILESYSTEM);
        if (fsReq != null && !mappingDigest.equals(fsReq.value())) {
            throw new IllegalArgumentException("FILESYSTEM requirement conflicts with lease mappingDigest");
        }
        byFeature.put(Feature.FILESYSTEM, new Requirement(Feature.FILESYSTEM, mappingDigest, true));

        // Mandatory baseline: TOOL_IDENTITY must match spec.toolDigest().
        Requirement toolReq = byFeature.get(Feature.TOOL_IDENTITY);
        if (toolReq != null && !toolDigest.equals(toolReq.value())) {
            throw new IllegalArgumentException("TOOL_IDENTITY requirement conflicts with spec toolDigest");
        }
        byFeature.put(Feature.TOOL_IDENTITY, new Requirement(Feature.TOOL_IDENTITY, toolDigest, true));

        // Mandatory baseline: ENVIRONMENT must match framed sorted environmentKeys digest.
        Requirement envReq = byFeature.get(Feature.ENVIRONMENT);
        if (envReq != null && !envDigest.equals(envReq.value())) {
            throw new IllegalArgumentException("ENVIRONMENT requirement conflicts with spec environmentKeys");
        }
        byFeature.put(Feature.ENVIRONMENT, new Requirement(Feature.ENVIRONMENT, envDigest, true));

        // Mandatory baseline: PROCESS_TREE is always required="required".
        byFeature.put(Feature.PROCESS_TREE, new Requirement(Feature.PROCESS_TREE, "required", true));

        // Mandatory baseline: NETWORK defaults to "deny"; any supplied NETWORK is forced mandatory.
        Requirement netReq = byFeature.get(Feature.NETWORK);
        String netValue = netReq == null ? "deny" : netReq.value();
        byFeature.put(Feature.NETWORK, new Requirement(Feature.NETWORK, netValue, true));

        // Mandatory baseline: WALL is min(spec.ttl(), requested WALL) and always mandatory.
        Requirement wallReq = byFeature.get(Feature.WALL);
        long effectiveWallMs = ttlMillis;
        if (wallReq != null) {
            long requestedWallMs = SandboxValidation.parseCanonicalPositiveLong(wallReq.value(), "WALL");
            effectiveWallMs = Math.min(ttlMillis, requestedWallMs);
        }
        byFeature.put(
                Feature.WALL,
                new Requirement(Feature.WALL, Long.toString(effectiveWallMs), true));

        // Mode-specific REUSE handling.
        Requirement reuseReq = byFeature.get(Feature.REUSE);
        if (spec.mode() == Mode.ONE_SHOT) {
            if (reuseReq != null) {
                throw new IllegalArgumentException("REUSE requirement conflicts with ONE_SHOT mode");
            }
        } else {
            byFeature.put(Feature.REUSE, new Requirement(Feature.REUSE, "required", true));
        }

        List<Requirement> sorted = new ArrayList<>(byFeature.values());
        sorted.sort(Comparator.comparing(r -> r.feature().name()));
        return List.copyOf(sorted);
    }

    /**
     * Evaluates {@code effective} requirements against {@code report} at UTC instant {@code now},
     * reducing proofs independently of evidence list ordering and computing denial priority and
     * earliest mandatory expiry.
     *
     * @param spec sandbox specification
     * @param lease active matching workspace lease
     * @param report target capability report
     * @param now evaluation UTC millisecond instant
     * @param effective normalized requirements sorted by {@link Feature#name()}
     * @return reduced decision components
     */
    static ReductionResult evaluate(
            SandboxSpec spec,
            WorkspaceLease lease,
            CapabilityReport report,
            Instant now,
            List<Requirement> effective) {
        boolean reportValid =
                report.target().equals(spec.workspace().target())
                        && !now.isBefore(report.observedAt())
                        && now.isBefore(report.expiresAt());

        if (!reportValid) {
            List<Feature> gaps = new ArrayList<>();
            for (Requirement req : effective) {
                if (req.required()) {
                    gaps.add(req.feature());
                }
            }
            return new ReductionResult(
                    List.copyOf(gaps),
                    java.util.Optional.of("ISOLATION_UNAVAILABLE"),
                    now);
        }

        // Index report evidence strictly by Feature for features in effective; ignore unrelated features.
        EnumMap<Feature, Set<Evidence>> proofsByFeature = new EnumMap<>(Feature.class);
        EnumSet<Feature> requestedSet = EnumSet.noneOf(Feature.class);
        for (Requirement req : effective) {
            requestedSet.add(req.feature());
            proofsByFeature.put(req.feature(), new LinkedHashSet<>());
        }
        for (Evidence ev : report.evidence()) {
            if (requestedSet.contains(ev.feature())) {
                proofsByFeature.get(ev.feature()).add(ev);
            }
        }

        List<Feature> gaps = new ArrayList<>();
        boolean hasHardNonNumericGap = false;
        boolean hasHardNumericGap = false;

        Instant earliestExpiry = minInstant(lease.expiresAt(), report.expiresAt());
        Instant windowCap = Instant.ofEpochMilli(Math.addExact(now.toEpochMilli(), DIAGNOSTIC_WINDOW_MILLIS));
        earliestExpiry = minInstant(earliestExpiry, windowCap);

        for (Requirement req : effective) {
            Set<Evidence> proofs = proofsByFeature.get(req.feature());
            Instant featureExpiry = reduceFeatureProofs(req, proofs, now);
            if (featureExpiry == null) {
                gaps.add(req.feature());
                if (req.required()) {
                    if (NUMERIC_FEATURES.contains(req.feature())) {
                        hasHardNumericGap = true;
                    } else {
                        hasHardNonNumericGap = true;
                    }
                }
            } else if (req.required()) {
                // Optional observations never shorten an otherwise valid decision's expiry.
                earliestExpiry = minInstant(earliestExpiry, featureExpiry);
            }
        }

        java.util.Optional<String> denial;
        if (hasHardNonNumericGap) {
            denial = java.util.Optional.of("ISOLATION_UNAVAILABLE");
        } else if (hasHardNumericGap) {
            denial = java.util.Optional.of("LIMIT_UNENFORCEABLE");
        } else {
            denial = java.util.Optional.empty();
        }

        Instant decisionExpiry = denial.isPresent() ? now : earliestExpiry;
        return new ReductionResult(List.copyOf(gaps), denial, decisionExpiry);
    }

    /**
     * Reduces all distinct proofs for one requested {@link Feature}: every assertion must match the
     * exact canonical value, hold {@link Assurance#ENFORCED}, and satisfy
     * {@code observedAt <= now < expiresAt}. Any stale, future, conflicting, or differently valued
     * proof makes the entire feature {@code UNKNOWN} (returns {@code null}).
     *
     * @param req normalized requirement
     * @param proofs deduplicated proof set for {@code req.feature()}
     * @param now evaluation instant
     * @return earliest proof expiration if unambiguously satisfied, or {@code null} when unmet
     */
    private static Instant reduceFeatureProofs(
            Requirement req, Set<Evidence> proofs, Instant now) {
        if (proofs == null || proofs.isEmpty()) {
            return null;
        }
        Instant earliest = null;
        for (Evidence ev : proofs) {
            if (!req.value().equals(ev.value())) {
                return null;
            }
            if (ev.assurance() != Assurance.ENFORCED) {
                return null;
            }
            if (now.isBefore(ev.observedAt()) || !now.isBefore(ev.expiresAt())) {
                return null;
            }
            earliest = earliest == null ? ev.expiresAt() : minInstant(earliest, ev.expiresAt());
        }
        return earliest;
    }

    /**
     * Returns the earlier of two non-null instants.
     *
     * @param a first instant
     * @param b second instant
     * @return earlier instant
     */
    private static Instant minInstant(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    /**
     * Immutable output of capability proof reduction.
     *
     * @param gaps sorted list of unmet requested features
     * @param denial optional closed-set denial code
     * @param expiresAt effective decision expiration instant
     */
    record ReductionResult(
            List<Feature> gaps,
            java.util.Optional<String> denial,
            Instant expiresAt) {}
}
