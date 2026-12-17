package io.github.izuloom.korda.release.internal.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.ArtifactVerifier;
import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseGate;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies R11, R12, R26 (MatrixPermutationTest), and R36 job-swap detection: freshness TTL
 * boundary, missing/skipped/expired INCOMPLETE rules, FAIL > INCOMPLETE > PASS precedence, sticky
 * prior failures, duplicate cells, empty evidence digest, row permutation determinism, and
 * {@link ArtifactVerifier} integration.
 */
final class MatrixPermutationTest {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String EMPTY_EVIDENCE_SHA =
            "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945";
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final Instant START = Instant.parse("2026-12-16T11:58:00Z");
    private static final Instant FRESH_END = Instant.parse("2026-12-16T11:59:00Z");
    private static final Instant STALE_END = Instant.parse("2026-12-16T11:58:59Z");
    private static final Instant FUTURE_END = Instant.parse("2026-12-16T12:00:01Z");

    /** Verifies R11 and R26: two targets fresh within 60s TTL pass; 61s stale, missing, empty yield INCOMPLETE; future/prior failure/duplicate yield FAIL. */
    @Test
    void verifiesR11R12AndR26MatrixPermutationsAndPrecedence() throws IOException {
        ScenarioKey keyA = new ScenarioKey("verify.core", "linux-x64");
        ScenarioKey keyB = new ScenarioKey("verify.core", "macos-arm64");
        Settings once = new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofMinutes(5), 0L, Set.of());

        FileEntry entry = new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA);
        CandidateSet set = new CandidateSet("rel1", COMMIT, List.of(entry),
                CanonicalDigest.candidateDigest("rel1", COMMIT, List.of(entry)));
        Policy raw = new Policy("0".repeat(64), Set.of(keyA, keyB), Map.of(keyA, once, keyB, once),
                Set.of("scenario"), Duration.ofSeconds(60), 2);
        String pSha = CanonicalDigest.policyDigest(raw);
        Policy policy = new Policy(pSha, Set.of(keyA, keyB), Map.of(keyA, once, keyB, once),
                Set.of("scenario"), Duration.ofSeconds(60), 2);
        ReleasePlan plan = ReleasePlan.resolve(policy, once, Map.of(), Map.of(), Map.of());

        Identity idA = new Identity("rel1", COMMIT, "tag1", "p1", "job-a", 1, set.digest(), pSha, plan.planDigest());
        Identity idB = new Identity("rel1", COMMIT, "tag1", "p1", "job-b", 1, set.digest(), pSha, plan.planDigest());
        Set<Identity> roster = Set.of(idA, idB);

        Counts okCounts = new Counts(1, 1, 1, 0, 0, 0, 0, 0, 1_000L, List.of());
        ArtifactVerifier verifier = (cand, id, key) -> new Evidence(
                id, key, "scenario", "1.0.0", START, FRESH_END, 0, Verdict.PASS,
                okCounts, "1".repeat(64), "e".repeat(64), CanonicalDigest.cleanupRef(id, key), List.of());

        Evidence evA = verifier.verify(set, idA, keyA);
        Evidence evB = verifier.verify(set, idB, keyB);

        // Baseline PASS at exact 60s boundary (11:59:00Z vs 12:00:00Z), identical across permutations!
        Decision d1 = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evA, evB), NOW);
        Decision d2 = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evB, evA), NOW);
        assertEquals(Verdict.PASS, d1.verdict());
        assertEquals(d1, d2);
        assertTrue(d1.findings().isEmpty());

        // R26: End B at 11:58:59Z (61s old) -> INCOMPLETE (EVIDENCE_EXPIRED).
        Evidence staleB = new Evidence(idB, keyB, "scenario", "1.0.0", START, STALE_END, 0, Verdict.PASS,
                okCounts, "1".repeat(64), "e".repeat(64), CanonicalDigest.cleanupRef(idB, keyB), List.of());
        Decision dStale = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evA, staleB), NOW);
        assertEquals(Verdict.INCOMPLETE, dStale.verdict());
        assertTrue(dStale.findings().stream().anyMatch(f -> "EVIDENCE_EXPIRED".equals(f.code())));

        // R11: Omit one target -> INCOMPLETE (no cross-target credit).
        Decision dMissing = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evA), NOW);
        assertEquals(Verdict.INCOMPLETE, dMissing.verdict());
        assertTrue(dMissing.findings().stream().anyMatch(f -> "MISSING_INPUT".equals(f.code())));

        // R26: Empty observation array -> exact golden digest and INCOMPLETE.
        Decision dEmpty = ReleaseGate.evaluate(policy, plan, set, roster, List.of(), NOW);
        assertEquals(Verdict.INCOMPLETE, dEmpty.verdict());
        assertEquals(EMPTY_EVIDENCE_SHA, dEmpty.evidenceDigest());

        // R26: Future end timestamp -> TIME_CONFLICT, FAIL.
        Evidence futureB = new Evidence(idB, keyB, "scenario", "1.0.0", START, FUTURE_END, 0, Verdict.PASS,
                okCounts, "1".repeat(64), "e".repeat(64), CanonicalDigest.cleanupRef(idB, keyB), List.of());
        Decision dFuture = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evA, futureB), NOW);
        assertEquals(Verdict.FAIL, dFuture.verdict());
        assertTrue(dFuture.findings().stream().anyMatch(f -> "TIME_CONFLICT".equals(f.code())));

        // R12: Assertion failure on A + missing target B -> FAIL, reporting BOTH failure AND missing cell!
        Evidence failA = new Evidence(idA, keyA, "scenario", "1.0.0", START, FRESH_END, 1, Verdict.FAIL,
                new Counts(1, 1, 0, 1, 0, 0, 0, 0, 1_000L, List.of()),
                "1".repeat(64), "e".repeat(64), CanonicalDigest.cleanupRef(idA, keyA),
                List.of(new Finding("ASSERTION", "pass", "fail", OptionalLong.of(0L))));
        Decision dFailAndMissing = ReleaseGate.evaluate(policy, plan, set, roster, List.of(failA), NOW);
        assertEquals(Verdict.FAIL, dFailAndMissing.verdict());
        assertTrue(dFailAndMissing.findings().stream().anyMatch(f -> "ASSERTION".equals(f.code())));
        assertTrue(dFailAndMissing.findings().stream().anyMatch(f -> "MISSING_INPUT".equals(f.code())));

        // R12: Sticky prior failed attempt 1 followed by passing attempt 2 -> FAIL (PRIOR_FAILURE).
        Identity idA2 = new Identity("rel1", COMMIT, "tag1", "p1", "job-a", 2, set.digest(), pSha, plan.planDigest());
        Evidence passA2 = verifier.verify(set, idA2, keyA);
        Decision dSticky = ReleaseGate.evaluate(policy, plan, set, Set.of(idA, idA2, idB),
                List.of(failA, passA2, evB), NOW);
        assertEquals(Verdict.FAIL, dSticky.verdict());
        assertTrue(dSticky.findings().stream().anyMatch(f -> "PRIOR_FAILURE".equals(f.code())));

        // R12: Duplicate cell observation -> FAIL (DUPLICATE_CELL).
        Decision dDup = ReleaseGate.evaluate(policy, plan, set, roster, List.of(evA, evA, evB), NOW);
        assertEquals(Verdict.FAIL, dDup.verdict());
        assertTrue(dDup.findings().stream().anyMatch(f -> "DUPLICATE_CELL".equals(f.code())));

        // R36: Trusted assignment map catches swapped jobs even when both IDs are authorized!
        Map<Matrix.Cell, Identity> trustedAssignments = Map.of(
                new Matrix.Cell(keyA, "scenario"), idA,
                new Matrix.Cell(keyB, "scenario"), idB);
        assertTrue(Matrix.matchesAssignment(trustedAssignments, evA));
        Evidence swapped = verifier.verify(set, idB, keyA);
        assertFalse(Matrix.matchesAssignment(trustedAssignments, swapped));
    }
}
