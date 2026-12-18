package io.github.izuloom.korda.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * SB-A, SB-D, and SB-G deterministic admission and proof-reduction tests for {@link Admission} and
 * {@link NormalizedRequirements}.
 */
class AdmissionTest {

    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final String EMPTY_ENV_SHA =
            "df3f619804a92fdb4057192dc43dd748ea778adc52bc498ce80524c014b81119";
    private static final String TOOL_DIGEST = "2".repeat(64);
    private static final String POLICY_DIGEST = "1".repeat(64);
    private static final String MAPPING_DIGEST = "a".repeat(64);
    private static final String LAUNCH_DIGEST =
            "bb654a824cf58e2f17e9c6af23965d108d388a297e682dc4ab05f77c0df0bb8e";

    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final WorkspaceRef WS_REF = new WorkspaceRef(TARGET, "w-8", 12L);
    private static final Grant WORK_GRANT =
            new Grant(new FileRef(WS_REF, Area.WORKSPACE, List.of()), Set.of(Access.EXECUTE, Access.READ));

    /** Creates the admission test instance. */
    AdmissionTest() {}

    /**
     * SB-A: frozen UTC {@code 2030-01-01T00:00:00Z} with 60 s proofs, 45 s workspace lease, and
     * 30 s TTL yields unsigned diagnostic cap 30 s; replacing any mandatory feature proof with
     * UNKNOWN, OBSERVE_ONLY, expired, different target, or UNSUPPORTED yields a sorted gap and no
     * ticket; missing hard MEMORY yields {@code LIMIT_UNENFORCEABLE}; adding missing NETWORK yields
     * {@code ISOLATION_UNAVAILABLE} first.
     */
    @Test
    void sbAMandatoryGapsDenialPrecedenceAndDiagnosticCap() {
        WorkspaceLease lease = new WorkspaceLease(new LeaseId("f".repeat(64)), WS_REF, MAPPING_DIGEST, NOW.plusSeconds(45));
        SandboxSpec baseSpec =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);

        CapabilityReport fullReport =
                new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), baselineProofs(NOW, NOW.plusSeconds(60)));
        PolicyDecision ok = Admission.decide(baseSpec, lease, fullReport, NOW);
        assertEquals("", ok.id());
        assertTrue(ok.denial().isEmpty());
        assertTrue(ok.gaps().isEmpty());
        assertEquals(NOW.plusSeconds(30), ok.expiresAt());

        // For every mandatory feature, degrade its proof across UNKNOWN, OBSERVE_ONLY, UNSUPPORTED, expired.
        List<Feature> mandatory =
                List.of(
                        Feature.ENVIRONMENT,
                        Feature.FILESYSTEM,
                        Feature.NETWORK,
                        Feature.PROCESS_TREE,
                        Feature.TOOL_IDENTITY,
                        Feature.WALL);
        for (Feature targetFeature : mandatory) {
            for (Assurance bad : List.of(Assurance.UNKNOWN, Assurance.OBSERVE_ONLY, Assurance.UNSUPPORTED)) {
                List<Evidence> degraded = replaceFeature(baselineProofs(NOW, NOW.plusSeconds(60)), targetFeature, bad, NOW, NOW.plusSeconds(60));
                CapabilityReport r = new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), degraded);
                PolicyDecision d = Admission.decide(baseSpec, lease, r, NOW);
                assertEquals("", d.id());
                assertEquals(List.of(targetFeature), d.gaps());
                assertEquals(
                        targetFeature == Feature.WALL ? "LIMIT_UNENFORCEABLE" : "ISOLATION_UNAVAILABLE",
                        d.denial().orElseThrow());
                assertEquals(NOW, d.expiresAt());
            }
            // Expired at exactly now.
            List<Evidence> expiredList =
                    replaceFeature(baselineProofs(NOW, NOW.plusSeconds(60)), targetFeature, Assurance.ENFORCED, NOW.minusSeconds(10), NOW);
            CapabilityReport rExp = new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), expiredList);
            PolicyDecision dExp = Admission.decide(baseSpec, lease, rExp, NOW);
            assertEquals(List.of(targetFeature), dExp.gaps());
            assertTrue(dExp.denial().isPresent());
            assertEquals(NOW, dExp.expiresAt());
        }

        // Different report target must deny all hard features with ISOLATION_UNAVAILABLE.
        TargetRef otherTarget = new TargetRef("pc-9", "worker", "i-4");
        CapabilityReport wrongTargetReport =
                new CapabilityReport(otherTarget, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), baselineProofs(NOW, NOW.plusSeconds(60)));
        PolicyDecision wrongTarget = Admission.decide(baseSpec, lease, wrongTargetReport, NOW);
        assertEquals("ISOLATION_UNAVAILABLE", wrongTarget.denial().orElseThrow());
        assertEquals(mandatory, wrongTarget.gaps());

        // Missing MEMORY=1048576 hard cap -> LIMIT_UNENFORCEABLE.
        SandboxSpec memSpec =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(new Requirement(Feature.MEMORY, "1048576", true)),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);
        PolicyDecision memMissing = Admission.decide(memSpec, lease, fullReport, NOW);
        assertEquals(List.of(Feature.MEMORY), memMissing.gaps());
        assertEquals("LIMIT_UNENFORCEABLE", memMissing.denial().orElseThrow());

        // Add missing NETWORK alongside missing MEMORY -> ISOLATION_UNAVAILABLE wins priority.
        List<Evidence> withoutNet =
                baselineProofs(NOW, NOW.plusSeconds(60)).stream().filter(e -> e.feature() != Feature.NETWORK).toList();
        CapabilityReport noNetReport = new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), withoutNet);
        PolicyDecision bothMissing = Admission.decide(memSpec, lease, noNetReport, NOW);
        assertEquals(List.of(Feature.MEMORY, Feature.NETWORK), bothMissing.gaps());
        assertEquals("ISOLATION_UNAVAILABLE", bothMissing.denial().orElseThrow());
    }

    /**
     * SB-D: proof order inversion yields byte-identical normalized requirements and gaps; expired
     * optional GPU produces positive decision with GPU gap only; conflicting ENFORCED + OBSERVE_ONLY
     * on MEMORY produces UNKNOWN/LIMIT_UNENFORCEABLE; future (+1 ms) proof produces gap; forced
     * optional NETWORK remains mandatory.
     */
    @Test
    void sbDProofOrderInvarianceConflictingProofsAndOptionalIsolation() {
        WorkspaceLease lease = new WorkspaceLease(new LeaseId("f".repeat(64)), WS_REF, MAPPING_DIGEST, NOW.plusSeconds(45));
        SandboxSpec optGpuSpec =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(
                                new Requirement(Feature.NETWORK, "deny", false),
                                new Requirement(Feature.GPU, "gpu-0", false)),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);

        List<Evidence> proofsForward = new ArrayList<>(baselineProofs(NOW, NOW.plusSeconds(60)));
        proofsForward.add(new Evidence(Feature.GPU, "gpu-0", Assurance.ENFORCED, "gpu-probe", "9".repeat(64), NOW.minusSeconds(10), NOW));
        List<Evidence> proofsReversed = new ArrayList<>(proofsForward);
        Collections.reverse(proofsReversed);

        PolicyDecision fwd =
                Admission.decide(
                        optGpuSpec,
                        lease,
                        new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), proofsForward),
                        NOW);
        PolicyDecision rev =
                Admission.decide(
                        optGpuSpec,
                        lease,
                        new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), proofsReversed),
                        NOW);

        assertEquals(fwd.effective(), rev.effective());
        assertEquals(fwd.gaps(), rev.gaps());
        assertEquals(List.of(Feature.GPU), fwd.gaps());
        assertTrue(fwd.denial().isEmpty());
        assertEquals(NOW.plusSeconds(30), fwd.expiresAt());

        // Forced optional NETWORK was upgraded to required=true in effective.
        Requirement netEffective =
                fwd.effective().stream().filter(r -> r.feature() == Feature.NETWORK).findFirst().orElseThrow();
        assertTrue(netEffective.required());

        // Conflicting MEMORY=1048576 ENFORCED + OBSERVE_ONLY -> UNKNOWN -> LIMIT_UNENFORCEABLE.
        SandboxSpec memSpec =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(new Requirement(Feature.MEMORY, "1048576", true)),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);
        List<Evidence> conflictProofs = new ArrayList<>(baselineProofs(NOW, NOW.plusSeconds(60)));
        conflictProofs.add(new Evidence(Feature.MEMORY, "1048576", Assurance.ENFORCED, "cg-1", "8".repeat(64), NOW, NOW.plusSeconds(60)));
        conflictProofs.add(new Evidence(Feature.MEMORY, "1048576", Assurance.OBSERVE_ONLY, "cg-2", "7".repeat(64), NOW, NOW.plusSeconds(60)));
        PolicyDecision conflict =
                Admission.decide(
                        memSpec,
                        lease,
                        new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), conflictProofs),
                        NOW);
        assertEquals(List.of(Feature.MEMORY), conflict.gaps());
        assertEquals("LIMIT_UNENFORCEABLE", conflict.denial().orElseThrow());

        // Proof observed 1 ms in the future -> gap.
        List<Evidence> futureWall =
                replaceFeature(baselineProofs(NOW, NOW.plusSeconds(60)), Feature.WALL, Assurance.ENFORCED, NOW.plusMillis(1), NOW.plusSeconds(30));
        PolicyDecision futureDec =
                Admission.decide(
                        optGpuSpec,
                        lease,
                        new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), futureWall),
                        NOW);
        assertTrue(futureDec.gaps().contains(Feature.WALL));
        assertEquals("LIMIT_UNENFORCEABLE", futureDec.denial().orElseThrow());
    }

    /**
     * SB-G: two NETWORK sources expiring at +12 s and +37 s produce +12 s expiry in both orders;
     * adding a third OBSERVE_ONLY or expired ENFORCED proof denies with NETWORK gap and expiry now;
     * optional missing MEMORY still permits unsigned result; advancing to lease expiry throws
     * {@code STALE_DECISION}.
     */
    @Test
    void sbGMultipleSourcesEarliestExpiryContradictionsAndStaleLease() {
        WorkspaceLease lease = new WorkspaceLease(new LeaseId("f".repeat(64)), WS_REF, MAPPING_DIGEST, NOW.plusSeconds(45));
        SandboxSpec spec =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);

        List<Evidence> baseNoNet =
                baselineProofs(NOW, NOW.plusSeconds(60)).stream().filter(e -> e.feature() != Feature.NETWORK).toList();
        Evidence net12 = new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "src-a", "1".repeat(64), NOW, NOW.plusSeconds(12));
        Evidence net37 = new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "src-b", "2".repeat(64), NOW, NOW.plusSeconds(37));

        List<Evidence> order1 = new ArrayList<>(baseNoNet);
        order1.add(net12);
        order1.add(net37);
        List<Evidence> order2 = new ArrayList<>(baseNoNet);
        order2.add(net37);
        order2.add(net12);

        PolicyDecision d1 =
                Admission.decide(spec, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), order1), NOW);
        PolicyDecision d2 =
                Admission.decide(spec, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), order2), NOW);
        assertEquals(d1.effective(), d2.effective());
        assertEquals(NOW.plusSeconds(12), d1.expiresAt());
        assertEquals(NOW.plusSeconds(12), d2.expiresAt());
        assertTrue(d1.denial().isEmpty());

        // Third valid-time OBSERVE_ONLY assertion on NETWORK -> denies with NETWORK gap, expiry now.
        List<Evidence> withObserve = new ArrayList<>(order1);
        withObserve.add(new Evidence(Feature.NETWORK, "deny", Assurance.OBSERVE_ONLY, "src-c", "3".repeat(64), NOW, NOW.plusSeconds(20)));
        PolicyDecision obsDenied =
                Admission.decide(spec, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), withObserve), NOW);
        assertEquals(List.of(Feature.NETWORK), obsDenied.gaps());
        assertEquals("ISOLATION_UNAVAILABLE", obsDenied.denial().orElseThrow());
        assertEquals(NOW, obsDenied.expiresAt());

        // Third expired ENFORCED assertion on NETWORK -> denies with NETWORK gap, expiry now.
        List<Evidence> withExpired = new ArrayList<>(order1);
        withExpired.add(new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "src-c", "4".repeat(64), NOW.minusSeconds(10), NOW));
        PolicyDecision expDenied =
                Admission.decide(spec, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), withExpired), NOW);
        assertEquals(List.of(Feature.NETWORK), expDenied.gaps());
        assertEquals("ISOLATION_UNAVAILABLE", expDenied.denial().orElseThrow());
        assertEquals(NOW, expDenied.expiresAt());

        // Optional missing MEMORY still permits unsigned result.
        SandboxSpec optMem =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(new Requirement(Feature.MEMORY, "1048576", false)),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);
        PolicyDecision optOk =
                Admission.decide(optMem, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), order1), NOW);
        assertTrue(optOk.denial().isEmpty());
        assertEquals(List.of(Feature.MEMORY), optOk.gaps());
        assertEquals(NOW.plusSeconds(12), optOk.expiresAt());

        // Advance to lease expiry -> throws STALE_DECISION even with invalid report.
        SandboxException stale =
                assertThrows(
                        SandboxException.class,
                        () ->
                                Admission.decide(
                                        spec,
                                        lease,
                                        new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), List.of()),
                                        NOW.plusSeconds(45)));
        assertEquals("STALE_DECISION", stale.code());

        // ONE_SHOT rejects REUSE requirement.
        SandboxSpec badReuse =
                new SandboxSpec(
                        WS_REF,
                        List.of(WORK_GRANT),
                        "echo",
                        TOOL_DIGEST,
                        Set.of(),
                        List.of(new Requirement(Feature.REUSE, "required", true)),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        POLICY_DIGEST,
                        LAUNCH_DIGEST);
        assertThrows(
                IllegalArgumentException.class,
                () -> Admission.decide(badReuse, lease, new CapabilityReport(TARGET, "bwrap", "linux-6-8", NOW, NOW.plusSeconds(60), order1), NOW));
    }

    /**
     * Builds the six mandatory baseline {@link Assurance#ENFORCED} proofs for {@code 30000 ms} wall.
     *
     * @param obs observation timestamp
     * @param exp expiration timestamp
     * @return list of six baseline proofs
     */
    private static List<Evidence> baselineProofs(Instant obs, Instant exp) {
        return List.of(
                new Evidence(Feature.FILESYSTEM, MAPPING_DIGEST, Assurance.ENFORCED, "p", "9".repeat(64), obs, exp),
                new Evidence(Feature.TOOL_IDENTITY, TOOL_DIGEST, Assurance.ENFORCED, "p", "9".repeat(64), obs, exp),
                new Evidence(Feature.ENVIRONMENT, EMPTY_ENV_SHA, Assurance.ENFORCED, "p", "9".repeat(64), obs, exp),
                new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "p", "9".repeat(64), obs, exp),
                new Evidence(Feature.WALL, "30000", Assurance.ENFORCED, "p", "9".repeat(64), obs, exp),
                new Evidence(Feature.PROCESS_TREE, "required", Assurance.ENFORCED, "p", "9".repeat(64), obs, exp));
    }

    /**
     * Replaces the single proof for {@code feature} with a modified assurance and validity window.
     *
     * @param list original proof list
     * @param feature feature to replace
     * @param assurance replacement assurance
     * @param obs replacement observation instant
     * @param exp replacement expiration instant
     * @return updated proof list
     */
    private static List<Evidence> replaceFeature(
            List<Evidence> list, Feature feature, Assurance assurance, Instant obs, Instant exp) {
        List<Evidence> out = new ArrayList<>(list.size());
        for (Evidence e : list) {
            if (e.feature() == feature) {
                out.add(new Evidence(e.feature(), e.value(), assurance, e.source(), e.proofDigest(), obs, exp));
            } else {
                out.add(e);
            }
        }
        return out;
    }
}
