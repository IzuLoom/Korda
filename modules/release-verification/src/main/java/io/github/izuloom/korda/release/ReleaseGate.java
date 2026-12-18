package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.gate.Evaluator;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Stateless, deterministic release gate adjudication engine.
 *
 * <p>Performs zero clock or network reads. Evaluates a frozen policy, plan, candidate set,
 * nonempty expected job identity roster, and authenticated evidence rows at a host-supplied
 * trusted UTC instant {@code now}. Non-instantiable.
 */
public final class ReleaseGate {

    /** Prevents instantiation of this stateless release gate utility. */
    private ReleaseGate() {
        throw new UnsupportedOperationException("ReleaseGate is non-instantiable");
    }

    /**
     * Deterministically adjudicates release readiness over authenticated evidence records.
     *
     * <p>Recomputes policy, plan and candidate manifest digests and validates each policy floor.
     * The host authenticates the job assignment and cleanup receipt for each observation first.
     * This method checks that every expected job
     * identity is represented, evaluates required {@code (key, producer)} cell coverage, freshness
     * at {@code now}, execution counts, terminal verdicts, duplicate cells, and historical failed
     * attempts. A passing label cannot override a failure or missing receipt. A cancellation
     * without independent failure is incomplete. Precedence is {@link Verdict#FAIL} over {@link Verdict#INCOMPLETE} over
     * {@link Verdict#PASS}. An empty observation list returns {@link Verdict#INCOMPLETE} (unless
     * global binding hashes conflict, which yields {@link Verdict#FAIL}). Unknown jobs are never
     * treated as authorized.
     *
     * @param policy protected release policy defining required keys, floors, producers, and maxAge
     * @param plan normalized release plan for {@code policy}
     * @param set sealed candidate inventory bound to this release
     * @param expected nonempty set of authorized job identities
     * @param evidence authenticated evidence records to adjudicate
     * @param now trusted UTC evaluation timestamp
     * @return immutable {@link Decision} containing verdict, ordered findings, and canonical
     *     evidence array digest
     * @throws NullPointerException if any argument or collection element is null
     * @throws IllegalArgumentException if {@code expected} is empty
     */
    public static Decision evaluate(
            Policy policy,
            ReleasePlan plan,
            CandidateSet set,
            Set<Identity> expected,
            List<Evidence> evidence,
            Instant now) {
        return Evaluator.evaluate(policy, plan, set, expected, evidence, now);
    }
}
