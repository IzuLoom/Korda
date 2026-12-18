package io.github.izuloom.korda.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering canonical construction, validation, defensive immutability, redacted
 * {@code toString()} rendering, enum values, and sanitized {@link SandboxException} across all
 * public declarations in {@code io.github.izuloom.korda.sandbox}.
 */
class SandboxContractsTest {

    /** Creates the sandbox contract test instance. */
    SandboxContractsTest() {}

    /**
     * Verifies all five public enums expose exact declared constant sets and names.
     */
    @Test
    void enumDeclarationsMatchContract() {
        assertEquals(4, Assurance.values().length);
        assertEquals(14, Feature.values().length);
        assertEquals(2, Mode.values().length);
        assertEquals(7, Phase.values().length);
        assertEquals(2, Cleanup.values().length);
        assertEquals(Assurance.ENFORCED, Assurance.valueOf("ENFORCED"));
        assertEquals(Feature.PROCESS_TREE, Feature.valueOf("PROCESS_TREE"));
        assertEquals(Mode.ONE_SHOT, Mode.valueOf("ONE_SHOT"));
        assertEquals(Phase.DESTROYED, Phase.valueOf("DESTROYED"));
        assertEquals(Cleanup.CLEANUP_PENDING, Cleanup.valueOf("CLEANUP_PENDING"));
    }

    /**
     * Verifies every public record renders as {@code <SimpleName>[redacted]}, defensively copies
     * mutable input collections, and enforces component invariants.
     */
    @Test
    void allRecordsRedactToStringAndEnforceImmutability() {
        Instant t0 = Instant.parse("2030-01-01T00:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef work = new FileRef(wsRef, Area.WORKSPACE, List.of());
        Grant grant = new Grant(work, Set.of(Access.READ, Access.EXECUTE));
        String h1 = "1".repeat(64);
        String h2 = "2".repeat(64);

        Requirement req = new Requirement(Feature.NETWORK, "deny", true);
        assertEquals("Requirement[redacted]", req.toString());

        Evidence ev = new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "src-1", h1, t0, t1);
        assertEquals("Evidence[redacted]", ev.toString());

        List<Evidence> mutableEv = new ArrayList<>(List.of(ev));
        CapabilityReport report = new CapabilityReport(target, "bwrap", "linux-6-8", t0, t1, mutableEv);
        mutableEv.clear();
        assertEquals(1, report.evidence().size());
        assertEquals("CapabilityReport[redacted]", report.toString());
        assertThrows(UnsupportedOperationException.class, () -> report.evidence().add(ev));

        List<Grant> mutableGrants = new ArrayList<>(List.of(grant));
        Set<String> mutableEnvKeys = new HashSet<>(Set.of("APP_MODE"));
        List<Requirement> mutableReqs = new ArrayList<>(List.of(req));
        SandboxSpec spec =
                new SandboxSpec(
                        wsRef,
                        mutableGrants,
                        "echo",
                        h2,
                        mutableEnvKeys,
                        mutableReqs,
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        h1,
                        h2);
        mutableGrants.clear();
        mutableEnvKeys.clear();
        mutableReqs.clear();
        assertEquals(1, spec.grants().size());
        assertEquals(1, spec.environmentKeys().size());
        assertEquals(1, spec.requirements().size());
        assertEquals("SandboxSpec[redacted]", spec.toString());

        PolicyDecision decision =
                new PolicyDecision(
                        "",
                        h1,
                        h2,
                        h1,
                        report,
                        List.of(req),
                        List.of(),
                        Optional.empty(),
                        t0.plusSeconds(30));
        assertEquals("PolicyDecision[redacted]", decision.toString());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new PolicyDecision(
                                h1,
                                h1,
                                h2,
                                h1,
                                report,
                                List.of(req),
                                List.of(Feature.NETWORK),
                                Optional.of("ISOLATION_UNAVAILABLE"),
                                t0));

        List<String> mutableArgv = new ArrayList<>(List.of("one", "two"));
        Map<String, String> mutableRefs = new HashMap<>(Map.of("APP_TOKEN", "secret:tok@v1"));
        Launch launch =
                new Launch(
                        "echo",
                        h2,
                        work,
                        mutableArgv,
                        mutableRefs,
                        Optional.of(new BlobRef("sha256", h1, 10L)),
                        Duration.ofSeconds(10));
        mutableArgv.clear();
        mutableRefs.clear();
        assertEquals(2, launch.argv().size());
        assertEquals(1, launch.environmentRefs().size());
        assertEquals("Launch[redacted]", launch.toString());

        Exit exit = new Exit(0, "EXITED", false);
        assertEquals("Exit[redacted]", exit.toString());
        assertThrows(IllegalArgumentException.class, () -> new Exit(0, "UNKNOWN_REASON", false));

        List<String> mutableWarn = new ArrayList<>(List.of("WARN_A"));
        Status status = new Status("sb-1", Phase.ACTIVE, wsRef, t1, Optional.of("proc-1"), Optional.of(exit), mutableWarn);
        mutableWarn.clear();
        assertEquals(1, status.warnings().size());
        assertEquals("Status[redacted]", status.toString());

        CleanupReceipt clean = new CleanupReceipt("sb-1", 1L, Cleanup.CLEAN, t0, List.of(), h1);
        assertEquals("CleanupReceipt[redacted]", clean.toString());
        assertThrows(
                IllegalArgumentException.class,
                () -> new CleanupReceipt("sb-1", 1L, Cleanup.CLEAN, t0, List.of("GROUP_PROOF"), h1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CleanupReceipt("sb-1", 1L, Cleanup.CLEANUP_PENDING, t0, List.of(), h1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CleanupReceipt("sb-1", 0L, Cleanup.CLEAN, t0, List.of(), h1));

        LeaseEntry entry =
                new LeaseEntry(
                        "sb-1",
                        1L,
                        status,
                        "linux-6-8",
                        h1,
                        "owner-1",
                        "grp-1",
                        h2,
                        Optional.of(h1),
                        t0,
                        Optional.of(clean));
        assertEquals("LeaseEntry[redacted]", entry.toString());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new LeaseEntry(
                                "sb-other",
                                1L,
                                status,
                                "linux-6-8",
                                h1,
                                "owner-1",
                                "grp-1",
                                h2,
                                Optional.empty(),
                                t0,
                                Optional.empty()));
    }

    /**
     * Verifies {@link SandboxException#of(String, String)} accepts all twelve closed v1 codes,
     * uses a code-only message with null cause, and rejects unregistered codes and invalid trace IDs.
     */
    @Test
    void sandboxExceptionEnforcesClosedSetAndRedactsCause() {
        List<String> allTwelve =
                List.of(
                        "ISOLATION_UNAVAILABLE",
                        "LIMIT_UNENFORCEABLE",
                        "STALE_DECISION",
                        "INVALID_STATE",
                        "POLICY_REJECTED",
                        "ARGUMENTS_UNREPRESENTABLE",
                        "BUSY",
                        "OUTPUT_INCOMPLETE",
                        "CLEANUP_PENDING",
                        "UNKNOWN",
                        "CLOSED",
                        "ACCESS_DENIED");
        for (String code : allTwelve) {
            SandboxException ex = SandboxException.of(code, "trace-123");
            assertEquals(code, ex.code());
            assertEquals("trace-123", ex.traceId());
            assertEquals(code, ex.getMessage());
            assertNull(ex.getCause());
        }
        assertThrows(NullPointerException.class, () -> SandboxException.of(null, "trace-1"));
        assertThrows(NullPointerException.class, () -> SandboxException.of("BUSY", null));
        assertThrows(IllegalArgumentException.class, () -> SandboxException.of("EPERM: bwrap failed", "trace-1"));
        assertThrows(IllegalArgumentException.class, () -> SandboxException.of("BUSY", "bad trace with space"));
        assertTrue(SandboxValidation.VALID_ERROR_CODES.size() == 12);
    }

    /**
     * Verifies proof and report interval validation rejects reversed, zero-length, sub-millisecond,
     * and above-60-second intervals.
     */
    @Test
    void proofAndReportIntervalsEnforceSixtySecondBound() {
        Instant t0 = Instant.parse("2030-01-01T00:00:00Z");
        String h1 = "1".repeat(64);
        assertThrows(
                IllegalArgumentException.class,
                () -> new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "s", h1, t0, t0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "s", h1, t0, t0.minusMillis(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "s", h1, t0, t0.plusMillis(60_001)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "s", h1, t0.plusNanos(500), t0.plusSeconds(10)));
    }
}
