package consumer;

import io.github.izuloom.korda.sandbox.Admission;
import io.github.izuloom.korda.sandbox.Assurance;
import io.github.izuloom.korda.sandbox.CapabilityReport;
import io.github.izuloom.korda.sandbox.Cleanup;
import io.github.izuloom.korda.sandbox.CleanupReceipt;
import io.github.izuloom.korda.sandbox.Evidence;
import io.github.izuloom.korda.sandbox.Exit;
import io.github.izuloom.korda.sandbox.Feature;
import io.github.izuloom.korda.sandbox.HostControls;
import io.github.izuloom.korda.sandbox.Launch;
import io.github.izuloom.korda.sandbox.LeaseEntry;
import io.github.izuloom.korda.sandbox.LeaseJournal;
import io.github.izuloom.korda.sandbox.Mode;
import io.github.izuloom.korda.sandbox.Phase;
import io.github.izuloom.korda.sandbox.PolicyDecision;
import io.github.izuloom.korda.sandbox.Reaper;
import io.github.izuloom.korda.sandbox.Requirement;
import io.github.izuloom.korda.sandbox.SandboxDigests;
import io.github.izuloom.korda.sandbox.SandboxException;
import io.github.izuloom.korda.sandbox.SandboxSpec;
import io.github.izuloom.korda.sandbox.Status;
import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone external consumer verifying the sealed {@code sandbox} policy artifact across JVM and
 * GraalVM Native Image runtimes: exercises frozen SB-B digest framing vectors, SB-A/SB-G
 * deterministic admission and proof reduction, sanitized {@link SandboxException}, and SB-C/SB-H
 * fenced {@link Reaper} recovery without any backend SDK or database dependency.
 */
public final class SandboxConsumer {

    private static final String EXPECTED_LAUNCH_SHA =
            "bb654a824cf58e2f17e9c6af23965d108d388a297e682dc4ab05f77c0df0bb8e";
    private static final String EXPECTED_SPEC_SHA =
            "9651251330ada3f365b2625d7a9e43619d38593f248e8446e6643a2e41365f54";
    private static final String EMPTY_ENV_SHA =
            "df3f619804a92fdb4057192dc43dd748ea778adc52bc498ce80524c014b81119";

    /** Prevents instantiation of this standalone consumer entry point. */
    private SandboxConsumer() {}

    /**
     * Executes deterministic digest, admission, exception sanitization, and reaper checks against
     * the published {@code sandbox} and {@code workspace} artifacts.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        // 1. SB-B frozen Launch & Spec framing vectors.
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef workRoot = new FileRef(wsRef, Area.WORKSPACE, List.of());
        FileRef artRoot = new FileRef(wsRef, Area.ARTIFACTS, List.of());
        Grant artGrant = new Grant(artRoot, Set.of(Access.EXPORT, Access.READ, Access.WRITE));
        Grant workGrant = new Grant(workRoot, Set.of(Access.EXECUTE, Access.READ));

        String toolDigest = "2".repeat(64);
        String policyDigest = "1".repeat(64);
        String mappingDigest = "a".repeat(64);

        Launch launch =
                new Launch(
                        "echo",
                        toolDigest,
                        workRoot,
                        List.of("one", "\u4e8c"),
                        Map.of(),
                        Optional.empty(),
                        Duration.ofMillis(300_000L));
        String launchDigest = SandboxDigests.launch(launch);
        if (!EXPECTED_LAUNCH_SHA.equals(launchDigest)) {
            throw new IllegalStateException("Launch digest mismatch: " + launchDigest);
        }

        SandboxSpec spec =
                new SandboxSpec(
                        wsRef,
                        List.of(artGrant, workGrant),
                        "echo",
                        toolDigest,
                        Set.of(),
                        List.of(new Requirement(Feature.NETWORK, "deny", true)),
                        Mode.ONE_SHOT,
                        Duration.ofMillis(360_000L),
                        policyDigest,
                        launchDigest);
        String specDigest = SandboxDigests.spec(spec);
        if (!EXPECTED_SPEC_SHA.equals(specDigest)) {
            throw new IllegalStateException("Spec digest mismatch: " + specDigest);
        }

        // 2. SB-A / SB-G deterministic unsigned Admission.decide with 30 s cap and proof order invariance.
        Instant now = Instant.parse("2030-01-01T00:00:00Z");
        WorkspaceLease lease =
                new WorkspaceLease(new LeaseId("f".repeat(64)), wsRef, mappingDigest, now.plusSeconds(45));
        SandboxSpec sbaSpec =
                new SandboxSpec(
                        wsRef,
                        List.of(artGrant, workGrant),
                        "echo",
                        toolDigest,
                        Set.of(),
                        List.of(),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        policyDigest,
                        launchDigest);

        List<Evidence> proofs =
                List.of(
                        ev(Feature.FILESYSTEM, mappingDigest, "s1", now, now.plusSeconds(60)),
                        ev(Feature.TOOL_IDENTITY, toolDigest, "s1", now, now.plusSeconds(60)),
                        ev(Feature.ENVIRONMENT, EMPTY_ENV_SHA, "s1", now, now.plusSeconds(60)),
                        ev(Feature.NETWORK, "deny", "net-a", now, now.plusSeconds(12)),
                        ev(Feature.NETWORK, "deny", "net-b", now, now.plusSeconds(37)),
                        ev(Feature.WALL, "30000", "s1", now, now.plusSeconds(60)),
                        ev(Feature.PROCESS_TREE, "required", "s1", now, now.plusSeconds(60)));
        CapabilityReport report =
                new CapabilityReport(target, "fake-backend", "linux-x64-build1", now, now.plusSeconds(60), proofs);
        PolicyDecision decision = Admission.decide(sbaSpec, lease, report, now);
        if (!decision.id().isEmpty()
                || decision.denial().isPresent()
                || !decision.gaps().isEmpty()
                || !now.plusSeconds(12).equals(decision.expiresAt())) {
            throw new IllegalStateException("Unexpected admission decision: " + decision.denial() + " " + decision.expiresAt());
        }

        // 3. Sanitized SandboxException contract from an independent package.
        SandboxException allowed = SandboxException.of("POLICY_REJECTED", "trace-consumer-1");
        if (!"POLICY_REJECTED".equals(allowed.code())
                || !"POLICY_REJECTED".equals(allowed.getMessage())
                || allowed.getCause() != null) {
            throw new IllegalStateException("Unexpected SandboxException shape");
        }
        try {
            SandboxException.of("NATIVE_SECRET_DETAIL", "trace-consumer-2");
            throw new IllegalStateException("Unregistered error code must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected rejection of unregistered code.
        }

        // 4. SB-C Reaper fenced reconciliation over an expired lease.
        verifyReaper(wsRef, now);
    }

    /**
     * Verifies {@link Reaper#reconcile(String)} performs fenced claim, termination, emptiness check,
     * revocation, and durable {@link Cleanup#CLEAN} receipt persistence.
     *
     * @param wsRef bound workspace reference
     * @param now fixed evaluation instant
     */
    private static void verifyReaper(WorkspaceRef wsRef, Instant now) {
        Map<String, LeaseEntry> store = new ConcurrentHashMap<>();
        Status active =
                new Status(
                        "sb-consumer-1",
                        Phase.ACTIVE,
                        wsRef,
                        now.minusSeconds(1),
                        Optional.of("proc-1"),
                        Optional.of(new Exit(0, "EXITED", false)),
                        List.of());
        LeaseEntry expired =
                new LeaseEntry(
                        "sb-consumer-1",
                        4L,
                        active,
                        "linux-x64-build1",
                        "3".repeat(64),
                        "old-owner-nonce",
                        "grp-consumer-1",
                        "4".repeat(64),
                        Optional.of("5".repeat(64)),
                        now.minusSeconds(10),
                        Optional.empty());
        store.put(expired.id(), expired);

        AtomicInteger terminates = new AtomicInteger();
        AtomicInteger revokes = new AtomicInteger();
        LeaseJournal journal =
                new LeaseJournal() {
                    /** Records a lease transition if revision and owner match. */
                    @Override
                    public boolean record(long expectedRevision, LeaseEntry next) {
                        LeaseEntry cur = store.get(next.id());
                        if (cur == null || cur.revision() != expectedRevision || !cur.owner().equals(next.owner())) {
                            return false;
                        }
                        store.put(next.id(), next);
                        return true;
                    }

                    /** Returns the stored entry for the given ID. */
                    @Override
                    public Optional<LeaseEntry> get(String id) {
                        return Optional.ofNullable(store.get(id));
                    }

                    /** Lists stored entries up to the page limit. */
                    @Override
                    public List<LeaseEntry> listExpired(Instant t, int limit) {
                        return List.copyOf(store.values());
                    }

                    /** Claims the expired lease entry under the new owner nonce. */
                    @Override
                    public Optional<LeaseEntry> claimExpired(LeaseEntry observed, String newOwner, Instant t) {
                        LeaseEntry cur = store.get(observed.id());
                        if (cur == null || cur.revision() != observed.revision()) {
                            return Optional.empty();
                        }
                        Status stopping =
                                new Status(
                                        cur.id(),
                                        Phase.STOPPING,
                                        cur.status().workspace(),
                                        cur.status().expiresAt(),
                                        cur.status().processRef(),
                                        cur.status().exit(),
                                        cur.status().warnings());
                        LeaseEntry claimed =
                                new LeaseEntry(
                                        cur.id(),
                                        cur.revision() + 1L,
                                        stopping,
                                        cur.hostBuild(),
                                        cur.decisionDigest(),
                                        newOwner,
                                        cur.groupIdentity(),
                                        cur.creationFingerprint(),
                                        cur.launchIntentDigest(),
                                        t,
                                        cur.receipt());
                        store.put(cur.id(), claimed);
                        return Optional.of(claimed);
                    }
                };

        HostControls controls =
                new HostControls() {
                    /** Unsupported probe hook in this reaper check. */
                    @Override
                    public CapabilityReport verify(TargetRef t, Optional<SandboxSpec> s) {
                        throw new UnsupportedOperationException();
                    }

                    /** Unsupported reserve hook in this reaper check. */
                    @Override
                    public String reserve(String id, SandboxSpec s, Instant e) {
                        throw new UnsupportedOperationException();
                    }

                    /** Authorizes the bound sandbox specification. */
                    @Override
                    public boolean authorize(SandboxSpec s, WorkspaceLease l) {
                        return true;
                    }

                    /** Reports group empty once termination has been invoked. */
                    @Override
                    public boolean empty(LeaseEntry entry) {
                        return terminates.get() > 0;
                    }

                    /** Records one matched group termination. */
                    @Override
                    public void terminate(LeaseEntry entry) {
                        terminates.incrementAndGet();
                    }

                    /** Records one logical authority revocation. */
                    @Override
                    public void revoke(LeaseEntry entry) {
                        revokes.incrementAndGet();
                    }

                    /** Fails if unexpected quarantine is triggered. */
                    @Override
                    public void quarantine(LeaseEntry entry, String reason) {
                        throw new IllegalStateException("Unexpected quarantine: " + reason);
                    }
                };

        Reaper reaper = new Reaper(journal, controls, Clock.fixed(now, ZoneOffset.UTC), Runnable::run);
        CleanupReceipt receipt = reaper.reconcile("sb-consumer-1").toCompletableFuture().join();
        if (receipt.disposition() != Cleanup.CLEAN
                || receipt.revision() != 1L
                || terminates.get() != 1
                || revokes.get() != 1) {
            throw new IllegalStateException("Unexpected reaper outcome: " + receipt.disposition());
        }
    }

    /**
     * Helper building an {@link Assurance#ENFORCED} {@link Evidence} entry.
     *
     * @param f feature axis
     * @param value canonical value
     * @param source probe source ID
     * @param observed observation instant
     * @param expires expiration instant
     * @return validated evidence record
     */
    private static Evidence ev(
            Feature f, String value, String source, Instant observed, Instant expires) {
        return new Evidence(f, value, Assurance.ENFORCED, source, "9".repeat(64), observed, expires);
    }
}
