package io.github.izuloom.korda.release.internal.run;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.Check;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceSink;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Operation;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Replay;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.WorkerInput;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import io.github.izuloom.korda.release.internal.plan.FloorValidator;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded scenario coordinator backing {@link ScenarioRunner} and {@link ReleaseContext}.
 *
 * <p>Owns a fixed platform-thread pool bounded by {@link Policy#maxWorkers()}, a fair atomic
 * {@link PermitSet}, streaming {@code trace.jsonl} hashing, bounded MPSC observation queuing,
 * exact integer pacing via {@link BucketClock}, atomic single-transition operation outcomes, and
 * idempotent evidence sealing.
 */
public final class Coordinator implements ScenarioRunner {

    private static final int TRACE_QUEUE_CAPACITY = 4_096;
    private static final long CANCEL_GRACE_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final HexFormat LOWER_HEX = HexFormat.of();
    private static final ThreadLocal<Long> CURRENT_OP_INDEX = ThreadLocal.withInitial(() -> -1L);

    private final Policy policy;
    private final ReleasePlan plan;
    private final Identity identity;
    private final WorkerInput input;
    private final EvidenceSink sink;
    private final ClockSource clock;
    private final Path realFixtureRoot;
    private final Path realOutputRoot;
    private final Map<ScenarioKey, Resolved> resolvedByKey;
    private final PermitSet permits;
    private final ExecutorService workers;
    private final Map<ScenarioKey, ContextImpl> openedContexts = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    /**
     * Validates bindings and roots and creates a production {@link ScenarioRunner} using the system
     * monotonic and wall clock.
     *
     * @param policy protected policy
     * @param plan normalized release plan
     * @param id protected execution identity
     * @param input host worker input roots and fingerprint
     * @param sink concurrency-safe evidence sink
     * @return new bounded {@link ScenarioRunner}
     */
    public static ScenarioRunner create(
            Policy policy, ReleasePlan plan, Identity id, WorkerInput input, EvidenceSink sink) {
        return createWithClock(policy, plan, id, input, sink, ClockSource.system());
    }

    /**
     * Creates a {@link Coordinator} with an injectable {@link ClockSource} for deterministic tests.
     *
     * @param policy protected policy
     * @param plan normalized release plan
     * @param id protected execution identity
     * @param input host worker input roots and fingerprint
     * @param sink concurrency-safe evidence sink
     * @param clock monotonic and wall clock source
     * @return new coordinator instance
     */
    public static Coordinator createWithClock(
            Policy policy,
            ReleasePlan plan,
            Identity id,
            WorkerInput input,
            EvidenceSink sink,
            ClockSource clock) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(clock, "clock");

        if (!FloorValidator.matchesCanonicalDigest(policy)) {
            throw new IllegalArgumentException("Policy fields do not match the approved digest");
        }
        if (!plan.policyDigest().equals(policy.digest())) {
            throw new IllegalArgumentException("Plan policyDigest does not match policy.digest()");
        }
        if (!plan.planDigest().equals(CanonicalDigest.planDigest(plan))) {
            throw new IllegalArgumentException("Plan planDigest does not match canonical plan hash");
        }
        if (!id.policyDigest().equals(policy.digest())) {
            throw new IllegalArgumentException("Identity policyDigest does not match policy.digest()");
        }
        if (!id.planDigest().equals(plan.planDigest())) {
            throw new IllegalArgumentException("Identity planDigest does not match plan.planDigest()");
        }

        Map<ScenarioKey, Resolved> byKey = new LinkedHashMap<>();
        for (Resolved r : plan.scenarios()) {
            FloorValidator.validateAgainstFloor(policy, r.key(), r.effective());
            byKey.put(r.key(), r);
        }
        if (!byKey.keySet().equals(policy.required())) {
            throw new IllegalArgumentException("Plan scenarios do not match policy required keys");
        }

        Path realFix;
        Path realOut;
        try {
            realFix = SecureFiles.requireExistingDirectory(input.fixtureRoot(), "fixtureRoot");
            realOut = SecureFiles.requireEmptyDirectory(input.outputRoot(), "outputRoot");
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid worker roots: " + ex.getMessage(), ex);
        }
        if (realFix.equals(realOut) || realFix.startsWith(realOut) || realOut.startsWith(realFix)) {
            throw new IllegalArgumentException("Resolved fixtureRoot and outputRoot overlap");
        }

        return new Coordinator(policy, plan, id, input, sink, clock, realFix, realOut, byKey);
    }

    /**
     * Constructs a validated coordinator owning its fixed platform worker pool and permit set.
     *
     * @param policy policy
     * @param plan plan
     * @param identity execution identity
     * @param input worker input
     * @param sink evidence sink
     * @param clock clock source
     * @param realFixtureRoot verified real fixture root
     * @param realOutputRoot verified real empty output root
     * @param resolvedByKey scenario lookup map
     */
    private Coordinator(
            Policy policy,
            ReleasePlan plan,
            Identity identity,
            WorkerInput input,
            EvidenceSink sink,
            ClockSource clock,
            Path realFixtureRoot,
            Path realOutputRoot,
            Map<ScenarioKey, Resolved> resolvedByKey) {
        this.policy = policy;
        this.plan = plan;
        this.identity = identity;
        this.input = input;
        this.sink = sink;
        this.clock = clock;
        this.realFixtureRoot = realFixtureRoot;
        this.realOutputRoot = realOutputRoot;
        this.resolvedByKey = Collections.unmodifiableMap(resolvedByKey);
        this.permits = new PermitSet(policy.maxWorkers());
        AtomicInteger threadNum = new AtomicInteger(1);
        this.workers = Executors.newFixedThreadPool(policy.maxWorkers(), runnable -> {
            Thread t = new Thread(runnable, "korda-release-worker-" + threadNum.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Returns the internal {@link PermitSet} for diagnostic assertions in tests.
     *
     * @return permit allocator owned by this coordinator
     */
    public PermitSet permitSet() {
        return permits;
    }

    /**
     * Returns true if any opened scenario context currently has worker tasks executing.
     *
     * @return true when at least one worker callback has not yet exited
     */
    public boolean hasInFlightWorkers() {
        for (ContextImpl ctx : openedContexts.values()) {
            if (ctx.countStillRunning() > 0) {
                return true;
            }
        }
        return false;
    }

    /** {@inheritDoc} */
    @Override
    public ReleaseContext open(ScenarioKey key) {
        Objects.requireNonNull(key, "key");
        Resolved resolved = resolvedByKey.get(key);
        if (resolved == null) {
            throw new IllegalArgumentException("ScenarioKey not in plan: " + key);
        }
        lifecycleLock.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("ScenarioRunner is already closed");
            }
            if (openedContexts.containsKey(key)) {
                throw new IllegalStateException("ScenarioKey already opened: " + key);
            }
            Path scenarioDir = realOutputRoot.resolve(CanonicalDigest.scenarioKeyDigest(key));
            if (Files.exists(scenarioDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Scenario output directory already exists: " + scenarioDir);
            }
            try {
                Files.createDirectory(scenarioDir);
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed creating scenario output directory", ex);
            }
            ContextImpl ctx = new ContextImpl(
                    resolved, Thread.currentThread(), scenarioDir, clock.monotonicNanos(), clock.utcNow());
            openedContexts.put(key, ctx);
            return ctx;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
        } finally {
            lifecycleLock.unlock();
        }
        Throwable primary = null;
        for (ContextImpl ctx : openedContexts.values()) {
            try {
                ctx.close();
            } catch (Throwable t) {
                if (primary == null) {
                    primary = t;
                } else {
                    primary.addSuppressed(t);
                }
            }
        }
        permits.signalAll();
        workers.shutdownNow();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (primary != null) {
            if (primary instanceof RuntimeException re) {
                throw re;
            }
            if (primary instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(primary);
        }
    }

    /** Per-scenario {@link ReleaseContext} owned by its opening thread. */
    private final class ContextImpl implements ReleaseContext {

        private final Resolved resolved;
        private final Settings settings;
        private final Thread ownerThread;
        private final Path scenarioDir;
        private final Path traceFile;
        private final long openNanos;
        private final long totalDeadlineNanos;
        private final Instant startInstant;
        private final TraceWriter trace;
        private final ArrayBlockingQueue<TraceSample> sampleQueue = new ArrayBlockingQueue<>(TRACE_QUEUE_CAPACITY);
        private final Map<String, CanonicalDigest.AttachmentRecord> attachments = new LinkedHashMap<>();
        private final List<Finding> findings = new ArrayList<>();
        private final ReentrantLock stateLock = new ReentrantLock();
        private final Condition stateChanged = stateLock.newCondition();

        private boolean executed;
        private boolean isReplay;
        private boolean closedCtx;
        private boolean stopAdmitting;
        private boolean failed;
        private boolean cancelledRun;
        private boolean timedOutRun;
        private boolean traceOverflow;
        private boolean attachmentsSealed;
        private UncheckedIOException ioFailure;
        private long scheduled;
        private long started;
        private long succeeded;
        private long failedOps;
        private long cancelledOps;
        private long skipped;
        private long activeNanos;
        private List<Bucket> sealedBuckets = List.of();
        private PermitSet.Lease activeLease;
        private int activeWorkersInFlight;
        /** At most one unconfirmed start per context keeps generated indices contiguous. */
        private InFlightOp reservation;
        private long stateVersion;
        private final List<InFlightOp> inFlight = new ArrayList<>();

        /**
         * Opens a new scenario context, creating its streaming {@code trace.jsonl} writer.
         *
         * @param resolved resolved scenario configuration
         * @param ownerThread thread that opened this context
         * @param scenarioDir exclusive scenario output directory
         * @param openNanos monotonic start timestamp
         * @param startInstant UTC start timestamp
         */
        ContextImpl(
                Resolved resolved,
                Thread ownerThread,
                Path scenarioDir,
                long openNanos,
                Instant startInstant) {
            this.resolved = resolved;
            this.settings = resolved.effective();
            this.ownerThread = ownerThread;
            this.scenarioDir = scenarioDir;
            this.traceFile = scenarioDir.resolve("trace.jsonl");
            this.openNanos = openNanos;
            long deadlineDurNanos = Validation.toNanosChecked(settings.deadline(), "deadline");
            this.totalDeadlineNanos = openNanos + deadlineDurNanos;
            this.startInstant = startInstant;
            try {
                this.trace = new TraceWriter(traceFile);
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed creating trace.jsonl", ex);
            }
        }

        /** {@inheritDoc} */
        @Override
        public void verifyEach(Check check) {
            Objects.requireNonNull(check, "check");
            beginSingleExecution(false);
            runGenerated(check);
        }

        /** {@inheritDoc} */
        @Override
        public void replay(List<Replay> inputs, Check check) {
            Objects.requireNonNull(inputs, "inputs");
            Objects.requireNonNull(check, "check");
            beginSingleExecution(true);
            List<ReplayReader.VerifiedStep> steps;
            try {
                steps = ReplayReader.validateAndVerify(realFixtureRoot, inputs);
            } catch (IllegalArgumentException ex) {
                recordFailureFinding("INVALID_REPLAY", "valid replay inputs", Validation.sanitizeTokenText(ex.getMessage()), OptionalLong.empty());
                throw ex;
            } catch (UncheckedIOException ex) {
                recordIoFailure(ex);
                throw ex;
            }
            runReplay(steps, check);
        }

        /** {@inheritDoc} */
        @Override
        public void observe(String metric, long value, String unit) {
            Validation.requireIdentifier(metric, "metric");
            Validation.requireUnit(unit, "unit");
            stateLock.lock();
            try {
                if (closedCtx) {
                    throw new IllegalStateException("ReleaseContext is already closed");
                }
                long opIdx = CURRENT_OP_INDEX.get();
                if (!sampleQueue.offer(new TraceSample(opIdx, metric, value, unit))) {
                    traceOverflow = true;
                    failed = true;
                    stopAdmitting = true;
                    addFindingLocked(new Finding(
                            "TRACE_OVERFLOW", "queue<=" + TRACE_QUEUE_CAPACITY, "overflow",
                            opIdx >= 0L ? OptionalLong.of(opIdx) : OptionalLong.empty()));
                    stateChanged.signalAll();
                }
            } finally {
                stateLock.unlock();
            }
        }

        /** {@inheritDoc} */
        @Override
        public void attachEvidence(String name, Path file) {
            Validation.requireIdentifier(name, "name");
            Objects.requireNonNull(file, "file");
            stateLock.lock();
            try {
                if (closedCtx) {
                    throw new IllegalStateException("ReleaseContext is already closed");
                }
                if (attachments.containsKey(name)) {
                    throw new IllegalArgumentException("Duplicate attachment name: " + name);
                }
                // Reserve name immediately to prevent races.
                attachments.put(name, null);
            } finally {
                stateLock.unlock();
            }

            try {
                SecureFiles.HashedBytes snap = SecureFiles.readAndHashRegularFile(
                        file, SecureFiles.MAX_ATTACHMENT_BYTES);
                Path attachDir = scenarioDir.resolve("attachments");
                if (!Files.exists(attachDir, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(attachDir);
                }
                Path dest = attachDir.resolve(name);
                SecureFiles.writeAtomicallyCreateNew(dest, snap.bytes());
                stateLock.lock();
                try {
                    attachments.put(name, new CanonicalDigest.AttachmentRecord(snap.size(), snap.sha256()));
                } finally {
                    stateLock.unlock();
                }
            } catch (IOException ex) {
                stateLock.lock();
                try {
                    attachments.remove(name);
                } finally {
                    stateLock.unlock();
                }
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                if (msg.contains("Symbolic link") || msg.contains("Not a plain regular file")
                        || msg.contains("exceeds maximum size") || msg.contains("Hard-link")) {
                    IllegalArgumentException iae = new IllegalArgumentException("Invalid attachment " + name + ": " + msg, ex);
                    recordFailureFinding("INVALID_ATTACHMENT", "bounded regular file", Validation.sanitizeTokenText(msg), OptionalLong.empty());
                    throw iae;
                }
                UncheckedIOException uio = new UncheckedIOException("Failed attaching evidence " + name, ex);
                recordIoFailure(uio);
                throw uio;
            }
        }

        /** {@inheritDoc} */
        @Override
        public void fail(String code, String detail) {
            Validation.requireIdentifier(code, "code");
            Objects.requireNonNull(detail, "detail");
            stateLock.lock();
            try {
                if (closedCtx) {
                    throw new IllegalStateException("ReleaseContext is already closed");
                }
                long opIdx = CURRENT_OP_INDEX.get();
                failed = true;
                stopAdmitting = true;
                addFindingLocked(new Finding(
                        code,
                        "pass",
                        Validation.sanitizeTokenText(detail),
                        opIdx >= 0L ? OptionalLong.of(opIdx) : OptionalLong.empty()));
                stateChanged.signalAll();
            } finally {
                stateLock.unlock();
            }
            throw new AssertionError("Scenario failed with code " + code);
        }

        /** {@inheritDoc} */
        @Override
        public void close() {
            boolean shouldClose;
            stateLock.lock();
            try {
                if (closedCtx) {
                    return;
                }
                closedCtx = true;
                stopAdmitting = true;
                shouldClose = true;
                stateChanged.signalAll();
            } finally {
                stateLock.unlock();
            }
            if (!shouldClose) {
                return;
            }

            boolean unusedContext;
            Verdict finalVerdict;
            Counts counts;
            List<Finding> finalFindings;
            UncheckedIOException existingIo;
            String traceSha256;

            stateLock.lock();
            try {
                unusedContext = !executed;
                if (unusedContext) {
                    failed = true;
                    addFindingLocked(new Finding("UNUSED_CONTEXT", "verifyEach or replay executed", "unused", OptionalLong.empty()));
                }
                drainSamplesLocked();
                existingIo = ioFailure;
            } finally {
                stateLock.unlock();
            }

            // Seal attachments.json and trace.jsonl.
            try {
                if (!attachmentsSealed) {
                    Map<String, CanonicalDigest.AttachmentRecord> cleanAttachments = new LinkedHashMap<>();
                    stateLock.lock();
                    try {
                        for (Map.Entry<String, CanonicalDigest.AttachmentRecord> e : attachments.entrySet()) {
                            if (e.getValue() != null) {
                                cleanAttachments.put(e.getKey(), e.getValue());
                            }
                        }
                    } finally {
                        stateLock.unlock();
                    }
                    String attachJson = CanonicalDigest.canonicalAttachmentsJson(cleanAttachments);
                    SecureFiles.writeAtomicallyCreateNew(
                            scenarioDir.resolve("attachments.json"),
                            attachJson.getBytes(StandardCharsets.UTF_8));
                    attachmentsSealed = true;
                }
                traceSha256 = trace.closeAndDigest();
            } catch (IOException ex) {
                UncheckedIOException uio = new UncheckedIOException("Failed sealing scenario outputs", ex);
                existingIo = existingIo == null ? uio : existingIo;
                traceSha256 = CanonicalDigest.sha256Hex(new byte[0]);
            }

            // Release permits only for cleanly drained workers.
            if (activeLease != null) {
                int stuck = countStillRunning();
                int releasedWorkers = Math.max(0, activeLease.workerCount() - stuck);
                permits.release(activeLease, releasedWorkers);
                activeLease = null;
            }

            stateLock.lock();
            try {
                if (failed || existingIo != null || failedOps > 0L || timedOutRun || traceOverflow) {
                    finalVerdict = Verdict.FAIL;
                } else if (cancelledRun || cancelledOps > 0L || unusedContext) {
                    finalVerdict = Verdict.INCOMPLETE;
                } else {
                    finalVerdict = Verdict.PASS;
                }
                counts = new Counts(
                        scheduled,
                        started,
                        succeeded,
                        failedOps,
                        cancelledOps,
                        skipped,
                        0L,
                        0L,
                        activeNanos,
                        sealedBuckets);
                finalFindings = List.copyOf(findings);
            } finally {
                stateLock.unlock();
            }

            Instant endInstant = clock.utcNow();
            if (endInstant.isBefore(startInstant)) {
                endInstant = startInstant;
            }
            String cleanupRef = CanonicalDigest.cleanupRef(identity, resolved.key());
            // A clean cancellation is incomplete. Only a confirmed failure supplies a nonzero exit.
            int exitCode = finalVerdict == Verdict.FAIL ? 1 : 0;
            Evidence evidence = new Evidence(
                    identity,
                    resolved.key(),
                    "scenario",
                    input.toolVersion(),
                    startInstant,
                    endInstant,
                    exitCode,
                    finalVerdict,
                    counts,
                    traceSha256,
                    input.environmentDigest(),
                    cleanupRef,
                    finalFindings);

            UncheckedIOException sinkError = null;
            try {
                sink.accept(evidence);
            } catch (IOException ex) {
                sinkError = new UncheckedIOException("EvidenceSink rejected evidence", ex);
            }

            if (sinkError != null) {
                if (existingIo != null) {
                    existingIo.addSuppressed(sinkError);
                    throw existingIo;
                }
                throw sinkError;
            }
            if (existingIo != null) {
                throw existingIo;
            }
            if (finalVerdict != Verdict.PASS || unusedContext) {
                throw new AssertionError(
                        "Scenario " + resolved.key() + " finished with verdict " + finalVerdict);
            }
        }

        /**
         * Validates ownership thread, open state, and single-submission constraint.
         *
         * @param replay whether this submission is {@link #replay}
         */
        private void beginSingleExecution(boolean replay) {
            if (Thread.currentThread() != ownerThread) {
                throw new IllegalStateException("ReleaseContext must be executed on its opening thread");
            }
            stateLock.lock();
            try {
                if (closedCtx) {
                    throw new IllegalStateException("ReleaseContext is already closed");
                }
                if (executed) {
                    throw new IllegalStateException("ReleaseContext already executed verifyEach or replay");
                }
                executed = true;
                isReplay = replay;
            } finally {
                stateLock.unlock();
            }
        }

        /**
         * Executes generated deterministic operations per REL-1.2 mode, pacing, deadline, and worker
         * budget rules.
         *
         * @param check user callback
         */
        private void runGenerated(Check check) {
            if (!acquireLease()) {
                throw new AssertionError("ADMISSION_TIMEOUT acquiring permits/resources for " + resolved.key());
            }

            long t0 = clock.monotonicNanos();
            long opTimeoutNanos = Validation.toNanosChecked(settings.opTimeout(), "opTimeout");
            boolean paced = settings.ratePerSecond().isPresent();
            int rate = paced ? settings.ratePerSecond().getAsInt() : 0;
            BucketClock bucketClock = paced ? new BucketClock(rate) : null;
            Mode mode = settings.mode();
            long targetCount = switch (mode) {
                case ONCE -> 1L;
                case COUNT, BOTH -> settings.iterations().orElse(Validation.levelCount(settings.level()));
                case DURATION -> Long.MAX_VALUE;
            };
            long durationNanos = settings.duration().isPresent()
                    ? Validation.toNanosChecked(settings.duration().get(), "duration")
                    : 0L;
            long durationCutoffNanos = (mode == Mode.DURATION || mode == Mode.BOTH)
                    ? t0 + durationNanos
                    : Long.MAX_VALUE;

            int maxParallel = settings.parallelism();
            long nextSlot = 0L;
            long lastAdmittedSlot = -1L;
            Error fatalError = null;

            try {
                while (true) {
                    long now = clock.monotonicNanos();
                    // 1. Process expiries (equality expires), then completions, then drain samples.
                    fatalError = processExpiriesAndCompletions(now, t0, mode, durationNanos, bucketClock);
                    if (fatalError != null) {
                        break;
                    }

                    // Check total deadline.
                    if (now >= totalDeadlineNanos) {
                        stateLock.lock();
                        try {
                            // Waiting out a fully earned interval may reach the deadline. Only
                            // callbacks completed strictly before their own deadline count.
                            boolean earned = switch (mode) {
                                case COUNT -> paced && succeeded == targetCount
                                        && BucketClock.slotStartNanos(nextSlot, rate) <= totalDeadlineNanos - t0;
                                case DURATION -> succeeded > 0 && durationCutoffNanos <= totalDeadlineNanos;
                                case BOTH -> succeeded >= targetCount && durationCutoffNanos <= totalDeadlineNanos;
                                case ONCE -> false;
                            };
                            if (earned && reservation == null && activeWorkersInFlight == 0) {
                                break;
                            }
                            timedOutRun = true;
                            failed = true;
                            stopAdmitting = true;
                            addFindingLocked(new Finding("TIMEOUT", "within deadline", "deadline_exceeded", OptionalLong.empty()));
                        } finally {
                            stateLock.unlock();
                        }
                        break;
                    }

                    // Check thread interrupt.
                    if (Thread.currentThread().isInterrupted()) {
                        stateLock.lock();
                        try {
                            cancelledRun = true;
                            stopAdmitting = true;
                            addFindingLocked(new Finding("CANCELLED", "completed", "interrupted", OptionalLong.empty()));
                        } finally {
                            stateLock.unlock();
                        }
                        break;
                    }

                    boolean stopped;
                    long curSucceeded;
                    long nextIndex;
                    boolean pending;
                    int curOutstanding;
                    long observedVersion;
                    stateLock.lock();
                    try {
                        stopped = stopAdmitting || failed || cancelledRun || closed.get();
                        curSucceeded = succeeded;
                        nextIndex = started;
                        pending = reservation != null;
                        curOutstanding = activeWorkersInFlight;
                        observedVersion = stateVersion;
                    } finally {
                        stateLock.unlock();
                    }

                    if (stopped) {
                        break;
                    }
                    if (pending) {
                        waitUntilOrChange(earliestExpiry(totalDeadlineNanos), observedVersion);
                        continue;
                    }

                    // 2. Determine whether mode launch condition still requires new starts.
                    boolean moreDemand = switch (mode) {
                        case ONCE -> (nextIndex == 0L);
                        case COUNT -> (curSucceeded + curOutstanding < targetCount);
                        case DURATION -> (now < durationCutoffNanos) && (nextIndex < Validation.MAX_OPERATIONS);
                        case BOTH -> {
                            boolean needTime = now < durationCutoffNanos;
                            boolean needCount = (curSucceeded + curOutstanding) < targetCount;
                            yield (needTime || needCount) && (nextIndex < Validation.MAX_OPERATIONS);
                        }
                    };

                    if (!moreDemand) {
                        if (curOutstanding == 0) {
                            // COUNT earns the complete interval of its final admitted slot.
                            if (paced && mode == Mode.COUNT) {
                                long end = t0 + BucketClock.slotStartNanos(nextSlot, rate);
                                if (now < end) {
                                    waitUntilOrChange(Math.min(end, totalDeadlineNanos), observedVersion);
                                    continue;
                                }
                            }
                            // For BOTH, if count already reached before duration cutoff, wait until cutoff.
                            if (mode == Mode.BOTH && now < durationCutoffNanos) {
                                long wakeAt = Math.min(durationCutoffNanos, totalDeadlineNanos);
                                waitUntilOrChange(wakeAt, observedVersion);
                                continue;
                            }
                            // For DURATION, if duration not yet reached, wait until cutoff.
                            if (mode == Mode.DURATION && now < durationCutoffNanos) {
                                long wakeAt = Math.min(durationCutoffNanos, totalDeadlineNanos);
                                waitUntilOrChange(wakeAt, observedVersion);
                                continue;
                            }
                            break;
                        }
                        long wakeAt = earliestExpiry(totalDeadlineNanos);
                        if ((mode == Mode.DURATION || mode == Mode.BOTH) && now < durationCutoffNanos) {
                            wakeAt = Math.min(wakeAt, durationCutoffNanos);
                        }
                        waitUntilOrChange(wakeAt, observedVersion);
                        continue;
                    }

                    // 3. Handle pacing slots if rate-limited.
                    long slotForThisLaunch = -1L;
                    boolean stopAtDuration = mode == Mode.DURATION
                            || (mode == Mode.BOTH && curSucceeded + curOutstanding >= targetCount);
                    if (paced) {
                        long elapsed = Math.max(0L, now - t0);
                        long eligibleSlot = bucketClock.firstNonExpiredSlot(nextSlot, elapsed);
                        if (eligibleSlot > nextSlot) {
                            // Once the count is covered, BOTH has the same remaining demand as DURATION.
                            long cappedEligible = eligibleSlot;
                            if (stopAtDuration) {
                                long maxDurSlots = Validation.ceilDurationCount(settings.duration().get(), rate);
                                cappedEligible = Math.min(cappedEligible, maxDurSlots);
                            }
                            if (cappedEligible > nextSlot) {
                                long deltaSkipped = bucketClock.recordSkippedRange(nextSlot, cappedEligible);
                                stateLock.lock();
                                try {
                                    skipped += deltaSkipped;
                                    scheduled += deltaSkipped;
                                } finally {
                                    stateLock.unlock();
                                }
                                nextSlot = cappedEligible;
                            }
                            if (stopAtDuration && now >= durationCutoffNanos) {
                                continue;
                            }
                        }

                        long slotStartOffset = BucketClock.slotStartNanos(nextSlot, rate);
                        long slotStartAbs = t0 + slotStartOffset;
                        if (stopAtDuration && slotStartOffset >= durationNanos) {
                            // No more slots due before duration cutoff.
                            long wakeAt = Math.min(durationCutoffNanos, totalDeadlineNanos);
                            if (curOutstanding > 0) {
                                wakeAt = Math.min(wakeAt, earliestExpiry(totalDeadlineNanos));
                            }
                            if (now < wakeAt) {
                                waitUntilOrChange(wakeAt, observedVersion);
                                continue;
                            }
                            if (curOutstanding == 0) {
                                break;
                            }
                            continue;
                        }

                        if (now < slotStartAbs) {
                            long wakeAt = Math.min(slotStartAbs, earliestExpiry(totalDeadlineNanos));
                            waitUntilOrChange(wakeAt, observedVersion);
                            continue;
                        }

                        // Slot window [T(k), T(k+1)) is active. Need a worker permit to start.
                        if (curOutstanding >= maxParallel) {
                            long slotEndAbs = t0 + BucketClock.slotStartNanos(nextSlot + 1L, rate);
                            long wakeAt = Math.min(slotEndAbs, earliestExpiry(totalDeadlineNanos));
                            waitUntilOrChange(wakeAt, observedVersion);
                            continue;
                        }

                        slotForThisLaunch = nextSlot;
                        nextSlot++;
                        lastAdmittedSlot = slotForThisLaunch;
                    } else {
                        if (curOutstanding >= maxParallel) {
                            waitUntilOrChange(earliestExpiry(totalDeadlineNanos), observedVersion);
                            continue;
                        }
                    }

                    // The worker checks the slot again immediately before issuing the index.
                    long cutoff = stopAtDuration ? durationCutoffNanos : Long.MAX_VALUE;
                    submitOperation(nextIndex, Optional.empty(), check, opTimeoutNanos, t0,
                            slotForThisLaunch, bucketClock, cutoff);
                }

                // Drain remaining in-flight operations.
                Error drainFatal = drainInFlight(t0, mode, durationNanos, bucketClock);
                if (fatalError == null) {
                    fatalError = drainFatal;
                }
            } finally {
                long endMono = clock.monotonicNanos();
                long elapsedActive = Math.max(0L, endMono - t0);
                // Close final buckets and check mode + rate thresholds.
                stateLock.lock();
                try {
                    activeNanos = elapsedActive;
                    if (paced) {
                        if (mode == Mode.DURATION || mode == Mode.BOTH) {
                            // Account any trailing skipped slots up to duration cutoff if run did not fail early.
                            if (!failed && !cancelledRun && !timedOutRun) {
                                long totalDurSlots = Validation.ceilDurationCount(settings.duration().get(), rate);
                                if (nextSlot < totalDurSlots) {
                                    long trail = bucketClock.recordSkippedRange(nextSlot, totalDurSlots);
                                    skipped += trail;
                                    scheduled += trail;
                                    nextSlot = totalDurSlots;
                                }
                            }
                        } else if (lastAdmittedSlot >= 0L) {
                            bucketClock.ensureBucket((int) (lastAdmittedSlot / rate));
                        }
                        List<Finding> rateFindings = new ArrayList<>();
                        if (!cancelledRun && !bucketClock.checkTolerances(settings.tolerancePpm(), rateFindings)) {
                            failed = true;
                            for (Finding f : rateFindings) {
                                addFindingLocked(f);
                            }
                        }
                        sealedBuckets = bucketClock.seal();
                    }

                    // Mode completion checks (only if not cancelled without independent failure).
                    if (!cancelledRun) {
                        switch (mode) {
                            case ONCE -> {
                                if (succeeded < 1L && !failed) {
                                    failed = true;
                                    addFindingLocked(new Finding("COUNT_SHORTFALL", "succeeded>=1", "succeeded=" + succeeded, OptionalLong.empty()));
                                }
                            }
                            case COUNT -> {
                                if (succeeded < targetCount) {
                                    failed = true;
                                    addFindingLocked(new Finding("COUNT_SHORTFALL", "succeeded>=" + targetCount, "succeeded=" + succeeded, OptionalLong.empty()));
                                }
                            }
                            case DURATION -> {
                                if (succeeded < 1L) {
                                    failed = true;
                                    addFindingLocked(new Finding("COUNT_SHORTFALL", "succeeded>=1", "succeeded=" + succeeded, OptionalLong.empty()));
                                }
                                if (elapsedActive < durationNanos) {
                                    failed = true;
                                    addFindingLocked(new Finding("DURATION_SHORTFALL", "activeNanos>=" + durationNanos, "activeNanos=" + elapsedActive, OptionalLong.empty()));
                                }
                            }
                            case BOTH -> {
                                if (succeeded < targetCount) {
                                    failed = true;
                                    addFindingLocked(new Finding("COUNT_SHORTFALL", "succeeded>=" + targetCount, "succeeded=" + succeeded, OptionalLong.empty()));
                                }
                                if (elapsedActive < durationNanos) {
                                    failed = true;
                                    addFindingLocked(new Finding("DURATION_SHORTFALL", "activeNanos>=" + durationNanos, "activeNanos=" + elapsedActive, OptionalLong.empty()));
                                }
                            }
                        }
                    }
                    drainSamplesLocked();
                } finally {
                    stateLock.unlock();
                }
            }

            if (fatalError != null) {
                throw fatalError;
            }
            if (ioFailure != null) {
                throw ioFailure;
            }
            if (failed) {
                throw new AssertionError("Scenario " + resolved.key() + " failed during verifyEach");
            }
        }

        /**
         * Executes a validated replay timeline in original index and offset order.
         *
         * @param steps validated replay steps
         * @param check user callback
         */
        private void runReplay(List<ReplayReader.VerifiedStep> steps, Check check) {
            if (!acquireLease()) {
                throw new AssertionError("ADMISSION_TIMEOUT acquiring permits/resources for replay " + resolved.key());
            }

            long t0 = clock.monotonicNanos();
            long opTimeoutNanos = Validation.toNanosChecked(settings.opTimeout(), "opTimeout");
            int maxParallel = settings.parallelism();
            int cursor = 0;
            Error fatalError = null;

            try {
                while (true) {
                    long now = clock.monotonicNanos();
                    fatalError = processExpiriesAndCompletions(now, t0, Mode.COUNT, 0L, null);
                    if (fatalError != null) {
                        break;
                    }
                    if (now >= totalDeadlineNanos) {
                        stateLock.lock();
                        try {
                            timedOutRun = true;
                            failed = true;
                            stopAdmitting = true;
                            addFindingLocked(new Finding("TIMEOUT", "within deadline", "deadline_exceeded", OptionalLong.empty()));
                        } finally {
                            stateLock.unlock();
                        }
                        break;
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        stateLock.lock();
                        try {
                            cancelledRun = true;
                            stopAdmitting = true;
                            addFindingLocked(new Finding("CANCELLED", "completed", "interrupted", OptionalLong.empty()));
                        } finally {
                            stateLock.unlock();
                        }
                        break;
                    }

                    boolean stopped;
                    boolean pending;
                    int curOutstanding;
                    long observedVersion;
                    stateLock.lock();
                    try {
                        stopped = stopAdmitting || failed || cancelledRun || closed.get();
                        pending = reservation != null;
                        curOutstanding = activeWorkersInFlight;
                        observedVersion = stateVersion;
                    } finally {
                        stateLock.unlock();
                    }
                    if (stopped) {
                        break;
                    }
                    if (pending) {
                        waitUntilOrChange(earliestExpiry(totalDeadlineNanos), observedVersion);
                        continue;
                    }

                    if (cursor >= steps.size()) {
                        if (curOutstanding == 0) {
                            break;
                        }
                        waitUntilOrChange(earliestExpiry(totalDeadlineNanos), observedVersion);
                        continue;
                    }

                    ReplayReader.VerifiedStep step = steps.get(cursor);
                    long dueAbs = t0 + step.offsetNanos();
                    if (now < dueAbs) {
                        waitUntilOrChange(Math.min(dueAbs, earliestExpiry(totalDeadlineNanos)), observedVersion);
                        continue;
                    }
                    if (curOutstanding >= maxParallel) {
                        waitUntilOrChange(earliestExpiry(totalDeadlineNanos), observedVersion);
                        continue;
                    }

                    cursor++;
                    Replay r = step.replay();
                    submitOperation(r.index(), Optional.of(r.fixtureRef()), check, opTimeoutNanos,
                            t0, -1L, null, Long.MAX_VALUE);
                }

                Error drainFatal = drainInFlight(t0, Mode.COUNT, 0L, null);
                if (fatalError == null) {
                    fatalError = drainFatal;
                }
            } finally {
                long elapsedActive = Math.max(0L, clock.monotonicNanos() - t0);
                stateLock.lock();
                try {
                    activeNanos = elapsedActive;
                    if (!cancelledRun && succeeded < steps.size()) {
                        failed = true;
                        addFindingLocked(new Finding(
                                "COUNT_SHORTFALL", "replayed=" + steps.size(), "succeeded=" + succeeded, OptionalLong.empty()));
                    }
                    drainSamplesLocked();
                } finally {
                    stateLock.unlock();
                }
            }

            if (fatalError != null) {
                throw fatalError;
            }
            if (ioFailure != null) {
                throw ioFailure;
            }
            if (failed) {
                throw new AssertionError("Scenario " + resolved.key() + " failed during replay");
            }
        }

        /**
         * Acquires worker permits and exclusive resources atomically within the scenario deadline.
         *
         * @return true if admitted, false on timeout or interrupt
         */
        private boolean acquireLease() {
            try {
                PermitSet.Lease lease = permits.acquire(
                        settings.parallelism(), settings.resources(), totalDeadlineNanos, clock);
                if (lease == null) {
                    stateLock.lock();
                    try {
                        failed = true;
                        timedOutRun = true;
                        stopAdmitting = true;
                        addFindingLocked(new Finding("ADMISSION_TIMEOUT", "permits acquired", "timeout", OptionalLong.empty()));
                    } finally {
                        stateLock.unlock();
                    }
                    return false;
                }
                activeLease = lease;
                return true;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                stateLock.lock();
                try {
                    cancelledRun = true;
                    stopAdmitting = true;
                    addFindingLocked(new Finding("CANCELLED", "permits acquired", "interrupted", OptionalLong.empty()));
                } finally {
                    stateLock.unlock();
                }
                return false;
            }
        }

        /**
         * Reserves the next worker. The coordinator waits for admission before offering another
         * index, while already admitted callbacks continue in parallel.
         *
         * @param index provisional generated index or verified replay index
         * @param fixture verified fixture for replay, otherwise empty
         * @param check user callback
         * @param timeout operation timeout measured from actual start in nanoseconds
         * @param t0 monotonic scenario start
         * @param slot reserved slot, or -1 for unpaced execution
         * @param buckets pacing tracker, or null for unpaced execution
         * @param cutoff exclusive monotonic end of demand for this reservation
         */
        private void submitOperation(long index, Optional<String> fixture, Check check, long timeout,
                long t0, long slot, BucketClock buckets, long cutoff) {
            long seed = CanonicalDigest.operationSeed(resolved.key(), settings.seed(), index);
            InFlightOp tracked = new InFlightOp(index);
            stateLock.lock();
            try {
                reservation = tracked;
                tracked.future = workers.submit(() -> {
                    Operation op = admit(tracked, seed, fixture, timeout, t0, slot, buckets, cutoff);
                    if (op != null) {
                        execute(tracked, op, check);
                    }
                });
            } finally {
                stateLock.unlock();
            }
        }

        /**
         * Checks the actual worker start under the coordinator lock. An expired slot is due but
         * consumes no operation index and produces no callback or trace pair.
         *
         * @param tracked pending reservation
         * @param seed deterministic seed for its provisional index
         * @param fixture optional verified replay fixture
         * @param timeout timeout from admission in nanoseconds
         * @param t0 monotonic scenario start
         * @param slot reserved pacing slot or -1
         * @param buckets pacing tracker or null
         * @param cutoff exclusive monotonic end of launch demand
         * @return admitted operation or null if the reservation was withdrawn or expired
         */
        private Operation admit(InFlightOp tracked, long seed, Optional<String> fixture, long timeout,
                long t0, long slot, BucketClock buckets, long cutoff) {
            stateLock.lock();
            try {
                if (reservation != tracked || stopAdmitting || closed.get()) {
                    return null;
                }
                long now = clock.monotonicNanos();
                if (now >= totalDeadlineNanos) {
                    return null;
                }
                for (InFlightOp other : inFlight) {
                    TerminalResult result = other.result();
                    if (result == null ? now >= other.deadlineNanos : result.outcome != OpOutcome.SUCCEEDED) {
                        return null;
                    }
                }
                long elapsed = Math.max(0L, now - t0);
                if (now >= cutoff || (buckets != null && buckets.firstNonExpiredSlot(slot, elapsed) != slot)) {
                    if (buckets != null) {
                        buckets.recordSkippedRange(slot, slot + 1L);
                        scheduled++;
                        skipped++;
                    }
                    return null;
                }
                tracked.deadlineNanos = Math.min(now + timeout, totalDeadlineNanos);
                Instant deadline = clock.utcNow().plusNanos(tracked.deadlineNanos - now);
                Operation op = new Operation(tracked.index, seed, deadline, fixture);
                if (buckets != null) {
                    buckets.recordStart(slot, elapsed);
                }
                scheduled++;
                started++;
                activeWorkersInFlight++;
                inFlight.add(tracked);
                writeTraceQuiet(op.index(), "START", "status", 0L, "code");
                return op;
            } finally {
                reservation = null;
                stateVersion++;
                stateChanged.signalAll();
                stateLock.unlock();
            }
        }

        /**
         * Runs user code outside the coordinator lock and publishes its terminal status and exit
         * together before waking the coordinator.
         *
         * @param tracked admitted operation
         * @param op immutable callback input
         * @param check user callback
         */
        private void execute(InFlightOp tracked, Operation op, Check check) {
            CURRENT_OP_INDEX.set(op.index());
            OpOutcome outcome = OpOutcome.SUCCEEDED;
            String code = null;
            Error fatal = null;
            try {
                check.run(op);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                outcome = OpOutcome.CANCELLED;
                code = "CANCELLED";
            } catch (Exception | AssertionError ex) {
                outcome = OpOutcome.FAILED;
                code = "ASSERTION";
            } catch (Error ex) {
                outcome = OpOutcome.FAILED;
                code = "FATAL_ERROR";
                fatal = ex;
            } finally {
                long done = clock.monotonicNanos();
                CURRENT_OP_INDEX.remove();
                stateLock.lock();
                try {
                    if (done >= tracked.deadlineNanos && fatal == null) {
                        outcome = OpOutcome.TIMED_OUT;
                        code = "TIMEOUT";
                    }
                    tracked.complete(outcome, done, code, fatal);
                    tracked.workerExited.set(true);
                    stateVersion++;
                    stateChanged.signalAll();
                } finally {
                    stateLock.unlock();
                }
            }
        }

        /**
         * Processes expired operations (equality expires) first, then terminal callback outcomes,
         * then drains buffered metric samples into {@code trace.jsonl}.
         *
         * @param now current monotonic timestamp
         * @param t0 active execution start monotonic timestamp
         * @param mode scenario mode
         * @param durationNanos configured duration in nanoseconds (if applicable)
         * @param bucketClock optional pacing bucket tracker
         * @return first fatal VM error observed, or null
         */
        private Error processExpiriesAndCompletions(
                long now, long t0, Mode mode, long durationNanos, BucketClock bucketClock) {
            Error fatal = null;
            stateLock.lock();
            try {
                for (int i = inFlight.size() - 1; i >= 0; i--) {
                    InFlightOp op = inFlight.get(i);
                    // Equality expires: check timeout before accepting late success.
                    if (!op.isTerminal() && now >= op.deadlineNanos) {
                        if (op.complete(OpOutcome.TIMED_OUT, now, "TIMEOUT", null)) {
                            if (op.future != null) {
                                op.future.cancel(true);
                            }
                        }
                    }
                    TerminalResult result = op.result();
                    if (result != null && !op.accounted) {
                        op.accounted = true;
                        activeWorkersInFlight--;
                        switch (result.outcome) {
                            case SUCCEEDED -> {
                                succeeded++;
                                writeTraceQuiet(op.index, "END", "status", 0L, "code");
                                if (bucketClock != null) {
                                    long compElapsed = Math.max(0L, result.terminalNanos - t0);
                                    boolean credit = (mode != Mode.DURATION) || (compElapsed < durationNanos);
                                    if (credit) {
                                        bucketClock.recordCreditedCompletion(compElapsed);
                                    }
                                }
                            }
                            case FAILED, TIMED_OUT -> {
                                failedOps++;
                                failed = true;
                                stopAdmitting = true;
                                if (result.outcome == OpOutcome.TIMED_OUT) {
                                    timedOutRun = true;
                                }
                                writeTraceQuiet(op.index, "END", "status", 1L, "code");
                                addFindingLocked(new Finding(
                                        result.failureCode != null ? result.failureCode : "ASSERTION",
                                        "pass",
                                        result.outcome == OpOutcome.TIMED_OUT ? "timeout" : "failed",
                                        OptionalLong.of(op.index)));
                                if (result.fatalError != null && fatal == null) {
                                    fatal = result.fatalError;
                                }
                            }
                            case CANCELLED -> {
                                cancelledOps++;
                                cancelledRun = true;
                                stopAdmitting = true;
                                writeTraceQuiet(op.index, "END", "status", 2L, "code");
                            }
                            case RUNNING -> {
                                // Unreachable: TerminalResult never holds RUNNING.
                            }
                        }
                        if (op.workerExited.get()) {
                            inFlight.remove(i);
                        }
                    } else if (op.accounted && op.workerExited.get()) {
                        inFlight.remove(i);
                    }
                }
                drainSamplesLocked();
            } finally {
                stateLock.unlock();
            }
            return fatal;
        }

        /**
         * Drains remaining in-flight operations within the lesser of the remaining deadline and the
         * 5-second cancellation grace window on failure/cancellation.
         *
         * @param t0 active execution start monotonic timestamp
         * @param mode scenario mode
         * @param durationNanos configured duration in nanoseconds
         * @param bucketClock optional bucket tracker
         * @return first fatal VM error observed, or null
         */
        private Error drainInFlight(long t0, Mode mode, long durationNanos, BucketClock bucketClock) {
            Error fatal = null;
            boolean cancelling;
            stateLock.lock();
            try {
                cancelling = failed || cancelledRun || timedOutRun || closed.get();
                if (cancelling) {
                    if (reservation != null) {
                        reservation.future.cancel(false);
                        reservation = null;
                    }
                    for (InFlightOp op : inFlight) {
                        if (!op.isTerminal() && op.future != null) {
                            op.future.cancel(true);
                        }
                    }
                }
            } finally {
                stateLock.unlock();
            }

            long now = clock.monotonicNanos();
            long drainDeadline = cancelling
                    ? Math.min(totalDeadlineNanos, now + CANCEL_GRACE_NANOS)
                    : totalDeadlineNanos;

            while (true) {
                now = clock.monotonicNanos();
                Error e = processExpiriesAndCompletions(now, t0, mode, durationNanos, bucketClock);
                if (fatal == null) {
                    fatal = e;
                }
                int remainingActive;
                int stillRunningWorkers;
                long observedVersion;
                stateLock.lock();
                try {
                    remainingActive = activeWorkersInFlight;
                    stillRunningWorkers = countStillRunningLocked();
                    observedVersion = stateVersion;
                } finally {
                    stateLock.unlock();
                }
                if (remainingActive == 0 && stillRunningWorkers == 0) {
                    break;
                }
                if (now >= drainDeadline) {
                    // Force terminal cancellation/timeout on any remaining unaccounted operations.
                    stateLock.lock();
                    try {
                        for (InFlightOp op : inFlight) {
                            if (!op.isTerminal()) {
                                OpOutcome forced = (timedOutRun || now >= op.deadlineNanos || now >= totalDeadlineNanos)
                                        ? OpOutcome.TIMED_OUT
                                        : OpOutcome.CANCELLED;
                                op.complete(forced, now, forced == OpOutcome.TIMED_OUT ? "TIMEOUT" : "CANCELLED", null);
                                if (op.future != null) {
                                    op.future.cancel(true);
                                }
                            }
                        }
                    } finally {
                        stateLock.unlock();
                    }
                    Error last = processExpiriesAndCompletions(now, t0, mode, durationNanos, bucketClock);
                    if (fatal == null) {
                        fatal = last;
                    }
                    break;
                }
                long wakeAt = Math.min(drainDeadline, earliestExpiry(drainDeadline));
                waitUntilOrChange(wakeAt, observedVersion);
            }
            return fatal;
        }

        /**
         * Returns the earliest monotonic deadline among active in-flight operations, capped by
         * {@code ceiling}.
         *
         * @param ceiling upper bound timestamp
         * @return earliest monotonic wakeup timestamp
         */
        private long earliestExpiry(long ceiling) {
            long min = ceiling;
            stateLock.lock();
            try {
                for (InFlightOp op : inFlight) {
                    if (!op.isTerminal() && op.deadlineNanos < min) {
                        min = op.deadlineNanos;
                    }
                }
            } finally {
                stateLock.unlock();
            }
            return min;
        }

        /**
         * Suspends the coordinator loop until {@code wakeAtNanos} or a state version change.
         *
         * @param wakeAtNanos target monotonic timestamp
         * @param expectedVersion last observed state version
         */
        private void waitUntilOrChange(long wakeAtNanos, long expectedVersion) {
            stateLock.lock();
            try {
                // A completion between the previous drain and the version snapshot is already
                // part of expectedVersion. Consume it instead of waiting for a second signal.
                for (InFlightOp op : inFlight) {
                    if (!op.accounted && op.isTerminal()) {
                        return;
                    }
                }
                if (stateVersion == expectedVersion && clock.monotonicNanos() < wakeAtNanos) {
                    clock.awaitUntil(stateChanged, wakeAtNanos);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                cancelledRun = true;
                stopAdmitting = true;
            } finally {
                stateLock.unlock();
            }
        }

        /**
         * Counts workers whose runnable has not yet returned from user code.
         *
         * @return count of still-running worker tasks
         */
        private int countStillRunning() {
            stateLock.lock();
            try {
                return countStillRunningLocked();
            } finally {
                stateLock.unlock();
            }
        }

        /**
         * Counts still-running workers while holding {@link #stateLock}.
         *
         * @return count of still-running worker tasks
         */
        private int countStillRunningLocked() {
            int count = reservation == null ? 0 : 1;
            for (InFlightOp op : inFlight) {
                if (!op.workerExited.get()) {
                    count++;
                }
            }
            return count;
        }

        /**
         * Drains queued metric samples into {@code trace.jsonl} while holding {@link #stateLock}.
         */
        private void drainSamplesLocked() {
            TraceSample sample;
            while ((sample = sampleQueue.poll()) != null) {
                writeTraceQuiet(sample.index, "SAMPLE", sample.metric, sample.value, sample.unit);
            }
        }

        /**
         * Appends one JSONL trace event, recording any I/O failure permanently.
         *
         * @param index logical operation index or -1
         * @param kind START, SAMPLE, or END
         * @param metric metric name
         * @param value integral value
         * @param unit unit token
         */
        private void writeTraceQuiet(long index, String kind, String metric, long value, String unit) {
            try {
                trace.writeEvent(index, kind, metric, value, unit);
            } catch (IOException ex) {
                recordIoFailure(new UncheckedIOException("Trace write failed", ex));
            }
        }

        /**
         * Records a finding up to the REL-1.2 per-evidence cap of 100 entries while holding
         * {@link #stateLock}.
         *
         * @param finding discrepancy finding
         */
        private void addFindingLocked(Finding finding) {
            if (findings.size() < Validation.MAX_EVIDENCE_FINDINGS) {
                findings.add(finding);
            }
        }

        /**
         * Permanently records a failure finding and stops further admissions.
         *
         * @param code discrepancy code
         * @param expected expected fact
         * @param actual actual fact
         * @param index optional operation index
         */
        private void recordFailureFinding(String code, String expected, String actual, OptionalLong index) {
            stateLock.lock();
            try {
                failed = true;
                stopAdmitting = true;
                addFindingLocked(new Finding(code, expected, actual, index));
                stateChanged.signalAll();
            } finally {
                stateLock.unlock();
            }
        }

        /**
         * Permanently records an I/O failure and stops further admissions.
         *
         * @param ex unchecked I/O failure
         */
        private void recordIoFailure(UncheckedIOException ex) {
            stateLock.lock();
            try {
                failed = true;
                stopAdmitting = true;
                if (ioFailure == null) {
                    ioFailure = ex;
                }
                addFindingLocked(new Finding("IO_ERROR", "durable io", "io_failed", OptionalLong.empty()));
                stateChanged.signalAll();
            } finally {
                stateLock.unlock();
            }
        }
    }

    /** Terminal state enum for one admitted operation. */
    private enum OpOutcome {
        /** Operation still executing. */
        RUNNING,
        /** Operation returned normally prior to deadline. */
        SUCCEEDED,
        /** Operation threw Exception or AssertionError. */
        FAILED,
        /** Operation exceeded its operation or total deadline. */
        TIMED_OUT,
        /** Operation was cancelled before completion. */
        CANCELLED
    }

    /** Immutable winning terminal outcome published atomically via {@link AtomicReference}. */
    private record TerminalResult(OpOutcome outcome, long terminalNanos, String failureCode, Error fatalError) {}

    /** Atomic single-transition tracker for one in-flight operation. */
    private static final class InFlightOp {
        final long index;
        long deadlineNanos;
        final AtomicReference<TerminalResult> terminalResult = new AtomicReference<>();
        final AtomicBoolean workerExited = new AtomicBoolean(false);
        volatile Future<?> future;
        boolean accounted;

        /**
         * Creates an in-flight tracker for operation {@code index}.
         *
         * @param index logical operation index
         */
        InFlightOp(long index) {
            this.index = index;
        }

        /**
         * Attempts the single winning atomic transition to a terminal state with full JMM safe
         * publication of all outcome fields.
         *
         * @param nextOutcome terminal outcome
         * @param timestampNanos monotonic transition timestamp
         * @param code optional failure code
         * @param fatal optional fatal VM error
         * @return true if this call won the terminal transition
         */
        boolean complete(OpOutcome nextOutcome, long timestampNanos, String code, Error fatal) {
            return terminalResult.compareAndSet(null, new TerminalResult(nextOutcome, timestampNanos, code, fatal));
        }

        /**
         * Returns the published terminal result, or {@code null} if still running.
         *
         * @return winning terminal result or null
         */
        TerminalResult result() {
            return terminalResult.get();
        }

        /**
         * Returns true once this operation has transitioned to a terminal outcome.
         *
         * @return true if terminal
         */
        boolean isTerminal() {
            return terminalResult.get() != null;
        }
    }

    /** Immutable queued metric observation entry. */
    private record TraceSample(long index, String metric, long value, String unit) {}

    /** Thread-safe streaming JSONL trace writer computing incremental SHA-256 over emitted UTF-8 bytes. */
    private static final class TraceWriter {
        private final MessageDigest digest;
        private final OutputStream out;
        private final AtomicLong seq = new AtomicLong(0L);
        private final StringBuilder lineBuf = new StringBuilder(256);
        private boolean closed;

        /**
         * Creates a new exclusive {@code trace.jsonl} writer at {@code path}.
         *
         * @param path destination trace file path
         * @throws IOException if file creation fails
         */
        TraceWriter(Path path) throws IOException {
            this.digest = CanonicalDigest.newSha256();
            OutputStream raw = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            this.out = new BufferedOutputStream(new DigestOutputStream(raw, digest), 64 * 1024);
        }

        /**
         * Writes one canonical JSONL trace line synchronized on this writer.
         *
         * @param index logical operation index or -1
         * @param kind START, SAMPLE, or END
         * @param metric metric identifier
         * @param value signed integral value
         * @param unit unit token
         * @throws IOException if writing fails
         */
        synchronized void writeEvent(long index, String kind, String metric, long value, String unit)
                throws IOException {
            if (closed) {
                return;
            }
            long s = seq.incrementAndGet();
            lineBuf.setLength(0);
            lineBuf.append("{\"seq\":").append(s);
            lineBuf.append(",\"index\":").append(index);
            lineBuf.append(",\"kind\":");
            CanonicalDigest.appendJsonString(lineBuf, kind);
            lineBuf.append(",\"metric\":");
            CanonicalDigest.appendJsonString(lineBuf, metric);
            lineBuf.append(",\"value\":").append(value);
            lineBuf.append(",\"unit\":");
            CanonicalDigest.appendJsonString(lineBuf, unit);
            lineBuf.append("}\n");
            out.write(lineBuf.toString().getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Flushes and closes the trace stream and returns the lowercase SHA-256 of all emitted bytes.
         *
         * @return lowercase 64-hex SHA-256 digest of {@code trace.jsonl}
         * @throws IOException if flushing or closing fails
         */
        synchronized String closeAndDigest() throws IOException {
            if (!closed) {
                closed = true;
                out.flush();
                out.close();
            }
            return LOWER_HEX.formatHex(digest.digest());
        }
    }
}
