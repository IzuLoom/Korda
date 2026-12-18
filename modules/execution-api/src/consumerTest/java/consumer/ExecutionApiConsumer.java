package consumer;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.ApprovalPort;
import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.ArtifactSpec;
import io.github.izuloom.korda.execution.ArtifactStore;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Command;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.Direction;
import io.github.izuloom.korda.execution.EventPage;
import io.github.izuloom.korda.execution.EvidenceStore;
import io.github.izuloom.korda.execution.ExecutionBackend;
import io.github.izuloom.korda.execution.ExecutionDigests;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.ExecutionHandle;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import io.github.izuloom.korda.execution.ExecutionMode;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionRuntime;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.ExitFact;
import io.github.izuloom.korda.execution.HostServices;
import io.github.izuloom.korda.execution.InputMode;
import io.github.izuloom.korda.execution.JournalPage;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.Outcome;
import io.github.izuloom.korda.execution.OutputChunk;
import io.github.izuloom.korda.execution.OutputPolicy;
import io.github.izuloom.korda.execution.Overflow;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.PlanDecision;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.ReceiptAttempt;
import io.github.izuloom.korda.execution.Reconciliation;
import io.github.izuloom.korda.execution.Recovery;
import io.github.izuloom.korda.execution.Reservation;
import io.github.izuloom.korda.execution.ResourceObserver;
import io.github.izuloom.korda.execution.ResourceRequest;
import io.github.izuloom.korda.execution.ResourceSample;
import io.github.izuloom.korda.execution.Running;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.ToolRef;
import io.github.izuloom.korda.execution.TransferRow;
import io.github.izuloom.korda.execution.TransferService;
import io.github.izuloom.korda.execution.TransferSpec;
import io.github.izuloom.korda.execution.TransferState;
import io.github.izuloom.korda.execution.TransferStore;
import io.github.izuloom.korda.execution.WorkspaceAccess;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Self-contained external consumer exercising {@code io.github.izuloom.korda:execution-api}
 * end-to-end across canonical digests, exception sanitization, plan/approve/submit/output/receipt/
 * reconcile lifecycle, denied calls, post-intent recovery, and multipart transfers without any
 * process runner, SDK, or JNI dependency.
 */
public final class ExecutionApiConsumer {
    private static final String ORACLE_XA_A =
            "1a5bae8e934e47f19683a0900553cf0d6e2496d6464a9a4c88d9bc4d13e57e38";
    private static final String ORACLE_XA_A_REVERSED =
            "0e06a7c3699f17108a9d4e494b0aee5702b1ed1ca147685c29ad27ef226928ab";
    private static final String ABC_SHA256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String PART0_ZERO_4M_SHA256 =
            "bb9f8df61474d25e71fa00722318cd387396ca1736605e1248821cc0de3d3af8";
    private static final String COMPLETE_4M_PLUS_3_SHA256 =
            "1024449d6498fd36bbdc0f93689f0d684c1ed8136d12f228072f4f19cf3fb3c3";
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String POLICY_DIGEST = "1".repeat(64);
    private static final String EVIDENCE_DIGEST = "3".repeat(64);

    /** Prevents instantiation. */
    private ExecutionApiConsumer() {}

    /**
     * Runs the complete standalone {@code execution-api} verification flow on JVM or GraalVM
     * Native Image.
     *
     * @param args unused command-line arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        // 1. Verify both 570-byte XA-A canonical digest vectors and ExecutionException sanitization.
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef workspace = new WorkspaceRef(target, "w-8", 12L);
        ExecutionSpec spec = buildXaASpec(workspace, List.of("one", "\u4e8c"));
        require(ORACLE_XA_A.equals(ExecutionDigests.spec(spec)), "XA-A canonical digest mismatch");
        ExecutionSpec reversed = buildXaASpec(workspace, List.of("\u4e8c", "one"));
        require(ORACLE_XA_A_REVERSED.equals(ExecutionDigests.spec(reversed)), "XA-A reversed digest mismatch");
        require("ExecutionSpec[redacted]".equals(spec.toString()), "ExecutionSpec toString not redacted");

        ExecutionException sanitized = ExecutionException.of(new Problem(
                "UNRECOGNIZED_CODE",
                "secret-password=123",
                true,
                Optional.of(Duration.ofSeconds(1)),
                "tr-san",
                Map.of("secret", "leaked", "channel", "STDOUT", "offset", "42")));
        require("UNKNOWN".equals(sanitized.problem().code()), "Unknown code not normalized");
        require("UNKNOWN".equals(sanitized.getMessage()), "Exception message must be code only");
        require(!sanitized.problem().retryable() && sanitized.problem().retryAfter().isEmpty(),
                "Unknown code must not retain retryability");
        require(sanitized.problem().details().equals(Map.of("channel", "STDOUT", "offset", "42")),
                "Detail allowlist failed");

        // 2. Plan -> Approve -> Submit -> Output -> Receipt -> Reconcile + Denied + Recovered flows.
        Clock utc = Clock.systemUTC();
        Instant now = Instant.ofEpochMilli(utc.millis());
        CallContext caller = new CallContext(
                "alice",
                Set.of("exec:plan", "exec:submit", "exec:read", "exec:raw"),
                "tr-1",
                "rq-1",
                now.plusSeconds(300),
                "idem-e9");

        DemoHost demo = new DemoHost(utc);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            HostServices services = new HostServices(
                    demo, demo, demo, demo, demo, demo, utc, System::nanoTime, io, timers, 8, 2);
            try (ExecutionRuntime runtime = ExecutionRuntime.open(demo, services)) {
                PlanDecision decision = runtime.plan(spec, caller).toCompletableFuture().join();
                require(decision.denial().isEmpty(), "Expected positive plan decision");
                ApprovedPlan approved = demo.approve(decision.planId(), caller).toCompletableFuture().join();

                ExecutionHandle handle = runtime.submit(approved, caller).toCompletableFuture().join();
                ExecutionReceipt receipt = handle.completion().toCompletableFuture().join();
                require(receipt.outcome() == Outcome.SUCCEEDED, "Expected SUCCEEDED outcome");
                require(receipt.cleanup() == Cleanup.CLEAN, "Expected CLEAN cleanup");
                require(receipt.exitCode().equals(OptionalInt.of(0)), "Expected exit code 0");

                OutputChunk chunk = runtime.read(spec.executionId(), Channel.STDOUT, 0L, 64, caller)
                        .toCompletableFuture().join();
                require("hello-exec".equals(new String(chunk.bytes(), StandardCharsets.UTF_8)),
                        "Unexpected stdout bytes");

                Reconciliation reconciled = runtime.reconcile(spec.executionId(), caller)
                        .toCompletableFuture().join();
                require(reconciled.outstanding().isEmpty(), "Expected zero outstanding obligations");

                // Denied call: wrong subject attempting inspect.
                CallContext intruder = new CallContext(
                        "mallory", Set.of("exec:read"), "tr-2", "rq-2", now.plusSeconds(300), "idem-m");
                try {
                    runtime.inspect(spec.executionId(), intruder).toCompletableFuture().join();
                    throw new AssertionError("Unauthorized inspect succeeded");
                } catch (CompletionException expected) {
                    require(expected.getCause() instanceof ExecutionException ee
                            && "ACCESS_DENIED".equals(ee.problem().code()),
                            "Expected ACCESS_DENIED");
                }

                // Recovered post-intent execution: never re-launches.
                ExecutionId recId = new ExecutionId("e-rec");
                demo.seedPostIntentUnknown(recId, buildSpecWithId(workspace, recId), caller, now);
                Reconciliation postRec = runtime.reconcile(recId, caller).toCompletableFuture().join();
                require(postRec.snapshot().observation() == Observation.UNKNOWN
                        && postRec.outstanding().contains("UNKNOWN"),
                        "Expected UNKNOWN reconciliation on ambiguous post-intent");
                require(demo.recoverCalls == 1 && demo.startCalls == 1,
                        "Post-intent recovery must never launch a second process");
            }

            // 3. Multipart TransferService (XA-O 4,194,307-byte and empty blob SHA-256 verification).
            DemoTransferStore transferStore = new DemoTransferStore();
            TransferService transfers = TransferService.open(transferStore, utc, io);
            FileRef dest = new FileRef(workspace, Area.WORKSPACE, List.of("blob.bin"));
            BlobRef expected4m3 = new BlobRef("sha256", COMPLETE_4M_PLUS_3_SHA256, 4_194_307L);
            TransferSpec txSpec = new TransferSpec(
                    workspace, Direction.UPLOAD, dest, expected4m3, now.plusSeconds(600));
            TransferState st0 = transfers.begin(txSpec, caller).toCompletableFuture().join();
            byte[] part1 = "abc".getBytes(StandardCharsets.UTF_8);
            byte[] part0 = new byte[4_194_304];
            transfers.putPart(st0.id(), 1, part1, ABC_SHA256, caller).toCompletableFuture().join();
            transfers.putPart(st0.id(), 0, part0, PART0_ZERO_4M_SHA256, caller).toCompletableFuture().join();
            BlobRef committed = transfers.commit(st0.id(), caller).toCompletableFuture().join();
            require(expected4m3.equals(committed), "Multipart transfer commit digest mismatch");
            transfers.abort(st0.id(), caller).toCompletableFuture().join();

            BlobRef emptyBlob = new BlobRef("sha256", EMPTY_SHA256, 0L);
            CallContext emptyCtx = new CallContext(
                    "alice", Set.of("exec:transfer"), "tr-3", "rq-3", now.plusSeconds(300), "idem-empty");
            TransferState emptyState = transfers.begin(
                    new TransferSpec(workspace, Direction.UPLOAD, dest, emptyBlob, now.plusSeconds(600)),
                    emptyCtx).toCompletableFuture().join();
            require(emptyBlob.equals(transfers.commit(emptyState.id(), emptyCtx).toCompletableFuture().join()),
                    "Empty transfer commit failed");
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
        System.out.println("EXECUTION_API_CONSUMER_OK");
    }

    /** Builds the deterministic XA-A specification with the given argument order. */
    private static ExecutionSpec buildXaASpec(WorkspaceRef workspace, List<String> argv) {
        return new ExecutionSpec(
                new ExecutionId("e9"),
                workspace,
                new Command(
                        new ToolRef("echo", "2".repeat(64)),
                        argv,
                        new FileRef(workspace, Area.WORKSPACE, List.of()),
                        Map.of(),
                        InputMode.CLOSED,
                        Optional.empty()),
                Map.of(
                        new FileRef(workspace, Area.WORKSPACE, List.of("a.txt")),
                        new BlobRef("sha256", ABC_SHA256, 3L)),
                new ResourceRequest(
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty()),
                new OutputPolicy(8_388_608L, Overflow.GAP),
                List.of(new ArtifactSpec(
                        "result",
                        new FileRef(workspace, Area.ARTIFACTS, List.of("reports", "result.xml")),
                        "application/xml",
                        1024L,
                        true)),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(30),
                Duration.ofMinutes(5));
    }

    /** Builds a minimal scriptless spec for a given execution ID. */
    private static ExecutionSpec buildSpecWithId(WorkspaceRef workspace, ExecutionId id) {
        return new ExecutionSpec(
                id,
                workspace,
                new Command(
                        new ToolRef("echo", "2".repeat(64)),
                        List.of("ok"),
                        new FileRef(workspace, Area.WORKSPACE, List.of()),
                        Map.of(),
                        InputMode.CLOSED,
                        Optional.empty()),
                Map.of(),
                new ResourceRequest(
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty()),
                new OutputPolicy(1024L, Overflow.GAP),
                List.of(),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(30),
                Duration.ofMinutes(5));
    }

    /** Computes lowercase SHA-256 hex digest of {@code bytes}. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Fails fast with an {@link AssertionError} when {@code condition} is false. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Standalone in-memory demo host implementing all explicit execution-api SPI ports. */
    private static final class DemoHost
            implements AdmissionPolicy,
                    ApprovalPort,
                    ExecutionJournal,
                    WorkspaceAccess,
                    ArtifactStore,
                    EvidenceStore,
                    ResourceObserver,
                    ExecutionBackend {
        private final Clock utc;
        private final Map<String, ExecutionSpec> plans = new ConcurrentHashMap<>();
        private final Map<String, ApprovedPlan> approvals = new ConcurrentHashMap<>();
        private final Map<ExecutionId, RuntimeRow> rows = new ConcurrentHashMap<>();
        private final Map<ExecutionId, String> subjects = new ConcurrentHashMap<>();
        private final Map<ExecutionId, ExecutionReceipt> initialReceipts = new ConcurrentHashMap<>();
        private final Map<ExecutionId, List<ExecutionEvent>> eventLogs = new ConcurrentHashMap<>();
        private final Map<String, ByteArrayOutputStream> spools = new ConcurrentHashMap<>();
        private final Map<String, ChannelEnd> frozen = new ConcurrentHashMap<>();
        int startCalls;
        int recoverCalls;

        /** Creates a standalone demo host backed by {@code utc}. */
        private DemoHost(Clock utc) {
            this.utc = utc;
        }

        /** Seeds an ambiguous post-intent STARTING row to exercise recovery without respawn. */
        private void seedPostIntentUnknown(
                ExecutionId id, ExecutionSpec spec, CallContext ctx, Instant now) {
            ApprovedPlan grant = new ApprovedPlan(
                    "pl-rec",
                    ExecutionDigests.spec(spec),
                    spec.workspace(),
                    POLICY_DIGEST,
                    EVIDENCE_DIGEST,
                    "grant-rec",
                    now.plusSeconds(300));
            ExecutionSnapshot snap = new ExecutionSnapshot(
                    id, 2L, Phase.STARTING, Observation.DISCONNECTED, Optional.empty(), new Cursor(""), Optional.empty());
            RuntimeRow row = new RuntimeRow(
                    snap,
                    spec,
                    grant,
                    "old-owner",
                    1L,
                    now.minusSeconds(1),
                    now.minusSeconds(5),
                    Optional.empty(),
                    now.plusSeconds(300),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty());
            rows.put(id, row);
            subjects.put(id, ctx.subject());
            eventLogs.put(id, new ArrayList<>());
        }

        /** Evaluates and stores a positive plan decision. */
        @Override
        public PlanDecision evaluate(ExecutionSpec spec, CallContext ctx) {
            String planId = "pl-" + spec.executionId().value();
            plans.put(planId, spec);
            return new PlanDecision(
                    planId,
                    ExecutionDigests.spec(spec),
                    spec.workspace(),
                    POLICY_DIGEST,
                    EVIDENCE_DIGEST,
                    Instant.ofEpochMilli(utc.millis()).plusSeconds(120),
                    Optional.empty());
        }

        /** Issues an approved plan for an evaluated plan identifier. */
        @Override
        public CompletionStage<ApprovedPlan> approve(String planId, CallContext ctx) {
            ExecutionSpec spec = plans.get(planId);
            ApprovedPlan plan = new ApprovedPlan(
                    planId,
                    ExecutionDigests.spec(spec),
                    spec.workspace(),
                    POLICY_DIGEST,
                    EVIDENCE_DIGEST,
                    "grant-" + planId,
                    Instant.ofEpochMilli(utc.millis()).plusSeconds(120));
            approvals.put(planId, plan);
            return CompletableFuture.completedFuture(plan);
        }

        /** Resolves an approved plan back to its stored specification. */
        @Override
        public ExecutionSpec resolve(ApprovedPlan plan, CallContext ctx) {
            ExecutionSpec spec = plans.get(plan.planId());
            if (spec == null || !plan.equals(approvals.get(plan.planId()))) {
                throw ExecutionException.of(new Problem(
                        "ACCESS_DENIED", "ACCESS_DENIED", false, Optional.empty(), ctx.traceId(), Map.of()));
            }
            return spec;
        }

        /** Reauthorizes a queued row for its original subject. */
        @Override
        public CallContext reauthorizeQueued(RuntimeRow claimed) {
            String subject = subjects.getOrDefault(claimed.snapshot().id(), "alice");
            return new CallContext(
                    subject,
                    Set.of("exec:submit", "exec:raw"),
                    "tr-reauth",
                    "rq-reauth",
                    claimed.grant().expiresAt(),
                    claimed.grant().authorizationRef());
        }

        /** Enforces subject ownership before any operation on {@code id}. */
        @Override
        public void require(ExecutionId id, String operation, CallContext ctx) {
            String owner = subjects.get(id);
            if (owner == null || !owner.equals(ctx.subject())) {
                throw ExecutionException.of(new Problem(
                        "ACCESS_DENIED", "ACCESS_DENIED", false, Optional.empty(), ctx.traceId(), Map.of()));
            }
        }

        /** Atomically reserves a queued execution row. */
        @Override
        public synchronized Reservation reserve(ExecutionSpec spec, ApprovedPlan plan, CallContext ctx) {
            RuntimeRow existing = rows.get(spec.executionId());
            if (existing != null) {
                return new Reservation(existing.snapshot(), false);
            }
            Instant now = Instant.ofEpochMilli(utc.millis());
            ExecutionSnapshot snap = new ExecutionSnapshot(
                    spec.executionId(), 1L, Phase.QUEUED, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.empty());
            RuntimeRow row = new RuntimeRow(
                    snap,
                    spec,
                    plan,
                    "demo-owner",
                    1L,
                    now.plusSeconds(30),
                    now,
                    Optional.empty(),
                    now.plus(spec.runTimeout()),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty());
            rows.put(spec.executionId(), row);
            subjects.put(spec.executionId(), ctx.subject());
            List<ExecutionEvent> events = new ArrayList<>();
            events.add(new ExecutionEvent(
                    1, spec.executionId(), 1L, "ev-1", now, ctx.traceId(), Optional.empty(), new Cursor(""), new Changed(Phase.QUEUED)));
            eventLogs.put(spec.executionId(), events);
            return new Reservation(snap, true);
        }

        /** Loads the current committed snapshot for {@code id}. */
        @Override
        public ExecutionSnapshot load(ExecutionId id) {
            RuntimeRow row = rows.get(id);
            return row == null ? null : row.snapshot();
        }

        /** Returns the immutable revision-1 receipt once committed. */
        @Override
        public Optional<ExecutionReceipt> initialReceipt(ExecutionId id, CallContext ctx) {
            return Optional.ofNullable(initialReceipts.get(id));
        }

        /** Atomically commits a new revision and events under CAS. */
        @Override
        public synchronized boolean commit(long expectedRevision, RuntimeRow next, List<ExecutionEvent> events) {
            RuntimeRow cur = rows.get(next.snapshot().id());
            if (cur == null || cur.snapshot().revision() != expectedRevision) {
                return false;
            }
            rows.put(next.snapshot().id(), next);
            eventLogs.computeIfAbsent(next.snapshot().id(), unused -> new ArrayList<>()).addAll(events);
            next.snapshot().receipt().ifPresent(r -> initialReceipts.putIfAbsent(next.snapshot().id(), r));
            return true;
        }

        /** Returns an empty pending page after initial demo startup. */
        @Override
        public JournalPage<ExecutionSnapshot> pending(Optional<String> continuation, int limit) {
            return new JournalPage<>(List.of(), Optional.empty());
        }

        /** Returns authorized events after {@code floor}/{@code after}. */
        @Override
        public EventPage events(ExecutionId id, Cursor floor, Cursor after, int limit, CallContext ctx) {
            List<ExecutionEvent> all = eventLogs.getOrDefault(id, List.of());
            return new EventPage(0L, List.of(), floor, false, !all.isEmpty() && initialReceipts.containsKey(id));
        }

        /** Returns an empty outbox page for the standalone demo. */
        @Override
        public JournalPage<ReceiptAttempt> outbox(Optional<String> continuation, int limit) {
            return new JournalPage<>(List.of(), Optional.empty());
        }

        /** Returns false for unused demo defer calls. */
        @Override
        public boolean defer(String receiptId, long revision, long expectedAttempts, Duration delay) {
            return false;
        }

        /** No-op receipt acknowledgement in demo host. */
        @Override
        public void ack(String receiptId, long revision) {}

        /** Loads the current privileged runtime row for {@code id}. */
        @Override
        public RuntimeRow row(ExecutionId id) {
            return rows.get(id);
        }

        /** Claims or renews ownership of {@code id} under revision CAS. */
        @Override
        public synchronized Optional<RuntimeRow> claim(
                ExecutionId id, long expectedRevision, String owner, Instant until) {
            RuntimeRow cur = rows.get(id);
            if (cur == null || cur.snapshot().revision() != expectedRevision) {
                return Optional.empty();
            }
            long nextEpoch = cur.owner().equals(owner) ? cur.epoch() : cur.epoch() + 1L;
            RuntimeRow updated = new RuntimeRow(
                    cur.snapshot(),
                    cur.spec(),
                    cur.grant(),
                    owner,
                    nextEpoch,
                    until,
                    cur.queuedAt(),
                    cur.startedAt(),
                    cur.jobDeadline(),
                    cur.stop(),
                    cur.stopCause(),
                    cur.creationFingerprint());
            rows.put(id, updated);
            return Optional.of(updated);
        }

        /** Mints a simple base64url cursor token for {@code seq}. */
        @Override
        public Cursor cursor(ExecutionId id, long seq, CallContext ctx) {
            String raw = id.value() + ":" + seq;
            return new Cursor(Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
        }

        /** Returns a live workspace lease bound to {@code ref}. */
        @Override
        public WorkspaceLease current(WorkspaceRef ref, CallContext ctx) {
            Instant now = Instant.ofEpochMilli(utc.millis());
            return new WorkspaceLease(new LeaseId("a".repeat(64)), ref, "b".repeat(64), now.plusSeconds(300));
        }

        /** Acquires a close-once demo workspace writer slot. */
        @Override
        public AutoCloseable acquireSlot(ExecutionSpec spec, CallContext ctx) {
            return () -> {};
        }

        /** Publishes one demo artifact manifest matching {@code spec}. */
        @Override
        public CompletionStage<ArtifactManifest> collect(
                ExecutionId id, ArtifactSpec spec, WorkspaceLease lease, CallContext ctx) {
            return CompletableFuture.completedFuture(new ArtifactManifest(
                    "art-1",
                    1L,
                    id,
                    spec.name(),
                    spec.mediaType(),
                    new BlobRef("sha256", ABC_SHA256, 3L),
                    "demo-origin",
                    "auth-art-1",
                    Instant.ofEpochMilli(utc.millis()).plusSeconds(600),
                    true));
        }

        /** Lists demo artifacts. */
        @Override
        public CompletionStage<List<ArtifactManifest>> list(ExecutionId id, CallContext ctx) {
            return CompletableFuture.completedFuture(List.of());
        }

        /** Opens a demo artifact stream. */
        @Override
        public CompletionStage<InputStream> open(String id, long version, long offset, CallContext ctx) {
            return CompletableFuture.completedFuture(new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));
        }

        /** Exports a demo artifact blob reference. */
        @Override
        public CompletionStage<BlobRef> export(String id, long version, FileRef to, CallContext ctx) {
            return CompletableFuture.completedFuture(new BlobRef("sha256", ABC_SHA256, 3L));
        }

        /** Expires a demo artifact version. */
        @Override
        public CompletionStage<Void> expire(String id, long version, CallContext ctx) {
            return CompletableFuture.completedFuture(null);
        }

        /** Appends raw bytes to the in-memory channel spool. */
        @Override
        public synchronized void append(
                ExecutionId id, long writerEpoch, Channel channel, long offset, byte[] bytes) {
            spools.computeIfAbsent(id.value() + ":" + channel.name(), unused -> new ByteArrayOutputStream())
                    .writeBytes(bytes);
        }

        /** Reads raw bytes from the in-memory channel spool. */
        @Override
        public synchronized OutputChunk read(
                ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx) {
            byte[] all = spools.getOrDefault(id.value() + ":" + channel.name(), new ByteArrayOutputStream()).toByteArray();
            int start = (int) Math.min(offset, all.length);
            int end = Math.min(all.length, start + maxBytes);
            return new OutputChunk(channel, offset, Arrays.copyOfRange(all, start, end), end == all.length, false);
        }

        /** Freezes the channel spool and computes exact observed and retained SHA-256 digests. */
        @Override
        public synchronized ChannelEnd freeze(ExecutionId id, long writerEpoch, Channel channel, boolean eof) {
            String key = id.value() + ":" + channel.name();
            return frozen.computeIfAbsent(key, unused -> {
                byte[] all = spools.getOrDefault(key, new ByteArrayOutputStream()).toByteArray();
                String hex = sha256Hex(all);
                return new ChannelEnd(all.length, all.length, !eof, eof, hex, hex);
            });
        }

        /** Returns a minimal process resource sample with unavailable dimensions marked missing. */
        @Override
        public ResourceSample sample(ExecutionId id, long writerEpoch, long sampleOrd, ProcessView view) {
            return new ResourceSample(
                    "process",
                    Instant.ofEpochMilli(utc.millis()),
                    Duration.ofSeconds(1),
                    Map.of("cpuTimeNanos", 10L * sampleOrd),
                    "demo-monitor",
                    Set.of("rssBytes", "peakBytes", "ioRead", "ioWrite", "networkIn", "networkOut", "gpuTimeNanos", "vramBytes"));
        }

        /** Returns an empty resource summary for the demo run. */
        @Override
        public List<ResourceSample> summary(ExecutionId id) {
            return List.of();
        }

        /** Reports SANDBOX_REQUIRED as the backend trust mode. */
        @Override
        public ExecutionMode mode() {
            return ExecutionMode.SANDBOX_REQUIRED;
        }

        /** Starts a deterministic fake running process emitting {@code "hello-exec"} and exiting 0. */
        @Override
        public synchronized CompletionStage<Running> start(
                ExecutionSpec spec, WorkspaceLease lease, String intentId, CallContext ctx) {
            startCalls++;
            Instant startedAt = Instant.ofEpochMilli(utc.millis());
            ProcessView view = new ProcessView(
                    "proc-" + intentId, Optional.empty(), startedAt, OptionalLong.of(42L), true, OptionalInt.empty(), OptionalInt.empty());
            Running fake = new Running() {
                /** Returns the immutable process view. */
                @Override
                public ProcessView view() {
                    return view;
                }

                /** Returns a sink stdin stream. */
                @Override
                public OutputStream stdin() {
                    return OutputStream.nullOutputStream();
                }

                /** Returns deterministic stdout bytes. */
                @Override
                public InputStream stdout() {
                    return new ByteArrayInputStream("hello-exec".getBytes(StandardCharsets.UTF_8));
                }

                /** Returns empty stderr bytes. */
                @Override
                public InputStream stderr() {
                    return InputStream.nullInputStream();
                }

                /** Completes with clean exit code 0. */
                @Override
                public CompletionStage<ExitFact> exit() {
                    return CompletableFuture.completedFuture(
                            new ExitFact(OptionalInt.of(0), OptionalInt.empty(), false, false, startedAt.plusMillis(10)));
                }

                /** Completes stop immediately. */
                @Override
                public CompletionStage<Void> stop(Duration grace) {
                    return CompletableFuture.completedFuture(null);
                }

                /** Proves clean backend cleanup. */
                @Override
                public CompletionStage<Cleanup> finish() {
                    return CompletableFuture.completedFuture(Cleanup.CLEAN);
                }
            };
            return CompletableFuture.completedFuture(fake);
        }

        /** Reports UNKNOWN without launching any process during post-intent recovery. */
        @Override
        public synchronized CompletionStage<Recovery> recover(String intentId) {
            recoverCalls++;
            return CompletableFuture.completedFuture(
                    new Recovery(Observation.UNKNOWN, Optional.empty(), Optional.empty(), Cleanup.CLEANUP_PENDING));
        }
    }

    /** Standalone in-memory receiving TransferStore for consumer multipart transfer verification. */
    private static final class DemoTransferStore implements TransferStore {
        private final Map<String, TransferRow> rows = new ConcurrentHashMap<>();
        private final Map<String, Map<Integer, byte[]>> parts = new ConcurrentHashMap<>();
        private int seq;

        /** Creates an empty demo transfer store. */
        private DemoTransferStore() {}

        /** Reserves a fresh transfer row at revision 1. */
        @Override
        public synchronized TransferRow reserve(TransferSpec spec, CallContext ctx) {
            String id = "tx-" + (++seq);
            TransferRow row = new TransferRow(
                    spec, new TransferState(id, 4_194_304, Set.of(), false, spec.expiresAt()), 1L, false);
            rows.put(id, row);
            parts.put(id, new ConcurrentHashMap<>());
            return row;
        }

        /** Loads the current transfer row for {@code id}. */
        @Override
        public synchronized TransferRow load(String id, CallContext ctx) {
            return rows.get(id);
        }

        /** Stages one verified part copy under revision CAS. */
        @Override
        public synchronized boolean stage(
                String id, long revision, int index, byte[] bytes, String digest, CallContext ctx) {
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.state().committed() || cur.aborted()) {
                return false;
            }
            parts.get(id).put(index, bytes.clone());
            Set<Integer> nextPresent = new LinkedHashSet<>(cur.state().present());
            nextPresent.add(index);
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, 4_194_304, nextPresent, false, cur.state().expiresAt()),
                    revision + 1L,
                    false));
            return true;
        }

        /** Opens an immutable stream over the staged part bytes. */
        @Override
        public synchronized InputStream openPart(String id, long revision, int index, CallContext ctx) {
            byte[] data = parts.getOrDefault(id, Map.of()).get(index);
            return data == null ? null : new ByteArrayInputStream(data);
        }

        /** Atomically marks the transfer committed at {@code revision}. */
        @Override
        public synchronized boolean publish(String id, long revision, BlobRef blob, CallContext ctx) {
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.aborted()) {
                return false;
            }
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, 4_194_304, cur.state().present(), true, cur.state().expiresAt()),
                    revision + 1L,
                    false));
            return true;
        }

        /** Discards an uncommitted transfer row at {@code revision}. */
        @Override
        public synchronized boolean discard(String id, long revision, CallContext ctx) {
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.state().committed()) {
                return false;
            }
            parts.get(id).clear();
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, 4_194_304, Set.of(), false, cur.state().expiresAt()),
                    revision + 1L,
                    true));
            return true;
        }

        /** Sweeps zero rows in the demo store. */
        @Override
        public int sweep(Instant now, int limit) {
            return 0;
        }
    }
}
