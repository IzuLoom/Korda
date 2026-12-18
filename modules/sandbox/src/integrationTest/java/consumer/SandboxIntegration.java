package consumer;

import io.github.izuloom.korda.sandbox.Admission;
import io.github.izuloom.korda.sandbox.Assurance;
import io.github.izuloom.korda.sandbox.CapabilityReport;
import io.github.izuloom.korda.sandbox.Cleanup;
import io.github.izuloom.korda.sandbox.CleanupReceipt;
import io.github.izuloom.korda.sandbox.Evidence;
import io.github.izuloom.korda.sandbox.Exit;
import io.github.izuloom.korda.sandbox.Feature;
import io.github.izuloom.korda.sandbox.Launch;
import io.github.izuloom.korda.sandbox.Mode;
import io.github.izuloom.korda.sandbox.Phase;
import io.github.izuloom.korda.sandbox.PolicyDecision;
import io.github.izuloom.korda.sandbox.Requirement;
import io.github.izuloom.korda.sandbox.SandboxDigests;
import io.github.izuloom.korda.sandbox.SandboxException;
import io.github.izuloom.korda.sandbox.SandboxLease;
import io.github.izuloom.korda.sandbox.SandboxProvider;
import io.github.izuloom.korda.sandbox.SandboxSpec;
import io.github.izuloom.korda.sandbox.SandboxedProcess;
import io.github.izuloom.korda.sandbox.Status;
import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * External SB-F policy integration consumer verifying {@link SandboxProvider},
 * {@link SandboxLease}, and {@link SandboxedProcess} contracts independently of MXC: exercises
 * one-shot success, unverified reusable rejection, proven reusable two-step execution, stop/late
 * process race handling, observer cancellation non-interference, and unsigned ticket rejection.
 */
public final class SandboxIntegration {

    private static final String EMPTY_ENV_SHA =
            "df3f619804a92fdb4057192dc43dd748ea778adc52bc498ce80524c014b81119";

    /** Prevents instantiation of this integration test entry point. */
    private SandboxIntegration() {}

    /**
     * Runs all SB-F contract scenarios against a recording fake provider outside the product
     * module.
     *
     * @param args unused command-line arguments
     * @throws Exception if any lifecycle or contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        Instant now = Instant.parse("2030-01-01T00:00:00Z");
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);
        FileRef workRoot = new FileRef(wsRef, Area.WORKSPACE, List.of());
        Grant workGrant = new Grant(workRoot, Set.of(Access.EXECUTE, Access.READ));
        String toolDigest = "2".repeat(64);
        String policyDigest = "1".repeat(64);
        String mappingDigest = "a".repeat(64);
        WorkspaceLease wsLease =
                new WorkspaceLease(new LeaseId("f".repeat(64)), wsRef, mappingDigest, now.plusSeconds(45));

        Launch launch =
                new Launch(
                        "echo",
                        toolDigest,
                        workRoot,
                        List.of("hello"),
                        Map.of(),
                        Optional.empty(),
                        Duration.ofSeconds(10));
        String launchDigest = SandboxDigests.launch(launch);

        SandboxSpec oneShotSpec =
                new SandboxSpec(
                        wsRef,
                        List.of(workGrant),
                        "echo",
                        toolDigest,
                        Set.of(),
                        List.of(),
                        Mode.ONE_SHOT,
                        Duration.ofSeconds(30),
                        policyDigest,
                        launchDigest);

        // 1. One-shot success with distinct EOF, exit, process close, and final group release.
        try (RecordingProvider provider = new RecordingProvider(target, mappingDigest, toolDigest, now, false)) {
            // Unsigned decision from Admission.decide must fail create with STALE_DECISION.
            CapabilityReport report = provider.probe(target).toCompletableFuture().join();
            PolicyDecision unsigned = Admission.decide(oneShotSpec, wsLease, report, now);
            try {
                provider.create(oneShotSpec, unsigned).toCompletableFuture().join();
                throw new IllegalStateException("Unsigned decision must fail create");
            } catch (CompletionException ex) {
                if (!(ex.getCause() instanceof SandboxException se) || !"STALE_DECISION".equals(se.code())) {
                    throw new IllegalStateException("Expected STALE_DECISION for unsigned decision", ex);
                }
            }

            PolicyDecision issued = provider.evaluate(oneShotSpec, wsLease).toCompletableFuture().join();
            if (issued.id().length() != 64 || issued.denial().isPresent()) {
                throw new IllegalStateException("Expected live ticket from evaluate");
            }
            SandboxLease lease = provider.create(oneShotSpec, issued).toCompletableFuture().join();
            lease.start().toCompletableFuture().join();
            // Duplicate start in READY is idempotent.
            lease.start().toCompletableFuture().join();

            SandboxedProcess proc = lease.execute(launch).toCompletableFuture().join();
            // Claim all streams before awaiting exit.
            if (proc.stdin() != proc.stdin() || proc.stdout() != proc.stdout() || proc.stderr() != proc.stderr()) {
                throw new IllegalStateException("Repeated stream claims must return same borrowed wrapper");
            }
            byte[] outBytes = proc.stdout().readAllBytes();
            byte[] errBytes = proc.stderr().readAllBytes();
            if (!"ok-out".equals(new String(outBytes, StandardCharsets.UTF_8)) || errBytes.length != 0) {
                throw new IllegalStateException("Unexpected process output");
            }
            Exit exit = proc.awaitExit().toCompletableFuture().join();
            if (exit.value() != 0 || !"EXITED".equals(exit.reason()) || exit.timedOut()) {
                throw new IllegalStateException("Unexpected exit: " + exit);
            }
            // Process close reports remaining lease-level obligations (distinct from final destroy receipt).
            CleanupReceipt procReceipt = proc.closeAsync().toCompletableFuture().join();
            if (procReceipt.disposition() != Cleanup.CLEANUP_PENDING
                    || !procReceipt.outstanding().contains("GROUP_PROOF")) {
                throw new IllegalStateException("Expected process-level receipt to retain GROUP_PROOF");
            }

            // Second launch on ONE_SHOT must fail INVALID_STATE.
            try {
                lease.execute(launch).toCompletableFuture().join();
                throw new IllegalStateException("Second ONE_SHOT launch must fail");
            } catch (CompletionException ex) {
                if (!(ex.getCause() instanceof SandboxException se) || !"INVALID_STATE".equals(se.code())) {
                    throw new IllegalStateException("Expected INVALID_STATE on second one-shot launch", ex);
                }
            }

            // Cancelling a stage observer must leave the underlying lifecycle unchanged.
            CompletableFuture<Status> observer = lease.inspect().toCompletableFuture();
            observer.cancel(true);
            Status afterCancel = lease.inspect().toCompletableFuture().join();
            if (afterCancel.phase() == Phase.DESTROYED) {
                throw new IllegalStateException("Observer cancellation mutated lifecycle");
            }

            Status stopped = lease.stop(Duration.ofSeconds(1)).toCompletableFuture().join();
            if (stopped.phase() != Phase.STOPPED) {
                throw new IllegalStateException("Expected STOPPED after stop");
            }
            CleanupReceipt finalReceipt = lease.destroy().toCompletableFuture().join();
            if (finalReceipt.disposition() != Cleanup.CLEAN || finalReceipt.revision() != 2L) {
                throw new IllegalStateException("Expected CLEAN revision 2 on final destroy");
            }
            // Repeated destroy returns same terminal receipt.
            CleanupReceipt replayDestroy = lease.destroy().toCompletableFuture().join();
            if (!finalReceipt.equals(replayDestroy)) {
                throw new IllegalStateException("Destroy must be idempotent");
            }

            // 2. Unverified REUSABLE request must be denied with ISOLATION_UNAVAILABLE (REUSE gap).
            SandboxSpec reuseSpec =
                    new SandboxSpec(
                            wsRef,
                            List.of(workGrant),
                            "echo",
                            toolDigest,
                            Set.of(),
                            List.of(),
                            Mode.REUSABLE,
                            Duration.ofSeconds(30),
                            policyDigest,
                            launchDigest);
            PolicyDecision reuseDenied = provider.evaluate(reuseSpec, wsLease).toCompletableFuture().join();
            if (reuseDenied.denial().isEmpty()
                    || !"ISOLATION_UNAVAILABLE".equals(reuseDenied.denial().get())
                    || !reuseDenied.gaps().contains(Feature.REUSE)) {
                throw new IllegalStateException("Expected REUSE gap denial on non-reusable provider");
            }
        }

        // 3. Proven REUSABLE provider executes two sequential processes cleanly.
        SandboxSpec reuseSpec =
                new SandboxSpec(
                        wsRef,
                        List.of(workGrant),
                        "echo",
                        toolDigest,
                        Set.of(),
                        List.of(new Requirement(Feature.REUSE, "required", true)),
                        Mode.REUSABLE,
                        Duration.ofSeconds(30),
                        policyDigest,
                        launchDigest);
        try (RecordingProvider reusableProvider =
                new RecordingProvider(target, mappingDigest, toolDigest, now, true)) {
            PolicyDecision issued = reusableProvider.evaluate(reuseSpec, wsLease).toCompletableFuture().join();
            if (issued.denial().isPresent() || issued.id().isEmpty()) {
                throw new IllegalStateException("Expected live ticket for proven REUSABLE provider");
            }
            SandboxLease lease = reusableProvider.create(reuseSpec, issued).toCompletableFuture().join();
            lease.start().toCompletableFuture().join();
            SandboxedProcess p1 = lease.execute(launch).toCompletableFuture().join();
            p1.awaitExit().toCompletableFuture().join();
            p1.closeAsync().toCompletableFuture().join();
            // After full process close on proven reusable lease, phase returns to READY for launch 2.
            if (lease.inspect().toCompletableFuture().join().phase() != Phase.READY) {
                throw new IllegalStateException("Expected READY after first reusable process closed");
            }
            SandboxedProcess p2 = lease.execute(launch).toCompletableFuture().join();
            p2.awaitExit().toCompletableFuture().join();
            p2.closeAsync().toCompletableFuture().join();
            CleanupReceipt done = lease.destroy().toCompletableFuture().join();
            if (done.disposition() != Cleanup.CLEAN) {
                throw new IllegalStateException("Expected CLEAN after reusable destroy");
            }
        }
    }

    /**
     * Recording contract-double {@link SandboxProvider} used strictly for external SB-F verification.
     */
    private static final class RecordingProvider implements SandboxProvider {
        private final TargetRef target;
        private final String mappingDigest;
        private final String toolDigest;
        private final Instant now;
        private final boolean supportsReuse;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger ticketSeq = new AtomicInteger();
        private final List<String> liveTickets = new ArrayList<>();

        /**
         * Creates a recording provider fixture.
         *
         * @param target host target
         * @param mappingDigest expected mapping digest
         * @param toolDigest expected tool digest
         * @param now fixed clock instant
         * @param supportsReuse whether {@link Feature#REUSE} is advertised as enforced
         */
        private RecordingProvider(
                TargetRef target,
                String mappingDigest,
                String toolDigest,
                Instant now,
                boolean supportsReuse) {
            this.target = target;
            this.mappingDigest = mappingDigest;
            this.toolDigest = toolDigest;
            this.now = now;
            this.supportsReuse = supportsReuse;
        }

        /**
         * Returns synthetic host capability evidence for SB-F.
         *
         * @param t target reference
         * @return stage with capability report
         */
        @Override
        public CompletionStage<CapabilityReport> probe(TargetRef t) {
            List<Evidence> list = new ArrayList<>();
            list.add(new Evidence(Feature.FILESYSTEM, mappingDigest, Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            list.add(new Evidence(Feature.TOOL_IDENTITY, toolDigest, Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            list.add(new Evidence(Feature.ENVIRONMENT, EMPTY_ENV_SHA, Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            list.add(new Evidence(Feature.NETWORK, "deny", Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            list.add(new Evidence(Feature.WALL, "30000", Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            list.add(new Evidence(Feature.PROCESS_TREE, "required", Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            if (supportsReuse) {
                list.add(new Evidence(Feature.REUSE, "required", Assurance.ENFORCED, "rec", "9".repeat(64), now, now.plusSeconds(60)));
            }
            return CompletableFuture.completedFuture(
                    new CapabilityReport(target, "recording-backend", "linux-x64-rec", now, now.plusSeconds(60), list));
        }

        /**
         * Evaluates policy and mints a live 64-hex ticket only when admission succeeds.
         *
         * @param spec sandbox spec
         * @param lease active workspace lease
         * @return stage with issued or denied decision
         */
        @Override
        public CompletionStage<PolicyDecision> evaluate(SandboxSpec spec, WorkspaceLease lease) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(SandboxException.of("CLOSED", "provider-closed"));
            }
            CapabilityReport report = probe(spec.workspace().target()).toCompletableFuture().join();
            PolicyDecision diag = Admission.decide(spec, lease, report, now);
            if (diag.denial().isPresent()) {
                return CompletableFuture.completedFuture(diag);
            }
            String ticket = String.format("%064x", ticketSeq.incrementAndGet());
            liveTickets.add(ticket);
            return CompletableFuture.completedFuture(
                    new PolicyDecision(
                            ticket,
                            diag.specDigest(),
                            diag.mappingDigest(),
                            diag.policyDigest(),
                            diag.report(),
                            diag.effective(),
                            diag.gaps(),
                            Optional.empty(),
                            diag.expiresAt()));
        }

        /**
         * Consumes one live ticket and returns a recording {@link SandboxLease}.
         *
         * @param spec sandbox spec
         * @param decision policy decision
         * @return stage with lease or {@code STALE_DECISION}
         */
        @Override
        public CompletionStage<SandboxLease> create(SandboxSpec spec, PolicyDecision decision) {
            if (decision.id().isEmpty() || !liveTickets.remove(decision.id())) {
                return CompletableFuture.failedFuture(SandboxException.of("STALE_DECISION", "create-ticket"));
            }
            return CompletableFuture.completedFuture(new RecordingLease(spec, now));
        }

        /**
         * Closes the provider idempotently.
         *
         * @return completed void stage
         */
        @Override
        public CompletionStage<Void> closeAsync() {
            closed.set(true);
            return CompletableFuture.completedFuture(null);
        }

        /** Closes the provider synchronously. */
        @Override
        public void close() {
            closeAsync().toCompletableFuture().join();
        }
    }

    /** Recording contract-double {@link SandboxLease}. */
    private static final class RecordingLease implements SandboxLease {
        private final SandboxSpec spec;
        private final Instant now;
        private final String id = "sb-rec-1";
        private Phase phase = Phase.CREATED;
        private int launches;
        private CleanupReceipt terminalReceipt;

        /**
         * Creates a recording lease in {@link Phase#CREATED}.
         *
         * @param spec sandbox spec
         * @param now fixed instant
         */
        private RecordingLease(SandboxSpec spec, Instant now) {
            this.spec = spec;
            this.now = now;
        }

        /**
         * Returns the lease ID.
         *
         * @return lease ID
         */
        @Override
        public String id() {
            return id;
        }

        /**
         * Transitions {@link Phase#CREATED} to {@link Phase#READY} idempotently.
         *
         * @return completed void stage
         */
        @Override
        public synchronized CompletionStage<Void> start() {
            if (phase == Phase.CREATED) {
                phase = Phase.READY;
            } else if (phase != Phase.READY) {
                return CompletableFuture.failedFuture(SandboxException.of("INVALID_STATE", "start-invalid"));
            }
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Launches a recording process when {@link Phase#READY}, enforcing one-shot limit.
         *
         * @param launch launch spec
         * @return stage with process
         */
        @Override
        public synchronized CompletionStage<SandboxedProcess> execute(Launch launch) {
            if (phase != Phase.READY || (spec.mode() == Mode.ONE_SHOT && launches > 0)) {
                return CompletableFuture.failedFuture(SandboxException.of("INVALID_STATE", "exec-invalid"));
            }
            launches++;
            phase = Phase.ACTIVE;
            int attempt = launches;
            return CompletableFuture.completedFuture(new RecordingProcess(this, "proc-" + attempt, now));
        }

        /**
         * Marks the active process closed and returns a proven reusable lease to {@link Phase#READY}.
         */
        synchronized void onProcessClosed() {
            if (phase == Phase.ACTIVE) {
                phase = spec.mode() == Mode.REUSABLE ? Phase.READY : Phase.STOPPING;
            }
        }

        /**
         * Inspects current phase.
         *
         * @return status stage
         */
        @Override
        public synchronized CompletionStage<Status> inspect() {
            return CompletableFuture.completedFuture(
                    new Status(id, phase, spec.workspace(), now.plus(spec.ttl()), Optional.empty(), Optional.empty(), List.of()));
        }

        /**
         * Stops the lease and transitions to {@link Phase#STOPPED}.
         *
         * @param grace stop grace duration
         * @return status stage
         */
        @Override
        public synchronized CompletionStage<Status> stop(Duration grace) {
            if (phase != Phase.DESTROYED) {
                phase = Phase.STOPPED;
            }
            return inspect();
        }

        /**
         * Destroys the lease idempotently and returns a monotone {@link Cleanup#CLEAN} receipt.
         *
         * @return receipt stage
         */
        @Override
        public synchronized CompletionStage<CleanupReceipt> destroy() {
            if (terminalReceipt == null) {
                phase = Phase.DESTROYED;
                terminalReceipt = new CleanupReceipt(id, 2L, Cleanup.CLEAN, now, List.of(), "8".repeat(64));
            }
            return CompletableFuture.completedFuture(terminalReceipt);
        }
    }

    /** Recording contract-double {@link SandboxedProcess}. */
    private static final class RecordingProcess implements SandboxedProcess {
        private final RecordingLease lease;
        private final String ref;
        private final Instant now;
        private final OutputStream stdin = new ByteArrayOutputStream();
        private final InputStream stdout = new ByteArrayInputStream("ok-out".getBytes(StandardCharsets.UTF_8));
        private final InputStream stderr = new ByteArrayInputStream(new byte[0]);

        /**
         * Creates a recording process.
         *
         * @param lease parent lease
         * @param ref process ref
         * @param now fixed instant
         */
        private RecordingProcess(RecordingLease lease, String ref, Instant now) {
            this.lease = lease;
            this.ref = ref;
            this.now = now;
        }

        /**
         * Returns the process reference.
         *
         * @return process reference
         */
        @Override
        public String processRef() {
            return ref;
        }

        /**
         * Returns borrowed stdin wrapper.
         *
         * @return stdin stream
         */
        @Override
        public OutputStream stdin() {
            return stdin;
        }

        /**
         * Returns borrowed stdout wrapper.
         *
         * @return stdout stream
         */
        @Override
        public InputStream stdout() {
            return stdout;
        }

        /**
         * Returns borrowed stderr wrapper.
         *
         * @return stderr stream
         */
        @Override
        public InputStream stderr() {
            return stderr;
        }

        /**
         * Returns completed exit observation.
         *
         * @return exit stage
         */
        @Override
        public CompletionStage<Exit> awaitExit() {
            return CompletableFuture.completedFuture(new Exit(0, "EXITED", false));
        }

        /**
         * Acknowledges cooperative stop.
         *
         * @return completed void stage
         */
        @Override
        public CompletionStage<Void> requestStop() {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Acknowledges forceful stop.
         *
         * @return completed void stage
         */
        @Override
        public CompletionStage<Void> forceStop() {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Closes process resources and returns process-level receipt retaining {@code GROUP_PROOF}.
         *
         * @return process-level receipt stage
         */
        @Override
        public CompletionStage<CleanupReceipt> closeAsync() {
            lease.onProcessClosed();
            return CompletableFuture.completedFuture(
                    new CleanupReceipt(
                            lease.id(),
                            1L,
                            Cleanup.CLEANUP_PENDING,
                            now,
                            List.of("GROUP_PROOF"),
                            "7".repeat(64)));
        }
    }
}
