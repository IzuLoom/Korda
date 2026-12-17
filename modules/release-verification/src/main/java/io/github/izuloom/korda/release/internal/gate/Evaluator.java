package io.github.izuloom.korda.release.internal.gate;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Stateless, deterministic release gate adjudication engine backing
 * {@link io.github.izuloom.korda.release.ReleaseGate#evaluate}.
 */
public final class Evaluator {

    /** Prevents instantiation of this stateless evaluator. */
    private Evaluator() {}

    /**
     * Evaluates a frozen policy, plan, candidate set, expected job roster, and authenticated
     * evidence list at trusted UTC instant {@code now}, enforcing {@code FAIL > INCOMPLETE > PASS}
     * precedence and deterministic finding order across any input permutation.
     *
     * @param policy protected release policy
     * @param plan normalized release plan
     * @param set sealed candidate inventory
     * @param expected nonempty authorized job identity roster
     * @param evidence authenticated evidence records
     * @param now trusted UTC evaluation timestamp
     * @return immutable {@link Decision}
     */
    public static Decision evaluate(
            Policy policy,
            ReleasePlan plan,
            CandidateSet set,
            Set<Identity> expected,
            List<Evidence> evidence,
            Instant now) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(now, "now");

        Set<Identity> expectedSet = Set.copyOf(expected);
        if (expectedSet.isEmpty()) {
            throw new IllegalArgumentException("expected identity roster must not be empty");
        }
        List<Evidence> sortedEvidence = CanonicalDigest.sortEvidence(evidence);
        String evidenceDigest = CanonicalDigest.evidenceArrayDigest(sortedEvidence);

        List<Matrix.ScopedFinding> scopedFindings = new ArrayList<>();
        boolean hasFail = false;
        boolean hasIncomplete = false;

        // 1. Validate global cryptographic bindings between policy, plan, and candidate set.
        if (!plan.policyDigest().equals(policy.digest())) {
            hasFail = true;
            scopedFindings.add(new Matrix.ScopedFinding(
                    null, new Finding("IDENTITY_MISMATCH", "plan.policyDigest=" + policy.digest(),
                            "plan.policyDigest=" + plan.policyDigest(), OptionalLong.empty())));
        }
        String computedPlanDigest = CanonicalDigest.planDigest(plan);
        if (!plan.planDigest().equals(computedPlanDigest)) {
            hasFail = true;
            scopedFindings.add(new Matrix.ScopedFinding(
                    null, new Finding("PAYLOAD_CHANGED", "planDigest=" + computedPlanDigest,
                            "planDigest=" + plan.planDigest(), OptionalLong.empty())));
        }
        String computedCandidateDigest = CanonicalDigest.candidateDigest(set);
        if (!set.digest().equals(computedCandidateDigest)) {
            hasFail = true;
            scopedFindings.add(new Matrix.ScopedFinding(
                    null, new Finding("PAYLOAD_CHANGED", "candidateDigest=" + computedCandidateDigest,
                            "candidateDigest=" + set.digest(), OptionalLong.empty())));
        }

        // Map resolved scenarios and verify plan covers policy.required().
        Map<ScenarioKey, Resolved> resolvedByKey = new HashMap<>();
        for (Resolved r : plan.scenarios()) {
            resolvedByKey.put(r.key(), r);
        }
        if (!resolvedByKey.keySet().equals(policy.required())) {
            hasFail = true;
            scopedFindings.add(new Matrix.ScopedFinding(
                    null, new Finding("IDENTITY_MISMATCH", "plan keys match policy.required",
                            "plan keys mismatch", OptionalLong.empty())));
        }

        // 2. Validate expected job roster consistency (single release, commit, tag, pipeline, hashes).
        List<Identity> sortedExpected = new ArrayList<>(expectedSet);
        sortedExpected.sort((a, b) -> {
            int c = Validation.compareUtf8(a.job(), b.job());
            return c != 0 ? c : Integer.compare(a.attempt(), b.attempt());
        });
        String rosterTag = sortedExpected.get(0).tag();
        String rosterPipeline = sortedExpected.get(0).pipeline();
        for (Identity id : sortedExpected) {
            if (!id.releaseId().equals(set.releaseId())
                    || !id.commit().equals(set.commit())
                    || !id.candidateDigest().equals(set.digest())
                    || !id.policyDigest().equals(policy.digest())
                    || !id.planDigest().equals(plan.planDigest())
                    || !id.tag().equals(rosterTag)
                    || !id.pipeline().equals(rosterPipeline)) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        null, new Finding("IDENTITY_MISMATCH",
                                "roster bound to " + set.releaseId() + ":" + set.commit(),
                                "job=" + id.job() + "@" + id.attempt(), OptionalLong.empty())));
            }
        }

        // 3. Build required matrix cells = policy.required() x policy.requiredProducers().
        Set<Matrix.Cell> requiredCells = new LinkedHashSet<>();
        List<ScenarioKey> sortedKeys = new ArrayList<>(policy.required());
        sortedKeys.sort(Validation::compareScenarioKey);
        List<String> sortedProducers = new ArrayList<>(policy.requiredProducers());
        sortedProducers.sort(Validation::compareUtf8);
        for (ScenarioKey k : sortedKeys) {
            for (String prod : sortedProducers) {
                requiredCells.add(new Matrix.Cell(k, prod));
            }
        }

        if (sortedEvidence.isEmpty()) {
            hasIncomplete = true;
            for (Matrix.Cell cell : requiredCells) {
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("MISSING_INPUT", cell.label(), "absent", OptionalLong.empty())));
            }
            for (Identity missingId : sortedExpected) {
                scopedFindings.add(new Matrix.ScopedFinding(
                        null, new Finding("MISSING_INPUT",
                                "identity:" + missingId.job() + "@" + missingId.attempt(),
                                "absent", OptionalLong.empty())));
            }
            return buildDecision(hasFail, hasIncomplete, scopedFindings, evidenceDigest);
        }

        // 4. Group observations by cell and evaluate every row independently.
        Map<Matrix.Cell, List<Evidence>> byCell = new LinkedHashMap<>();
        Set<Identity> observedExpectedIdentities = new HashSet<>();

        for (Evidence row : sortedEvidence) {
            Matrix.Cell cell = new Matrix.Cell(row.key(), row.producer());
            byCell.computeIfAbsent(cell, ignored -> new ArrayList<>()).add(row);

            boolean authorizedId = expectedSet.contains(row.identity());
            if (!authorizedId) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("IDENTITY_MISMATCH", "authorized roster identity",
                                "unknown:" + row.identity().job() + "@" + row.identity().attempt(),
                                OptionalLong.empty())));
            } else {
                observedExpectedIdentities.add(row.identity());
            }

            if (!row.identity().releaseId().equals(set.releaseId())
                    || !row.identity().commit().equals(set.commit())
                    || !row.identity().candidateDigest().equals(set.digest())
                    || !row.identity().policyDigest().equals(policy.digest())
                    || !row.identity().planDigest().equals(plan.planDigest())) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("IDENTITY_MISMATCH",
                                "candidate=" + set.digest() + ",plan=" + plan.planDigest(),
                                "candidate=" + row.identity().candidateDigest() + ",plan=" + row.identity().planDigest(),
                                OptionalLong.empty())));
            }

            if (!requiredCells.contains(cell)) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("IDENTITY_MISMATCH", "required matrix cell",
                                "unexpected:" + cell.label(), OptionalLong.empty())));
            }

            // Timestamp validity and freshness at trusted now.
            if (row.end().isBefore(row.start()) || row.end().isAfter(now) || row.start().isAfter(now)) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("TIME_CONFLICT",
                                "start<=end<=now(" + now + ")",
                                "start=" + row.start() + ",end=" + row.end(), OptionalLong.empty())));
            } else {
                Duration age = Duration.between(row.end(), now);
                if (age.compareTo(policy.maxAge()) > 0) {
                    hasIncomplete = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("EVIDENCE_EXPIRED",
                                    "age<=" + policy.maxAge(), "age=" + age, OptionalLong.empty())));
                }
            }

            // Process exit status.
            if (row.exit() != 0) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("PROCESS_EXIT", "exit=0", "exit=" + row.exit(), OptionalLong.empty())));
            }

            // Producer-reported verdict and findings.
            if (row.verdict() == Verdict.FAIL) {
                hasFail = true;
                if (row.findings().isEmpty()) {
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("ASSERTION", "PASS", "FAIL", OptionalLong.empty())));
                } else {
                    for (Finding f : row.findings()) {
                        scopedFindings.add(new Matrix.ScopedFinding(cell, f));
                    }
                }
            } else if (row.verdict() == Verdict.INCOMPLETE) {
                hasIncomplete = true;
                if (row.findings().isEmpty()) {
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("NOT_EXECUTED", "PASS", "INCOMPLETE", OptionalLong.empty())));
                } else {
                    for (Finding f : row.findings()) {
                        scopedFindings.add(new Matrix.ScopedFinding(cell, f));
                    }
                }
            } else {
                // Row claims PASS: verify counters against resolved settings.
                if (row.counts().failed() > 0L) {
                    hasFail = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("ASSERTION", "failed=0", "failed=" + row.counts().failed(), OptionalLong.empty())));
                }
                if (row.counts().cancelled() > 0L) {
                    hasIncomplete = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("NOT_EXECUTED", "cancelled=0", "cancelled=" + row.counts().cancelled(), OptionalLong.empty())));
                }
                Resolved resolved = resolvedByKey.get(row.key());
                if (resolved != null) {
                    if (evaluateCounts(cell, resolved.effective(), row, scopedFindings)) {
                        hasFail = true;
                    }
                }
            }
        }

        // 5. Inspect per-cell duplicates, multiple jobs, and sticky prior-attempt failures.
        for (Map.Entry<Matrix.Cell, List<Evidence>> entry : byCell.entrySet()) {
            Matrix.Cell cell = entry.getKey();
            List<Evidence> rows = entry.getValue();
            if (rows.size() <= 1) {
                continue;
            }
            Set<String> distinctJobs = new HashSet<>();
            Map<String, Integer> countByJobAttempt = new HashMap<>();
            int maxAttempt = 0;
            for (Evidence r : rows) {
                distinctJobs.add(r.identity().job());
                String ja = r.identity().job() + "#" + r.identity().attempt();
                countByJobAttempt.merge(ja, 1, Integer::sum);
                if (r.identity().attempt() > maxAttempt) {
                    maxAttempt = r.identity().attempt();
                }
            }
            if (distinctJobs.size() > 1) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("DUPLICATE_CELL", "single terminal job for " + cell.label(),
                                "jobs=" + distinctJobs.size(), OptionalLong.empty())));
            }
            for (Map.Entry<String, Integer> jaEntry : countByJobAttempt.entrySet()) {
                if (jaEntry.getValue() > 1) {
                    hasFail = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("DUPLICATE_CELL", "unique terminal observation for " + jaEntry.getKey(),
                                    "count=" + jaEntry.getValue(), OptionalLong.empty())));
                }
            }
            // Sticky prior failed attempt rule (R12 / REL-1.3).
            for (Evidence r : rows) {
                if (r.identity().attempt() < maxAttempt) {
                    boolean priorFailed = r.verdict() == Verdict.FAIL
                            || r.exit() != 0
                            || r.counts().failed() > 0L;
                    if (priorFailed) {
                        hasFail = true;
                        scopedFindings.add(new Matrix.ScopedFinding(
                                cell, new Finding("PRIOR_FAILURE",
                                        "no prior failed attempts for " + cell.label(),
                                        "attempt=" + r.identity().attempt() + ":verdict=" + r.verdict().name(),
                                        OptionalLong.empty())));
                    }
                }
            }
        }

        // 6. Check missing required cells.
        for (Matrix.Cell cell : requiredCells) {
            if (!byCell.containsKey(cell)) {
                hasIncomplete = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("MISSING_INPUT", cell.label(), "absent", OptionalLong.empty())));
            }
        }

        // 7. Require every expected job identity in the roster to be represented.
        for (Identity id : sortedExpected) {
            if (!observedExpectedIdentities.contains(id)) {
                hasIncomplete = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        null, new Finding("MISSING_INPUT",
                                "identity:" + id.job() + "@" + id.attempt(), "absent", OptionalLong.empty())));
            }
        }

        return buildDecision(hasFail, hasIncomplete, scopedFindings, evidenceDigest);
    }

    /**
     * Validates a passing evidence record's sealed {@link Counts} against its resolved
     * {@link Settings} thresholds and bucket rate tolerances.
     *
     * @param cell owning matrix cell
     * @param settings resolved scenario settings
     * @param row evidence record claiming PASS
     * @param scopedFindings list receiving threshold findings
     * @return true if any threshold failure was recorded
     */
    private static boolean evaluateCounts(
            Matrix.Cell cell,
            Settings settings,
            Evidence row,
            List<Matrix.ScopedFinding> scopedFindings) {
        Counts c = row.counts();
        boolean failed = false;

        // External adapters (non-scenario producers) emit ONCE counts; scenario runner enforces full mode.
        if (!"scenario".equals(row.producer())) {
            if (c.succeeded() < 1L) {
                failed = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("COUNT_SHORTFALL", "succeeded>=1", "succeeded=" + c.succeeded(), OptionalLong.empty())));
            }
            return failed;
        }

        Mode mode = settings.mode();
        switch (mode) {
            case ONCE -> {
                if (c.succeeded() != 1L) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("COUNT_SHORTFALL", "succeeded=1", "succeeded=" + c.succeeded(), OptionalLong.empty())));
                }
            }
            case COUNT -> {
                long required = settings.iterations().orElse(Validation.levelCount(settings.level()));
                if (c.succeeded() < required) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("COUNT_SHORTFALL", "succeeded>=" + required, "succeeded=" + c.succeeded(), OptionalLong.empty())));
                }
            }
            case DURATION -> {
                long durNanos = Validation.toNanosChecked(settings.duration().orElseThrow(), "duration");
                if (c.succeeded() < 1L) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("COUNT_SHORTFALL", "succeeded>=1", "succeeded=" + c.succeeded(), OptionalLong.empty())));
                }
                if (c.activeNanos() < durNanos) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("DURATION_SHORTFALL", "activeNanos>=" + durNanos,
                                    "activeNanos=" + c.activeNanos(), OptionalLong.empty())));
                }
            }
            case BOTH -> {
                long required = settings.iterations().orElse(Validation.levelCount(settings.level()));
                long durNanos = Validation.toNanosChecked(settings.duration().orElseThrow(), "duration");
                if (c.succeeded() < required) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("COUNT_SHORTFALL", "succeeded>=" + required, "succeeded=" + c.succeeded(), OptionalLong.empty())));
                }
                if (c.activeNanos() < durNanos) {
                    failed = true;
                    scopedFindings.add(new Matrix.ScopedFinding(
                            cell, new Finding("DURATION_SHORTFALL", "activeNanos>=" + durNanos,
                                    "activeNanos=" + c.activeNanos(), OptionalLong.empty())));
                }
            }
        }

        if (settings.ratePerSecond().isPresent()) {
            if (c.buckets().isEmpty()) {
                failed = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("RATE_SHORTFALL", "nonempty buckets", "empty", OptionalLong.empty())));
            } else {
                long keepPpm = 1_000_000L - settings.tolerancePpm();
                for (Bucket b : c.buckets()) {
                    if (b.due() <= 0L) {
                        continue;
                    }
                    long req = (Math.multiplyExact(b.due(), keepPpm) + 999_999L) / 1_000_000L;
                    if (b.completed() < req) {
                        failed = true;
                        scopedFindings.add(new Matrix.ScopedFinding(
                                cell, new Finding("RATE_SHORTFALL",
                                        "second=" + b.second() + ":completed>=" + req,
                                        "second=" + b.second() + ":completed=" + b.completed(),
                                        OptionalLong.empty())));
                    }
                }
            }
        } else if (!c.buckets().isEmpty()) {
            failed = true;
            scopedFindings.add(new Matrix.ScopedFinding(
                    cell, new Finding("RATE_SHORTFALL", "empty buckets for unpaced run",
                            "buckets=" + c.buckets().size(), OptionalLong.empty())));
        }

        return failed;
    }

    /**
     * Sorts scoped findings canonically and builds the final immutable {@link Decision}.
     *
     * @param hasFail whether any FAIL condition occurred
     * @param hasIncomplete whether any INCOMPLETE condition occurred
     * @param scopedFindings collected findings
     * @param evidenceDigest canonical evidence array SHA-256
     * @return immutable decision
     */
    private static Decision buildDecision(
            boolean hasFail,
            boolean hasIncomplete,
            List<Matrix.ScopedFinding> scopedFindings,
            String evidenceDigest) {
        scopedFindings.sort(Matrix.scopedFindingComparator());
        List<Finding> ordered = new ArrayList<>(scopedFindings.size());
        for (Matrix.ScopedFinding sf : scopedFindings) {
            ordered.add(sf.finding());
        }
        Verdict verdict;
        if (hasFail) {
            verdict = Verdict.FAIL;
        } else if (hasIncomplete) {
            verdict = Verdict.INCOMPLETE;
        } else {
            verdict = Verdict.PASS;
        }
        return new Decision(verdict, ordered, evidenceDigest);
    }
}
