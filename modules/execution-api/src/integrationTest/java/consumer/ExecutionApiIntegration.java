package consumer;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.ArtifactSpec;
import io.github.izuloom.korda.execution.ArtifactStore;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.CancelAck;
import io.github.izuloom.korda.execution.CancelRequest;
import io.github.izuloom.korda.execution.Cancellation;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Command;
import io.github.izuloom.korda.execution.Cursor;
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
import io.github.izuloom.korda.execution.InputChunk;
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
import io.github.izuloom.korda.execution.Recorded;
import io.github.izuloom.korda.execution.Recovery;
import io.github.izuloom.korda.execution.Reservation;
import io.github.izuloom.korda.execution.ResourceObserver;
import io.github.izuloom.korda.execution.ResourceRequest;
import io.github.izuloom.korda.execution.ResourceSample;
import io.github.izuloom.korda.execution.Running;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.ToolRef;
import io.github.izuloom.korda.execution.WorkspaceAccess;
import io.github.izuloom.korda.execution.WriteAck;
import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LocalWorkspaces;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceHost;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import io.github.izuloom.korda.workspace.Workspaces;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Standalone external integration probe combining the sealed {@code execution-api} candidate JAR
 * with the upstream {@code workspace} JAR: acquires a real {@link LocalWorkspaces} lease, runs a
 * {@code STREAM} execution with sequenced stdin writes, Flow event replay, artifact collection that
 * remains readable after workspace release, natural-exit cancel race, and idempotent drain/close.
 */
public final class ExecutionApiIntegration {
    private static final String POLICY_DIGEST = "1".repeat(64);
    private static final String EVIDENCE_DIGEST = "4".repeat(64);
    private static final String ABC_SHA256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Prevents instantiation. */
    private ExecutionApiIntegration() {}

    /**
     * Runs the standalone workspace + execution-api integration suite.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("korda-exec-int-").toRealPath();
        if (base.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
        }
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            Clock utc = Clock.systemUTC();
            Instant now = Instant.ofEpochMilli(utc.millis());
            TargetRef target = new TargetRef("pc-2", "worker", "i-4");
            WorkspaceRef wsRef = new WorkspaceRef(target, "w-8", 12L);

            io.github.izuloom.korda.workspace.CallContext wsCtx =
                    new io.github.izuloom.korda.workspace.CallContext(
                            "int-u1", Set.of("ws:all"), "tr-ws1", "rq-ws1", now.plusSeconds(300), "k-ws1");

            WorkspaceHost wsHost = LocalWorkspaces.open(base, target, new IntegrationHostGuard(), utc, System::nanoTime, io);
            try {
                wsHost.recover().toCompletableFuture().join();
                Workspaces sessions = wsHost.sessions(wsCtx);
                WorkspaceRequest wsReq = new WorkspaceRequest(
                        wsRef,
                        List.of(
                                new Grant(new FileRef(wsRef, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE)),
                                new Grant(new FileRef(wsRef, Area.ARTIFACTS, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXPORT))),
                        Duration.ofSeconds(120),
                        1024L,
                        POLICY_DIGEST);
                WorkspaceLease lease = sessions.acquire(wsReq, wsCtx).toCompletableFuture().join();

                // Populate required artifact reports/result.xml = "abc" inside the real workspace.
                FileRef artFile = new FileRef(wsRef, Area.ARTIFACTS, List.of("reports", "result.xml"));
                try (RootPin pin = wsHost.resolver().pin(lease, wsCtx).toCompletableFuture().join()) {
                    Path artDir = pin.directory(new FileRef(wsRef, Area.ARTIFACTS, List.of()), Access.WRITE);
                    Files.createDirectories(artDir.resolve("reports"));
                    try (SeekableByteChannel ch = pin.create(artFile)) {
                        ch.write(ByteBuffer.wrap("abc".getBytes(StandardCharsets.UTF_8)));
                    }
                }

                IntegrationHost hostImpl = new IntegrationHost(utc, wsHost, lease, wsCtx);
                HostServices services = new HostServices(
                        hostImpl, hostImpl, hostImpl, hostImpl, hostImpl, hostImpl,
                        utc, System::nanoTime, io, timers, 16, 2);

                CallContext execCtx = new CallContext(
                        "int-u1",
                        Set.of("exec:plan", "exec:submit", "exec:read", "exec:raw", "exec:write"),
                        "tr-e1",
                        "rq-e1",
                        now.plusSeconds(300),
                        "k-exec-1");

                ExecutionSpec spec = new ExecutionSpec(
                        new ExecutionId("e-int-1"),
                        wsRef,
                        new Command(
                                new ToolRef("echo-stream", "2".repeat(64)),
                                List.of("stream"),
                                new FileRef(wsRef, Area.WORKSPACE, List.of()),
                                Map.of(),
                                InputMode.STREAM,
                                Optional.empty()),
                        Map.of(),
                        new ResourceRequest(
                                Optional.empty(), Optional.empty(), Optional.empty(),
                                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                        new OutputPolicy(4096L, Overflow.GAP),
                        List.of(new ArtifactSpec("result", artFile, "application/xml", 1024L, true)),
                        ExecutionMode.SANDBOX_REQUIRED,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(2));

                ExecutionReceipt receipt;
                try (ExecutionRuntime runtime = ExecutionRuntime.open(hostImpl, services)) {
                    PlanDecision decision = runtime.plan(spec, execCtx).toCompletableFuture().join();
                    require(decision.denial().isEmpty(), "Expected positive plan");
                    ApprovedPlan approved = hostImpl.issueApproval(decision.planId());

                    ExecutionHandle handle = runtime.submit(approved, execCtx).toCompletableFuture().join();
                    hostImpl.awaitProcessRunning();

                    // Sequenced stdin write, idempotent duplicate, gap rejection, and closeInput twice.
                    byte[] payload = "xyz".getBytes(StandardCharsets.UTF_8);
                    WriteAck ack1 = handle.write(new InputChunk(1L, payload)).toCompletableFuture().join();
                    WriteAck ack1Dup = handle.write(new InputChunk(1L, payload)).toCompletableFuture().join();
                    require(ack1.acceptedThrough() == 3L && ack1Dup.acceptedThrough() == 3L,
                            "Expected idempotent acceptedThrough=3");

                    try {
                        handle.write(new InputChunk(3L, payload)).toCompletableFuture().join();
                        throw new AssertionError("Expected INPUT_GAP");
                    } catch (CompletionException expected) {
                        require(expected.getCause() instanceof ExecutionException ee
                                && "INPUT_GAP".equals(ee.problem().code()),
                                "Expected INPUT_GAP code");
                    }

                    handle.closeInput().toCompletableFuture().join();
                    handle.closeInput().toCompletableFuture().join();

                    // Observe event stream via Flow.Publisher until completion.
                    CountDownLatch flowDone = new CountDownLatch(1);
                    List<ExecutionEvent> receivedEvents = new ArrayList<>();
                    handle.events(new Cursor("")).subscribe(new Flow.Subscriber<>() {
                        /** Requests unbounded events on subscribe. */
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            subscription.request(Long.MAX_VALUE);
                        }

                        /** Records each delivered event. */
                        @Override
                        public void onNext(ExecutionEvent item) {
                            receivedEvents.add(item);
                        }

                        /** Signals failure if an unexpected error occurs. */
                        @Override
                        public void onError(Throwable throwable) {
                            flowDone.countDown();
                        }

                        /** Releases latch on terminal completion. */
                        @Override
                        public void onComplete() {
                            flowDone.countDown();
                        }
                    });

                    receipt = handle.completion().toCompletableFuture().join();
                    require(flowDone.await(10, TimeUnit.SECONDS), "Flow subscriber did not complete");
                    require(receipt.outcome() == Outcome.SUCCEEDED && receipt.cleanup() == Cleanup.CLEAN,
                            "Expected SUCCEEDED + CLEAN");
                    require(receipt.artifacts().size() == 1
                            && ABC_SHA256.equals(receipt.artifacts().get(0).blob().digest()),
                            "Expected collected artifact with abc SHA-256");
                    require(receivedEvents.stream().anyMatch(e -> e.detail() instanceof Recorded),
                            "Expected Recorded event in Flow stream");

                    // Late cancel after natural completion returns ALREADY_FINISHED.
                    CancelAck lateCancel = runtime.cancel(
                            spec.executionId(),
                            new CancelRequest("USER_ABORT", Duration.ofSeconds(1)),
                            execCtx).toCompletableFuture().join();
                    require(lateCancel.status() == Cancellation.ALREADY_FINISHED,
                            "Late cancel must return ALREADY_FINISHED");

                    // Idempotent double drain and close leave borrowed host usable.
                    runtime.drain(Duration.ofSeconds(1)).toCompletableFuture().join();
                    runtime.drain(Duration.ofSeconds(1)).toCompletableFuture().join();
                }

                // Release workspace and verify frozen artifact remains independently readable (XA-K).
                sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
                ArtifactManifest art = receipt.artifacts().get(0);
                try (InputStream artIn = hostImpl.open(art.artifactId(), art.version(), 0L, execCtx)
                        .toCompletableFuture().join()) {
                    String content = new String(artIn.readAllBytes(), StandardCharsets.UTF_8);
                    require("abc".equals(content), "Exported artifact did not survive workspace release");
                }
            } finally {
                wsHost.close();
            }
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
            deleteRecursively(base);
        }
        System.out.println("EXECUTION_API_INTEGRATION_OK");
    }

    /** Fails fast with an {@link AssertionError} when {@code condition} is false. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Computes lowercase SHA-256 hex digest of {@code bytes}. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Deletes a temporary directory tree best-effort. */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup
                }
            });
        }
    }

    /** Minimal workspace HostGuard for standalone integration execution. */
    private static final class IntegrationHostGuard implements HostGuard {
        /** Creates an integration host guard. */
        private IntegrationHostGuard() {}

        /** Permits matching subject sessions. */
        @Override
        public boolean permits(
                io.github.izuloom.korda.workspace.CallContext session,
                io.github.izuloom.korda.workspace.CallContext caller,
                WorkspaceRef ref,
                List<Grant> grants) {
            return session.subject().equals(caller.subject());
        }

        /** Computes a deterministic path identity string from basic file attributes. */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                Object key = attrs.fileKey();
                return key != null ? key.toString() : path.toRealPath(LinkOption.NOFOLLOW_LINKS).toString();
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        /** Rejects symbolic links and out-of-root paths. */
        @Override
        public boolean safe(Path root, Path target, Access access) {
            return target.normalize().startsWith(root.normalize()) && !Files.isSymbolicLink(target);
        }

        /** Reports workspace quiescence for cleanup verification. */
        @Override
        public boolean quiescent(WorkspaceRef ref) {
            return true;
        }

        /** No-op metadata persistence hook for temp integration tests. */
        @Override
        public void persist(Path path) {}
    }

    /** In-memory integration host bridging real {@link WorkspaceHost} with {@link ExecutionRuntime}. */
    private static final class IntegrationHost
            implements AdmissionPolicy,
                    ExecutionJournal,
                    WorkspaceAccess,
                    ArtifactStore,
                    EvidenceStore,
                    ResourceObserver,
                    ExecutionBackend {
        private final Clock utc;
        private final WorkspaceHost wsHost;
        private final WorkspaceLease lease;
        private final io.github.izuloom.korda.workspace.CallContext wsCtx;
        private final Map<String, ExecutionSpec> plans = new ConcurrentHashMap<>();
        private final Map<String, ApprovedPlan> approvals = new ConcurrentHashMap<>();
        private final Map<ExecutionId, RuntimeRow> rows = new ConcurrentHashMap<>();
        private final Map<ExecutionId, ExecutionReceipt> initialReceipts = new ConcurrentHashMap<>();
        private final Map<ExecutionId, List<ExecutionEvent>> eventLogs = new ConcurrentHashMap<>();
        private final Map<String, ByteArrayOutputStream> spools = new ConcurrentHashMap<>();
        private final Map<String, ChannelEnd> frozen = new ConcurrentHashMap<>();
        private final Map<String, byte[]> storedArtifacts = new ConcurrentHashMap<>();
        private final CountDownLatch runningLatch = new CountDownLatch(1);

        /** Creates an integration host bound to {@code wsHost} and {@code lease}. */
        private IntegrationHost(
                Clock utc,
                WorkspaceHost wsHost,
                WorkspaceLease lease,
                io.github.izuloom.korda.workspace.CallContext wsCtx) {
            this.utc = utc;
            this.wsHost = wsHost;
            this.lease = lease;
            this.wsCtx = wsCtx;
        }

        /** Issues an approved plan for {@code planId}. */
        private ApprovedPlan issueApproval(String planId) {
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
            return plan;
        }

        /** Waits until the simulated child process has started and bound pipes. */
        private void awaitProcessRunning() throws InterruptedException {
            ExecutionApiIntegration.require(runningLatch.await(10, TimeUnit.SECONDS), "Process did not start in time");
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

        /** Resolves a valid approved plan to its stored specification. */
        @Override
        public ExecutionSpec resolve(ApprovedPlan plan, CallContext ctx) {
            return plans.get(plan.planId());
        }

        /** Reauthorizes a queued row for {@code int-u1}. */
        @Override
        public CallContext reauthorizeQueued(RuntimeRow claimed) {
            return new CallContext(
                    "int-u1",
                    Set.of("exec:submit", "exec:read", "exec:raw", "exec:write"),
                    "tr-re",
                    "rq-re",
                    claimed.grant().expiresAt(),
                    claimed.grant().authorizationRef());
        }

        /** Authorizes {@code int-u1} operations. */
        @Override
        public void require(ExecutionId id, String operation, CallContext ctx) {
            if (!"int-u1".equals(ctx.subject())) {
                throw ExecutionException.of(new Problem(
                        "ACCESS_DENIED", "ACCESS_DENIED", false, Optional.empty(), ctx.traceId(), Map.of()));
            }
        }

        /** Reserves a queued execution row and initial Changed(QUEUED) event. */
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
                    snap, spec, plan, "int-owner", 1L, now.plusSeconds(30), now,
                    Optional.empty(), now.plus(spec.runTimeout()), Optional.empty(), Optional.empty(), Optional.empty());
            rows.put(spec.executionId(), row);
            List<ExecutionEvent> list = new ArrayList<>();
            list.add(new ExecutionEvent(
                    1, spec.executionId(), 1L, "ev-1", now, ctx.traceId(), Optional.empty(), new Cursor("c1"), new Changed(Phase.QUEUED)));
            eventLogs.put(spec.executionId(), list);
            return new Reservation(snap, true);
        }

        /** Loads the current committed snapshot for {@code id}. */
        @Override
        public ExecutionSnapshot load(ExecutionId id) {
            RuntimeRow row = rows.get(id);
            return row == null ? null : row.snapshot();
        }

        /** Returns the immutable initial receipt when committed. */
        @Override
        public Optional<ExecutionReceipt> initialReceipt(ExecutionId id, CallContext ctx) {
            return Optional.ofNullable(initialReceipts.get(id));
        }

        /** Commits a new row revision and contiguous events under CAS. */
        @Override
        public synchronized boolean commit(long expectedRevision, RuntimeRow next, List<ExecutionEvent> events) {
            RuntimeRow cur = rows.get(next.snapshot().id());
            if (cur == null || cur.snapshot().revision() != expectedRevision) {
                return false;
            }
            rows.put(next.snapshot().id(), next);
            List<ExecutionEvent> log = eventLogs.computeIfAbsent(next.snapshot().id(), unused -> new ArrayList<>());
            for (ExecutionEvent ev : events) {
                long seq = log.size() + 1L;
                log.add(new ExecutionEvent(
                        1,
                        ev.executionId(),
                        seq,
                        ev.eventId(),
                        ev.occurredAt(),
                        ev.correlationId(),
                        ev.causationId(),
                        new Cursor("c" + seq),
                        ev.detail()));
            }
            next.snapshot().receipt().ifPresent(r -> initialReceipts.putIfAbsent(next.snapshot().id(), r));
            return true;
        }

        /** Returns an empty pending page. */
        @Override
        public JournalPage<ExecutionSnapshot> pending(Optional<String> continuation, int limit) {
            return new JournalPage<>(List.of(), Optional.empty());
        }

        /** Reads contiguous events strictly after {@code max(floor, after)}. */
        @Override
        public synchronized EventPage events(ExecutionId id, Cursor floor, Cursor after, int limit, CallContext ctx) {
            long floorSeq = parseSeq(floor);
            long afterSeq = parseSeq(after);
            long resolved = Math.max(floorSeq, afterSeq);
            List<ExecutionEvent> log = eventLogs.getOrDefault(id, List.of());
            List<ExecutionEvent> slice = new ArrayList<>();
            for (ExecutionEvent ev : log) {
                if (ev.seq() > resolved && slice.size() < limit) {
                    slice.add(ev);
                }
            }
            boolean hasMore = log.size() > resolved + slice.size();
            boolean terminal = !hasMore && log.stream().anyMatch(e -> e.detail() instanceof Recorded);
            Cursor next = slice.isEmpty()
                    ? (floorSeq >= afterSeq ? floor : after)
                    : slice.get(slice.size() - 1).cursor();
            return new EventPage(resolved, slice, next, hasMore, terminal);
        }

        /** Parses a synthetic integration cursor token {@code c<seq>} or empty origin. */
        private static long parseSeq(Cursor c) {
            if (c.value().isEmpty()) {
                return 0L;
            }
            return Long.parseLong(c.value().substring(1));
        }

        /** Returns an empty outbox page. */
        @Override
        public JournalPage<ReceiptAttempt> outbox(Optional<String> continuation, int limit) {
            return new JournalPage<>(List.of(), Optional.empty());
        }

        /** No-op defer. */
        @Override
        public boolean defer(String receiptId, long revision, long expectedAttempts, Duration delay) {
            return false;
        }

        /** No-op ack. */
        @Override
        public void ack(String receiptId, long revision) {}

        /** Loads the privileged runtime row. */
        @Override
        public RuntimeRow row(ExecutionId id) {
            return rows.get(id);
        }

        /** Claims ownership under revision CAS. */
        @Override
        public synchronized Optional<RuntimeRow> claim(
                ExecutionId id, long expectedRevision, String owner, Instant until) {
            RuntimeRow cur = rows.get(id);
            if (cur == null || cur.snapshot().revision() != expectedRevision) {
                return Optional.empty();
            }
            long epoch = cur.owner().equals(owner) ? cur.epoch() : cur.epoch() + 1L;
            RuntimeRow updated = new RuntimeRow(
                    cur.snapshot(), cur.spec(), cur.grant(), owner, epoch, until,
                    cur.queuedAt(), cur.startedAt(), cur.jobDeadline(),
                    cur.stop(), cur.stopCause(), cur.creationFingerprint());
            rows.put(id, updated);
            return Optional.of(updated);
        }

        /** Mints a synthetic cursor for {@code seq}. */
        @Override
        public Cursor cursor(ExecutionId id, long seq, CallContext ctx) {
            return seq == 0L ? new Cursor("") : new Cursor("c" + seq);
        }

        /** Returns the live workspace lease. */
        @Override
        public WorkspaceLease current(WorkspaceRef ref, CallContext ctx) {
            return lease;
        }

        /** Acquires a close-once writer slot. */
        @Override
        public AutoCloseable acquireSlot(ExecutionSpec spec, CallContext ctx) {
            return () -> {};
        }

        /** Collects the declared artifact from the real pinned workspace into independent storage. */
        @Override
        public CompletionStage<ArtifactManifest> collect(
                ExecutionId id, ArtifactSpec spec, WorkspaceLease activeLease, CallContext ctx) {
            try (RootPin pin = wsHost.resolver().pin(activeLease, wsCtx).toCompletableFuture().join();
                 SeekableByteChannel ch = pin.read(spec.source(), Access.EXPORT)) {
                ByteBuffer buf = ByteBuffer.allocate((int) ch.size());
                while (buf.hasRemaining() && ch.read(buf) >= 0) {
                    // Read full artifact file
                }
                byte[] frozenCopy = buf.array();
                String artId = "art-" + spec.name();
                storedArtifacts.put(artId + ":1", frozenCopy);
                return CompletableFuture.completedFuture(new ArtifactManifest(
                        artId,
                        1L,
                        id,
                        spec.name(),
                        spec.mediaType(),
                        new BlobRef("sha256", sha256Hex(frozenCopy), frozenCopy.length),
                        "int-origin",
                        "auth-art",
                        Instant.ofEpochMilli(utc.millis()).plusSeconds(600),
                        true));
            } catch (Exception ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }

        /** Lists collected artifacts. */
        @Override
        public CompletionStage<List<ArtifactManifest>> list(ExecutionId id, CallContext ctx) {
            return CompletableFuture.completedFuture(List.of());
        }

        /** Opens the frozen immutable artifact copy independently of workspace lifetime. */
        @Override
        public CompletionStage<InputStream> open(String id, long version, long offset, CallContext ctx) {
            byte[] data = storedArtifacts.get(id + ":" + version);
            if (data == null) {
                return CompletableFuture.failedFuture(ExecutionException.of(new Problem(
                        "NOT_FOUND", "NOT_FOUND", false, Optional.empty(), ctx.traceId(), Map.of())));
            }
            return CompletableFuture.completedFuture(
                    new ByteArrayInputStream(Arrays.copyOfRange(data, (int) offset, data.length)));
        }

        /** Unused export stub. */
        @Override
        public CompletionStage<BlobRef> export(String id, long version, FileRef to, CallContext ctx) {
            return CompletableFuture.completedFuture(new BlobRef("sha256", ABC_SHA256, 3L));
        }

        /** Unused expire stub. */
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

        /** Reads raw bytes from the spool. */
        @Override
        public synchronized OutputChunk read(
                ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx) {
            byte[] all = spools.getOrDefault(id.value() + ":" + channel.name(), new ByteArrayOutputStream()).toByteArray();
            int start = (int) Math.min(offset, all.length);
            int end = Math.min(all.length, start + maxBytes);
            return new OutputChunk(channel, offset, Arrays.copyOfRange(all, start, end), end == all.length, false);
        }

        /** Freezes the channel spool once. */
        @Override
        public synchronized ChannelEnd freeze(ExecutionId id, long writerEpoch, Channel channel, boolean eof) {
            String key = id.value() + ":" + channel.name();
            return frozen.computeIfAbsent(key, unused -> {
                byte[] all = spools.getOrDefault(key, new ByteArrayOutputStream()).toByteArray();
                String hex = sha256Hex(all);
                return new ChannelEnd(all.length, all.length, !eof, eof, hex, hex);
            });
        }

        /** Produces a valid resource sample. */
        @Override
        public ResourceSample sample(ExecutionId id, long writerEpoch, long sampleOrd, ProcessView view) {
            return new ResourceSample(
                    "process",
                    Instant.ofEpochMilli(utc.millis()),
                    Duration.ofSeconds(1),
                    Map.of("cpuTimeNanos", 5L * sampleOrd),
                    "int-monitor",
                    Set.of("rssBytes", "peakBytes", "ioRead", "ioWrite", "networkIn", "networkOut", "gpuTimeNanos", "vramBytes"));
        }

        /** Returns an empty resource summary. */
        @Override
        public List<ResourceSample> summary(ExecutionId id) {
            return List.of();
        }

        /** Reports SANDBOX_REQUIRED mode. */
        @Override
        public ExecutionMode mode() {
            return ExecutionMode.SANDBOX_REQUIRED;
        }

        /** Starts a piped echo process that reads stdin until EOF, echoes it to stdout, and exits 0. */
        @Override
        public CompletionStage<Running> start(
                ExecutionSpec spec, WorkspaceLease activeLease, String intentId, CallContext ctx) {
            try {
                PipedOutputStream stdinOut = new PipedOutputStream();
                PipedInputStream stdinIn = new PipedInputStream(stdinOut);
                PipedOutputStream stdoutIn = new PipedOutputStream();
                PipedInputStream stdoutOut = new PipedInputStream(stdoutIn);
                CompletableFuture<ExitFact> exitFuture = new CompletableFuture<>();
                Instant startedAt = Instant.ofEpochMilli(utc.millis());
                ProcessView view = new ProcessView(
                        "proc-" + intentId, Optional.empty(), startedAt, OptionalLong.of(77L), true, OptionalInt.empty(), OptionalInt.empty());

                Thread worker = new Thread(() -> {
                    try (stdinIn; stdoutIn) {
                        byte[] data = stdinIn.readAllBytes();
                        stdoutIn.write(data);
                        stdoutIn.flush();
                        exitFuture.complete(new ExitFact(
                                OptionalInt.of(0), OptionalInt.empty(), false, false, Instant.ofEpochMilli(utc.millis())));
                    } catch (IOException ex) {
                        exitFuture.complete(new ExitFact(
                                OptionalInt.of(1), OptionalInt.empty(), false, false, Instant.ofEpochMilli(utc.millis())));
                    }
                }, "int-echo-proc");
                worker.setDaemon(true);
                worker.start();
                runningLatch.countDown();

                Running running = new Running() {
                    /** Returns the process view. */
                    @Override
                    public ProcessView view() {
                        return view;
                    }

                    /** Returns the process stdin pipe. */
                    @Override
                    public OutputStream stdin() {
                        return stdinOut;
                    }

                    /** Returns the process stdout pipe. */
                    @Override
                    public InputStream stdout() {
                        return stdoutOut;
                    }

                    /** Returns empty stderr. */
                    @Override
                    public InputStream stderr() {
                        return InputStream.nullInputStream();
                    }

                    /** Returns the exit future. */
                    @Override
                    public CompletionStage<ExitFact> exit() {
                        return exitFuture;
                    }

                    /** Closes stdin to stop the echo worker. */
                    @Override
                    public CompletionStage<Void> stop(Duration grace) {
                        try {
                            stdinOut.close();
                        } catch (IOException ignored) {
                            // Ignore close errors during stop
                        }
                        return CompletableFuture.completedFuture(null);
                    }

                    /** Reports verified CLEAN cleanup. */
                    @Override
                    public CompletionStage<Cleanup> finish() {
                        return CompletableFuture.completedFuture(Cleanup.CLEAN);
                    }
                };
                return CompletableFuture.completedFuture(running);
            } catch (IOException ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }

        /** Returns UNKNOWN on unused recovery calls. */
        @Override
        public CompletionStage<Recovery> recover(String intentId) {
            return CompletableFuture.completedFuture(
                    new Recovery(Observation.UNKNOWN, Optional.empty(), Optional.empty(), Cleanup.CLEANUP_PENDING));
        }
    }
}
