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
import io.github.izuloom.korda.release.internal.plan.FloorValidator;
import io.github.izuloom.korda.release.internal.run.BucketClock;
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
        if (!FloorValidator.matchesCanonicalDigest(policy)) {
            hasFail = true;
            scopedFindings.add(new Matrix.ScopedFinding(null, new Finding(
                    "PAYLOAD_CHANGED", "approved policy digest", "policy fields changed", OptionalLong.empty())));
        }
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
            try {
                FloorValidator.validateAgainstFloor(policy, r.key(), r.effective());
            } catch (IllegalArgumentException invalidFloor) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(null, new Finding(
                        "IDENTITY_MISMATCH", "protected floor", r.key().id() + "@" + r.key().target(),
                        OptionalLong.empty())));
            }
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

            // Preserve independent negative facts even when the producer labels the row PASS.
            hasFail |= row.verdict() == Verdict.FAIL;
            hasIncomplete |= row.verdict() == Verdict.INCOMPLETE;
            for (Finding finding : row.findings()) {
                scopedFindings.add(new Matrix.ScopedFinding(cell, finding));
                switch (finding.code()) {
                    case "ASSERTION", "PROCESS_EXIT", "TIMEOUT", "ADMISSION_TIMEOUT", "CLEANUP_FAILED",
                            "PRIOR_FAILURE", "IDENTITY_MISMATCH", "PAYLOAD_CHANGED", "DUPLICATE_CELL",
                            "TIME_CONFLICT", "RATE_SHORTFALL", "DURATION_SHORTFALL", "COUNT_SHORTFALL" ->
                            hasFail = true;
                    default -> hasIncomplete = true;
                }
            }
            if (row.verdict() != Verdict.PASS && row.findings().isEmpty()) {
                String code = row.verdict() == Verdict.FAIL ? "ASSERTION" : "NOT_EXECUTED";
                scopedFindings.add(new Matrix.ScopedFinding(cell,
                        new Finding(code, "PASS", row.verdict().name(), OptionalLong.empty())));
            }
            if (row.counts().failed() > 0 && row.verdict() != Verdict.FAIL) {
                hasFail = true;
                scopedFindings.add(new Matrix.ScopedFinding(cell, new Finding(
                        "ASSERTION", "failed=0", "failed=" + row.counts().failed(), OptionalLong.empty())));
            }
            boolean aborted = row.counts().cancelled() > 0
                    || (row.counts().skipped() > 0 && row.counts().buckets().isEmpty());
            if (aborted) {
                hasIncomplete = true;
                scopedFindings.add(new Matrix.ScopedFinding(cell, new Finding(
                        "NOT_EXECUTED", "complete execution", "cancelled or skipped", OptionalLong.empty())));
            } else if (row.verdict() == Verdict.PASS) {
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
            if (c.succeeded() != 1L || !c.buckets().isEmpty()) {
                failed = true;
                scopedFindings.add(new Matrix.ScopedFinding(
                        cell, new Finding("COUNT_SHORTFALL", "one unpaced oracle", "succeeded=" + c.succeeded(), OptionalLong.empty())));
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

        if (c.activeNanos() > settings.deadline().toNanos()) {
            failed = true;
            scopedFindings.add(new Matrix.ScopedFinding(cell, new Finding(
                    "TIMEOUT", "active time within deadline", "deadline exceeded", OptionalLong.empty())));
        }
        if (settings.ratePerSecond().isPresent()) {
            if (!validPacing(settings, c)) {
                failed = true;
                scopedFindings.add(new Matrix.ScopedFinding(cell, new Finding(
                        "RATE_SHORTFALL", "all due slots within tolerance", "invalid pacing timeline",
                        OptionalLong.empty())));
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
     * Reconstructs due slots from the trusted rate and duration, allowing replacement slots for
     * count targets and trailing buckets for delayed completions. The per-second rate bounds each
     * multiplication even for untrusted counters near {@link Long#MAX_VALUE}.
     *
     * @param settings resolved protected settings with a rate
     * @param counts reconciled counters and contiguous buckets
     * @return whether every due slot and credited completion is accounted for
     */
    private static boolean validPacing(Settings settings, Counts counts) {
        int rate = settings.ratePerSecond().orElseThrow();
        long durationSlots = settings.duration().map(d -> Validation.ceilDurationCount(d, rate)).orElse(0L);
        if (counts.buckets().isEmpty() || counts.scheduled() < durationSlots
                || (settings.mode() == Mode.DURATION && counts.scheduled() != durationSlots)) {
            return false;
        }
        long remaining = counts.scheduled();
        long outstanding = 0;
        for (Bucket bucket : counts.buckets()) {
            long due = Math.min(rate, remaining);
            long required = (due * (1_000_000L - settings.tolerancePpm()) + 999_999L) / 1_000_000L;
            outstanding += bucket.started();
            if (bucket.due() != due || bucket.started() > due || bucket.completed() < required
                    || bucket.completed() > outstanding) {
                return false;
            }
            remaining -= due;
            outstanding -= bucket.completed();
        }
        // Compute offsets only after the contiguous bucket list has bounded the slot count.
        if (remaining != 0 || counts.scheduled() == 0 || (settings.mode() != Mode.DURATION && outstanding != 0)) {
            return false;
        }
        // COUNT earns the entire last slot. BOTH may finish on its last start if time is satisfied.
        long boundary = settings.mode() == Mode.COUNT ? counts.scheduled() : counts.scheduled() - 1;
        return counts.activeNanos() >= BucketClock.slotStartNanos(boundary, rate);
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
