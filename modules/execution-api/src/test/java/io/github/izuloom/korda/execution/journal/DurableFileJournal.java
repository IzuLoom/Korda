package io.github.izuloom.korda.execution.journal;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.ApprovalPort;
import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.EventPage;
import io.github.izuloom.korda.execution.EvidenceStore;
import io.github.izuloom.korda.execution.ExecutionDigests;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.JournalPage;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.OutputChunk;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.PlanDecision;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.ReceiptAttempt;
import io.github.izuloom.korda.execution.Recorded;
import io.github.izuloom.korda.execution.Reservation;
import io.github.izuloom.korda.execution.ResourceObserver;
import io.github.izuloom.korda.execution.ResourceSample;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.internal.Errors;
import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.internal.SampleAccumulator;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.TargetRef;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Real disk-backed durable test adapter implementing {@link ExecutionJournal},
 * {@link AdmissionPolicy}, {@link ApprovalPort}, {@link EvidenceStore}, and
 * {@link ResourceObserver} with atomic file fsync+rename commits, owner-epoch fencing, HMAC-signed
 * keyset pagination tokens, scoped cursor hashing/revocation/pruning, clonable SHA-256 spool
 * checkpoints, and immutable revision-1 receipt history.
 */
public final class DurableFileJournal
        implements ExecutionJournal, AdmissionPolicy, ApprovalPort, EvidenceStore, ResourceObserver {
    private static final byte LANE_PENDING = 1;
    private static final byte LANE_OUTBOX = 2;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final Path stateFile;
    private final TargetRef partitionTarget;
    private final Clock utc;
    private final int queueLimit;
    private final byte[] macKey;
    private final String policyDigest;
    private final String evidenceDigest;

    private final Map<String, PlanRecord> plans = new LinkedHashMap<>();
    private final Map<String, ApprovedPlan> approvalsByPlan = new LinkedHashMap<>();
    private final Set<String> consumedGrants = new HashSet<>();
    private final Map<String, ExecutionId> scopedKeyToId = new LinkedHashMap<>();
    private final Map<ExecutionId, JobRecord> jobs = new LinkedHashMap<>();
    private final Map<ExecutionId, List<ExecutionEvent>> eventsByJob = new LinkedHashMap<>();
    private final Map<ExecutionId, Long> prunedBeforeSeq = new HashMap<>();
    private final Map<ExecutionId, Long> retentionEpoch = new HashMap<>();
    private final Map<String, CursorRecord> cursorsByHash = new LinkedHashMap<>();
    private final Map<String, OutboxRecord> outbox = new LinkedHashMap<>();
    private final Map<ExecutionId, ExecutionReceipt> rev1Receipts = new LinkedHashMap<>();
    private final Map<ExecutionId, Set<String>> revokedSubjects = new HashMap<>();
    private final Set<String> globallyRevokedSubjects = new HashSet<>();
    private final Map<String, SpoolState> spools = new LinkedHashMap<>();
    private final Map<ExecutionId, ResourceTracking> resourceState = new LinkedHashMap<>();
    private final AtomicInteger grantChargeCount = new AtomicInteger();

    private long pendingOrdClock;
    private long outboxOrdClock;
    private volatile String activePolicyDigest;
    private volatile String activeEvidenceDigest;
    private volatile boolean authorityOutage;
    private volatile boolean journalOutage;
    private volatile boolean spoolFailure;
    private volatile Function<RuntimeRow, CallContext> reauthHook;

    /**
     * Opens or reloads a durable file-backed journal in {@code storeDir} bound to
     * {@code partitionTarget}.
     *
     * @param storeDir private test directory holding the durable state snapshot
     * @param partitionTarget concrete target tuple owning this journal partition
     * @param utc UTC wall clock
     * @param queueLimit maximum queued executions allowed by {@link #reserve}
     * @param policyDigest initial admission policy digest
     * @param evidenceDigest initial planning evidence digest
     * @throws IOException if directory creation or reload fails
     */
    public DurableFileJournal(
            Path storeDir,
            TargetRef partitionTarget,
            Clock utc,
            int queueLimit,
            String policyDigest,
            String evidenceDigest) throws IOException {
        Files.createDirectories(storeDir);
        this.stateFile = storeDir.resolve("journal.state.bin");
        this.partitionTarget = Objects.requireNonNull(partitionTarget, "partitionTarget");
        this.utc = Objects.requireNonNull(utc, "utc");
        this.queueLimit = queueLimit;
        this.policyDigest = Validation.requireHex64(policyDigest, "policyDigest");
        this.evidenceDigest = Validation.requireHex64(evidenceDigest, "evidenceDigest");
        this.activePolicyDigest = this.policyDigest;
        this.activeEvidenceDigest = this.evidenceDigest;
        Path keyFile = storeDir.resolve("partition.key");
        if (Files.exists(keyFile)) {
            this.macKey = Files.readAllBytes(keyFile);
        } else {
            byte[] k = new byte[32];
            RANDOM.nextBytes(k);
            this.macKey = k;
            writeAtomic(keyFile, k);
        }
        if (Files.exists(stateFile)) {
            reloadFromDisk();
        }
    }

    /** Returns total number of single-use approval grants consumed across restarts. */
    public int grantChargeCount() {
        return grantChargeCount.get();
    }

    /** Simulates a policy digest change for negative admission and XA-R tests. */
    public void setActivePolicyDigest(String digest) {
        this.activePolicyDigest = Validation.requireHex64(digest, "digest");
    }

    /** Simulates an evidence digest change for negative XA-B tests. */
    public void setActiveEvidenceDigest(String digest) {
        this.activeEvidenceDigest = Validation.requireHex64(digest, "digest");
    }

    /** Toggles simulated transient authority outage ({@code UNAVAILABLE}). */
    public void setAuthorityOutage(boolean outage) {
        this.authorityOutage = outage;
    }

    /** Toggles simulated durable journal outage ({@code UNAVAILABLE}). */
    public void setJournalOutage(boolean outage) {
        this.journalOutage = outage;
    }

    /** Toggles simulated output spool write failure. */
    public void setSpoolFailure(boolean fail) {
        this.spoolFailure = fail;
    }

    /** Installs an optional override hook for {@link #reauthorizeQueued(RuntimeRow)}. */
    public void setReauthHook(Function<RuntimeRow, CallContext> hook) {
        this.reauthHook = hook;
    }

    /** Revokes a subject across this entire partition. */
    public synchronized void revokeSubject(String subject) {
        globallyRevokedSubjects.add(subject);
        persistToDisk();
    }

    /** Revokes a subject for one execution. */
    public synchronized void revokeSubject(ExecutionId id, String subject) {
        revokedSubjects.computeIfAbsent(id, unused -> new HashSet<>()).add(subject);
        persistToDisk();
    }

    /** Revokes a previously issued plan before submission. */
    public synchronized void revokePlan(String planId) {
        PlanRecord rec = plans.get(planId);
        if (rec != null) {
            rec.revoked = true;
            persistToDisk();
        }
    }

    /** Prunes retained events with {@code seq <= throughSeq} and advances retention epoch. */
    public synchronized void pruneEventsThrough(ExecutionId id, long throughSeq) {
        prunedBeforeSeq.put(id, Math.max(prunedBeforeSeq.getOrDefault(id, 0L), throughSeq));
        retentionEpoch.put(id, retentionEpoch.getOrDefault(id, 1L) + 1L);
        List<ExecutionEvent> log = eventsByJob.get(id);
        if (log != null) {
            log.removeIf(e -> e.seq() <= throughSeq);
        }
        persistToDisk();
    }

    /** Deletes the stored revision-1 receipt body to exercise XA-S {@code INTEGRITY_FAILURE}. */
    public synchronized void corruptRemoveInitialReceipt(ExecutionId id) {
        rev1Receipts.remove(id);
        persistToDisk();
    }

    /** Registers a deterministic cursor token bound to exact bytes for XA-N ordering tests. */
    public synchronized Cursor registerDeterministicCursor(
            ExecutionId id, long seq, CallContext ctx, byte[] rawTokenBytes, Instant expiresAt) {
        String token = B64_ENC.encodeToString(rawTokenBytes);
        String tokenHash = ExecutionCodec.sha256Hex(rawTokenBytes);
        long epoch = retentionEpoch.getOrDefault(id, 1L);
        cursorsByHash.put(
                tokenHash,
                new CursorRecord(id, ctx.subject(), scopeDigest(ctx.scopes()), seq, epoch, expiresAt, false));
        persistToDisk();
        return new Cursor(token);
    }

    /** Revokes a specific cursor token by value. */
    public synchronized void revokeCursor(Cursor cursor) {
        byte[] raw = B64_DEC.decode(cursor.value());
        CursorRecord rec = cursorsByHash.get(ExecutionCodec.sha256Hex(raw));
        if (rec != null) {
            rec.revoked = true;
            persistToDisk();
        }
    }

    /** Deletes a job entry by ID to exercise continuation resilience across deletions (XA-M). */
    public synchronized void deleteJob(ExecutionId id) {
        jobs.remove(id);
        persistToDisk();
    }

    /** Returns current (revision, eventCount, outboxCount) triple for crash-cut verification. */
    public synchronized long[] countsFor(ExecutionId id) {
        JobRecord jr = jobs.get(id);
        long rev = jr == null ? 0L : jr.row.snapshot().revision();
        long evCount = eventsByJob.getOrDefault(id, List.of()).size();
        long outCount = outbox.values().stream()
                .filter(o -> o.receipt.executionId().equals(id) && !o.acknowledged)
                .count();
        return new long[] {rev, evCount, outCount};
    }

    /** Forces a direct receipt insertion into the outbox for XA-M 257-stream pagination tests. */
    public synchronized void seedOutboxReceipt(ExecutionReceipt receipt, Instant commitTime) {
        long ord = ++outboxOrdClock;
        String key = outboxKey(receipt.receiptId(), receipt.revision());
        outbox.put(key, new OutboxRecord(ord, receipt, 0L, commitTime, false));
        if (receipt.revision() == 1L) {
            rev1Receipts.putIfAbsent(receipt.executionId(), receipt);
        }
        persistToDisk();
    }

    /** Directly seeds a job row for crash/recovery pagination tests. */
    public synchronized void seedJob(RuntimeRow row, String subject) {
        long ord = ++pendingOrdClock;
        jobs.put(row.snapshot().id(), new JobRecord(ord, row, subject));
        eventsByJob.computeIfAbsent(row.snapshot().id(), unused -> new ArrayList<>());
        persistToDisk();
    }

    /** Seeds a raw event directly onto a job's log for XA-F / XA-N flow replay tests. */
    public synchronized void appendRawEvent(ExecutionId id, ExecutionEvent event) {
        eventsByJob.computeIfAbsent(id, unused -> new ArrayList<>()).add(event);
        if (event.detail() instanceof Recorded rec) {
            rev1Receipts.putIfAbsent(id, rec.receipt());
        }
        persistToDisk();
    }

    /** Returns all retained events for {@code id}. */
    public synchronized List<ExecutionEvent> rawEvents(ExecutionId id) {
        return List.copyOf(eventsByJob.getOrDefault(id, List.of()));
    }

    /** Returns the persisted outbox record for {@code (receiptId, revision)}. */
    public synchronized Optional<ReceiptAttempt> outboxEntry(String receiptId, long revision) {
        OutboxRecord rec = outbox.get(outboxKey(receiptId, revision));
        if (rec == null || rec.acknowledged) {
            return Optional.empty();
        }
        return Optional.of(new ReceiptAttempt(rec.receipt, rec.attempts, rec.dueAt));
    }

    /** Evaluates and durably persists a plan decision or denial. */
    @Override
    public synchronized PlanDecision evaluate(ExecutionSpec spec, CallContext ctx) {
        checkJournalAvailable(ctx.traceId());
        if (isRevoked(null, ctx.subject()) || !ctx.scopes().contains("exec:plan")) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        if (!spec.workspace().target().equals(partitionTarget)) {
            throw Errors.of("STALE_WORKSPACE", ctx.traceId());
        }
        Instant now = currentUtc();
        if (now.isAfter(ctx.deadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", ctx.traceId());
        }
        String planId = "pl-" + spec.executionId().value() + "-" + (plans.size() + 1);
        Instant expires = now.plusSeconds(120);
        if (ctx.deadline().isBefore(expires)) {
            expires = ctx.deadline();
        }
        PlanRecord record = new PlanRecord(
                planId,
                spec,
                ExecutionDigests.spec(spec),
                ctx.subject(),
                new HashSet<>(ctx.scopes()),
                ctx.idempotencyKey(),
                activePolicyDigest,
                activeEvidenceDigest,
                expires,
                false);
        plans.put(planId, record);
        persistToDisk();
        return new PlanDecision(
                planId,
                record.specDigest,
                spec.workspace(),
                record.policyDigest,
                record.evidenceDigest,
                expires,
                Optional.empty());
    }

    /** Issues an authenticated {@link ApprovedPlan} for a stored positive plan decision. */
    @Override
    public synchronized CompletionStage<ApprovedPlan> approve(String planId, CallContext ctx) {
        try {
            checkJournalAvailable(ctx.traceId());
            PlanRecord rec = plans.get(planId);
            Instant now = currentUtc();
            if (rec == null || rec.revoked || isRevoked(null, ctx.subject()) || !rec.subject.equals(ctx.subject())) {
                return CompletableFuture.failedFuture(Errors.of("ACCESS_DENIED", ctx.traceId()));
            }
            if (!now.isBefore(rec.expiresAt)) {
                return CompletableFuture.failedFuture(Errors.of("APPROVAL_EXPIRED", ctx.traceId()));
            }
            ApprovedPlan existing = approvalsByPlan.get(planId);
            if (existing != null) {
                return CompletableFuture.completedFuture(existing);
            }
            ApprovedPlan approved = new ApprovedPlan(
                    planId,
                    rec.specDigest,
                    rec.spec.workspace(),
                    rec.policyDigest,
                    rec.evidenceDigest,
                    "grant-" + planId,
                    rec.expiresAt);
            approvalsByPlan.put(planId, approved);
            persistToDisk();
            return CompletableFuture.completedFuture(approved);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(Errors.sanitize(ex, "UNKNOWN", ctx.traceId()));
        }
    }

    /** Resolves an approved plan without consuming the grant, checking all fields and authority. */
    @Override
    public synchronized ExecutionSpec resolve(ApprovedPlan plan, CallContext ctx) {
        checkJournalAvailable(ctx.traceId());
        if (isRevoked(null, ctx.subject()) || !ctx.scopes().contains("exec:submit")) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        Instant now = currentUtc();
        if (now.isAfter(ctx.deadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", ctx.traceId());
        }
        PlanRecord rec = plans.get(plan.planId());
        ApprovedPlan issued = approvalsByPlan.get(plan.planId());
        if (rec == null || issued == null || !issued.equals(plan)) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        if (!rec.subject.equals(ctx.subject())) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        if (rec.revoked) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        if (!plan.workspace().target().equals(partitionTarget)) {
            throw Errors.of("STALE_WORKSPACE", ctx.traceId());
        }
        if (!activePolicyDigest.equals(plan.policyDigest())) {
            throw Errors.of("POLICY_CHANGED", ctx.traceId());
        }
        if (!activeEvidenceDigest.equals(plan.evidenceDigest())) {
            throw Errors.of("APPROVAL_EXPIRED", ctx.traceId());
        }
        // Existing authorized duplicate lookup is permitted even after grant consumption.
        boolean isDuplicate = jobs.containsKey(rec.spec.executionId())
                && jobs.get(rec.spec.executionId()).subject.equals(ctx.subject());
        if (!isDuplicate && !now.isBefore(plan.expiresAt())) {
            throw Errors.of("APPROVAL_EXPIRED", ctx.traceId());
        }
        return rec.spec;
    }

    /** Reauthorizes a claimed pre-intent QUEUED row without charging another grant use. */
    @Override
    public synchronized CallContext reauthorizeQueued(RuntimeRow claimed) {
        if (authorityOutage) {
            throw Errors.unavailable(Errors.INTERNAL_TRACE, Optional.of(Duration.ofSeconds(1)));
        }
        Function<RuntimeRow, CallContext> hook = reauthHook;
        if (hook != null) {
            return hook.apply(claimed);
        }
        if (claimed.snapshot().phase() != Phase.QUEUED) {
            throw Errors.of("STALE_DECISION", Errors.INTERNAL_TRACE);
        }
        PlanRecord rec = plans.get(claimed.grant().planId());
        JobRecord jr = jobs.get(claimed.snapshot().id());
        if (rec == null || jr == null || rec.revoked || isRevoked(claimed.snapshot().id(), jr.subject)) {
            throw Errors.of("ACCESS_DENIED", Errors.INTERNAL_TRACE);
        }
        if (!activePolicyDigest.equals(claimed.grant().policyDigest())) {
            throw Errors.of("POLICY_CHANGED", Errors.INTERNAL_TRACE);
        }
        Instant now = currentUtc();
        if (!now.isBefore(claimed.grant().expiresAt()) || !activeEvidenceDigest.equals(claimed.grant().evidenceDigest())) {
            throw Errors.of("APPROVAL_EXPIRED", Errors.INTERNAL_TRACE);
        }
        return new CallContext(
                jr.subject,
                Set.copyOf(rec.scopes),
                "tr-reauth",
                "rq-reauth",
                claimed.grant().expiresAt(),
                rec.replayKey);
    }

    /** Authorizes a named operation on {@code id} before any disclosure or mutation. */
    @Override
    public synchronized void require(ExecutionId id, String operation, CallContext ctx) {
        checkJournalAvailable(ctx.traceId());
        if (isRevoked(id, ctx.subject())) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        if (currentUtc().isAfter(ctx.deadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", ctx.traceId());
        }
        JobRecord jr = jobs.get(id);
        if (jr == null || !jr.subject.equals(ctx.subject())) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        switch (operation) {
            case "inspect", "attach", "events", "completion", "reconcile" -> {
                if (!ctx.scopes().contains("exec:read") && !ctx.scopes().contains("exec:submit")) {
                    throw Errors.of("ACCESS_DENIED", ctx.traceId());
                }
            }
            case "read" -> {
                if (!ctx.scopes().contains("exec:raw")) {
                    throw Errors.of("ACCESS_DENIED", ctx.traceId());
                }
            }
            case "write", "closeInput" -> {
                if (!ctx.scopes().contains("exec:write") && !ctx.scopes().contains("exec:submit")) {
                    throw Errors.of("ACCESS_DENIED", ctx.traceId());
                }
            }
            case "cancel" -> {
                if (!ctx.scopes().contains("exec:cancel") && !ctx.scopes().contains("exec:submit")) {
                    throw Errors.of("ACCESS_DENIED", ctx.traceId());
                }
            }
            default -> throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
    }

    /** Atomically enforces uniqueness, queue capacity, and single-use grant consumption. */
    @Override
    public synchronized Reservation reserve(ExecutionSpec spec, ApprovedPlan plan, CallContext ctx) {
        checkJournalAvailable(ctx.traceId());
        String specDigest = ExecutionDigests.spec(spec);
        String scopedKey = ctx.subject() + "\u0000" + ctx.idempotencyKey();

        JobRecord byId = jobs.get(spec.executionId());
        ExecutionId mappedId = scopedKeyToId.get(scopedKey);

        if (byId != null) {
            if (!byId.subject.equals(ctx.subject())) {
                throw Errors.of("ACCESS_DENIED", ctx.traceId());
            }
            String existingDigest = ExecutionDigests.spec(byId.row.spec());
            if (!existingDigest.equals(specDigest)) {
                throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
            }
            if (mappedId != null && !mappedId.equals(spec.executionId())) {
                throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
            }
            return new Reservation(byId.row.snapshot(), false);
        }

        if (mappedId != null) {
            JobRecord existing = jobs.get(mappedId);
            if (existing != null && existing.subject.equals(ctx.subject())) {
                throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
            }
        }

        // Check live grant consumption and queue capacity for brand-new reservation.
        if (consumedGrants.contains(plan.authorizationRef())) {
            throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
        }
        PlanRecord planRec = plans.get(plan.planId());
        if (planRec == null || planRec.revoked) {
            throw Errors.of("ACCESS_DENIED", ctx.traceId());
        }
        long queuedCount = jobs.values().stream()
                .filter(j -> j.row.snapshot().phase() == Phase.QUEUED)
                .count();
        if (queuedCount >= queueLimit) {
            throw Errors.busy(ctx.traceId(), Duration.ofSeconds(1));
        }

        Instant now = currentUtc();
        if (!now.isBefore(plan.expiresAt())) {
            throw Errors.of("APPROVAL_EXPIRED", ctx.traceId());
        }
        consumedGrants.add(plan.authorizationRef());
        grantChargeCount.incrementAndGet();

        long ord = ++pendingOrdClock;
        Instant jobDeadline = now.plus(spec.queueTimeout()).plus(spec.runTimeout());
        ExecutionSnapshot snap = new ExecutionSnapshot(
                spec.executionId(),
                1L,
                Phase.QUEUED,
                Observation.OBSERVED,
                Optional.empty(),
                new Cursor(""),
                Optional.empty());
        RuntimeRow row = new RuntimeRow(
                snap,
                spec,
                plan,
                "reserve-owner",
                1L,
                now.plusSeconds(30),
                now,
                Optional.empty(),
                jobDeadline,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        jobs.put(spec.executionId(), new JobRecord(ord, row, ctx.subject()));
        scopedKeyToId.put(scopedKey, spec.executionId());
        List<ExecutionEvent> evs = new ArrayList<>();
        evs.add(new ExecutionEvent(
                1,
                spec.executionId(),
                1L,
                "ev-q-" + ord,
                now,
                ctx.traceId(),
                Optional.empty(),
                new Cursor(""),
                new Changed(Phase.QUEUED)));
        eventsByJob.put(spec.executionId(), evs);
        persistToDisk();
        return new Reservation(snap, true);
    }

    /** Loads the latest committed snapshot for {@code id}. */
    @Override
    public synchronized ExecutionSnapshot load(ExecutionId id) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        JobRecord jr = jobs.get(id);
        return jr == null ? null : jr.row.snapshot();
    }

    /** Reads immutable revision-1 terminal receipt under live authorization. */
    @Override
    public synchronized Optional<ExecutionReceipt> initialReceipt(ExecutionId id, CallContext ctx) {
        require(id, "completion", ctx);
        JobRecord jr = jobs.get(id);
        if (jr == null) {
            throw Errors.of("NOT_FOUND", ctx.traceId());
        }
        if (jr.row.snapshot().phase() != Phase.RECORDED) {
            return Optional.empty();
        }
        ExecutionReceipt rev1 = rev1Receipts.get(id);
        if (rev1 == null) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
        return Optional.of(rev1);
    }

    /** Atomically commits next revision, events, and RECORDED outbox entry under CAS + epoch fence. */
    @Override
    public synchronized boolean commit(long expectedRevision, RuntimeRow next, List<ExecutionEvent> events) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        ExecutionId id = next.snapshot().id();
        JobRecord jr = jobs.get(id);
        if (jr == null) {
            return false;
        }
        RuntimeRow cur = jr.row;
        if (cur.snapshot().revision() != expectedRevision) {
            return false;
        }
        if (next.snapshot().revision() != expectedRevision + 1L) {
            return false;
        }
        if (next.epoch() != cur.epoch() || !next.owner().equals(cur.owner())) {
            return false;
        }

        // Validate contiguous sequence assignment before mutating state.
        List<ExecutionEvent> log = eventsByJob.computeIfAbsent(id, unused -> new ArrayList<>());
        long baseSeq = log.isEmpty() ? prunedBeforeSeq.getOrDefault(id, 0L) : log.get(log.size() - 1).seq();
        List<ExecutionEvent> normalizedEvents = new ArrayList<>(events.size());
        for (int i = 0; i < events.size(); i++) {
            ExecutionEvent ev = events.get(i);
            long expectedSeq = baseSeq + 1L + i;
            normalizedEvents.add(new ExecutionEvent(
                    1,
                    ev.executionId(),
                    expectedSeq,
                    ev.eventId(),
                    ev.occurredAt(),
                    ev.correlationId(),
                    ev.causationId(),
                    new Cursor(""),
                    ev.detail()));
        }

        jr.row = next;
        log.addAll(normalizedEvents);
        if (next.snapshot().phase() == Phase.RECORDED && next.snapshot().receipt().isPresent()) {
            ExecutionReceipt r = next.snapshot().receipt().get();
            if (r.revision() == 1L) {
                rev1Receipts.putIfAbsent(id, r);
            }
            String key = outboxKey(r.receiptId(), r.revision());
            if (!outbox.containsKey(key)) {
                outbox.put(key, new OutboxRecord(++outboxOrdClock, r, 0L, currentUtc(), false));
            }
        }
        persistToDisk();
        return true;
    }

    /** Returns one bounded keyset page of pending or cleanup-pending jobs up to fixed ceiling C. */
    @Override
    public synchronized JournalPage<ExecutionSnapshot> pending(Optional<String> continuation, int limit) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        Objects.requireNonNull(continuation, "continuation");
        Validation.requirePageLimit(limit, "limit");
        long ceiling;
        long afterOrd;
        if (continuation.isEmpty()) {
            ceiling = pendingOrdClock;
            afterOrd = 0L;
        } else {
            long[] decoded = verifyScanToken(continuation.get(), LANE_PENDING, pendingOrdClock);
            ceiling = decoded[0];
            afterOrd = decoded[1];
        }

        List<JobRecord> eligible = jobs.values().stream()
                .filter(j -> j.admissionOrd > afterOrd && j.admissionOrd <= ceiling)
                .filter(j -> j.row.snapshot().phase() != Phase.RECORDED
                        || j.row.snapshot().receipt()
                                .map(r -> r.cleanup() == Cleanup.CLEANUP_PENDING)
                                .orElse(false))
                .sorted(Comparator.comparingLong(j -> j.admissionOrd))
                .limit(limit + 1L)
                .toList();

        boolean hasLookahead = eligible.size() > limit;
        List<JobRecord> pageItems = hasLookahead ? eligible.subList(0, limit) : eligible;
        List<ExecutionSnapshot> values = pageItems.stream().map(j -> j.row.snapshot()).toList();
        Optional<String> next = hasLookahead
                ? Optional.of(mintScanToken(LANE_PENDING, ceiling, pageItems.get(pageItems.size() - 1).admissionOrd))
                : Optional.empty();
        return new JournalPage<>(values, next);
    }

    /** Validates floor and after cursors independently and returns up to {@code limit} contiguous events. */
    @Override
    public synchronized EventPage events(
            ExecutionId id, Cursor floor, Cursor after, int limit, CallContext ctx) {
        require(id, "events", ctx);
        Validation.requirePageLimit(limit, "limit");
        long floorSeq = resolveCursor(id, floor, ctx);
        long afterSeq = resolveCursor(id, after, ctx);
        long resolved = Math.max(floorSeq, afterSeq);

        List<ExecutionEvent> log = eventsByJob.getOrDefault(id, List.of());
        List<ExecutionEvent> selected = new ArrayList<>();
        boolean more = false;
        long recordedSeq = -1L;
        for (ExecutionEvent ev : log) {
            if (ev.detail() instanceof Recorded) {
                recordedSeq = ev.seq();
            }
            if (ev.seq() <= resolved) {
                continue;
            }
            if (selected.size() < limit) {
                if (ev.seq() != resolved + 1L + selected.size()) {
                    throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
                }
                Cursor hydrated = cursor(id, ev.seq(), ctx);
                selected.add(new ExecutionEvent(
                        ev.schemaVersion(),
                        ev.executionId(),
                        ev.seq(),
                        ev.eventId(),
                        ev.occurredAt(),
                        ev.correlationId(),
                        ev.causationId(),
                        hydrated,
                        ev.detail()));
            } else {
                more = true;
                break;
            }
        }

        Cursor next;
        long endSeq;
        if (selected.isEmpty()) {
            next = (floorSeq >= afterSeq) ? floor : after;
            endSeq = resolved;
        } else {
            ExecutionEvent last = selected.get(selected.size() - 1);
            next = last.cursor();
            endSeq = last.seq();
        }
        boolean complete = !more && recordedSeq > 0L && endSeq >= recordedSeq;
        return new EventPage(resolved, selected, next, more, complete);
    }

    /** Returns one bounded keyset page of due unacknowledged receipt stream heads. */
    @Override
    public synchronized JournalPage<ReceiptAttempt> outbox(Optional<String> continuation, int limit) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        Objects.requireNonNull(continuation, "continuation");
        Validation.requirePageLimit(limit, "limit");
        long ceiling;
        long afterOrd;
        if (continuation.isEmpty()) {
            ceiling = outboxOrdClock;
            afterOrd = 0L;
        } else {
            long[] decoded = verifyScanToken(continuation.get(), LANE_OUTBOX, outboxOrdClock);
            ceiling = decoded[0];
            afterOrd = decoded[1];
        }
        Instant now = currentUtc();

        // Compute lowest unacknowledged revision per executionId.
        Map<ExecutionId, Long> lowestUnackedRev = new HashMap<>();
        for (OutboxRecord rec : outbox.values()) {
            if (!rec.acknowledged) {
                lowestUnackedRev.merge(rec.receipt.executionId(), rec.receipt.revision(), Math::min);
            }
        }

        List<OutboxRecord> eligible = outbox.values().stream()
                .filter(o -> !o.acknowledged)
                .filter(o -> o.deliveryOrd > afterOrd && o.deliveryOrd <= ceiling)
                .filter(o -> !now.isBefore(o.dueAt))
                .filter(o -> Objects.equals(lowestUnackedRev.get(o.receipt.executionId()), o.receipt.revision()))
                .sorted(Comparator.comparingLong(o -> o.deliveryOrd))
                .limit(limit + 1L)
                .toList();

        boolean hasLookahead = eligible.size() > limit;
        List<OutboxRecord> pageItems = hasLookahead ? eligible.subList(0, limit) : eligible;
        List<ReceiptAttempt> values = pageItems.stream()
                .map(o -> new ReceiptAttempt(o.receipt, o.attempts, o.dueAt))
                .toList();
        Optional<String> next = hasLookahead
                ? Optional.of(mintScanToken(LANE_OUTBOX, ceiling, pageItems.get(pageItems.size() - 1).deliveryOrd))
                : Optional.empty();
        return new JournalPage<>(values, next);
    }

    /** Atomically increments attempts and records nextSendMs = storeNow + delay under CAS. */
    @Override
    public synchronized boolean defer(String receiptId, long revision, long expectedAttempts, Duration delay) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        Validation.requireId(receiptId, "receiptId");
        if (revision <= 0L || expectedAttempts < 0L) {
            throw new IllegalArgumentException("invalid revision or attempts");
        }
        Validation.requireDuration(delay, "delay", Validation.MIN_DEFER_MILLIS, Validation.MAX_RETRY_AFTER_MILLIS);
        OutboxRecord rec = outbox.get(outboxKey(receiptId, revision));
        if (rec == null || rec.acknowledged || rec.attempts != expectedAttempts) {
            return false;
        }
        long nextDueMs = Math.addExact(currentUtc().toEpochMilli(), delay.toMillis());
        rec.attempts = Math.addExact(expectedAttempts, 1L);
        rec.dueAt = Instant.ofEpochMilli(nextDueMs);
        persistToDisk();
        return true;
    }

    /** Idempotently records durable acknowledgement of {@code (receiptId, revision)}. */
    @Override
    public synchronized void ack(String receiptId, long revision) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        Validation.requireId(receiptId, "receiptId");
        if (revision <= 0L) {
            throw new IllegalArgumentException("revision must be positive");
        }
        OutboxRecord rec = outbox.get(outboxKey(receiptId, revision));
        if (rec == null) {
            throw Errors.of("NOT_FOUND", Errors.INTERNAL_TRACE);
        }
        rec.acknowledged = true;
        persistToDisk();
    }

    /** Loads the privileged durable runtime row for {@code id}. */
    @Override
    public synchronized RuntimeRow row(ExecutionId id) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        JobRecord jr = jobs.get(id);
        return jr == null ? null : jr.row;
    }

    /** Acquires or renews an ownership lease under CAS and store time, advancing epoch on takeover. */
    @Override
    public synchronized Optional<RuntimeRow> claim(
            ExecutionId id, long expectedRevision, String owner, Instant until) {
        checkJournalAvailable(Errors.INTERNAL_TRACE);
        JobRecord jr = jobs.get(id);
        if (jr == null) {
            return Optional.empty();
        }
        RuntimeRow cur = jr.row;
        if (cur.snapshot().revision() != expectedRevision) {
            return Optional.empty();
        }
        Instant now = currentUtc();
        boolean sameOwner = cur.owner().equals(owner);
        boolean leaseExpired = !now.isBefore(cur.leaseUntil());
        boolean initialReservationOwner = "reserve-owner".equals(cur.owner());
        if (!sameOwner && !leaseExpired && !initialReservationOwner) {
            return Optional.empty();
        }
        long nextEpoch = sameOwner ? cur.epoch() : cur.epoch() + 1L;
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
        jr.row = updated;
        persistToDisk();
        return Optional.of(updated);
    }

    /** Mints a recipient-scoped 32-byte random base64url cursor for retained {@code seq}. */
    @Override
    public synchronized Cursor cursor(ExecutionId id, long seq, CallContext ctx) {
        checkJournalAvailable(ctx.traceId());
        if (seq < 0L) {
            throw new IllegalArgumentException("seq must be nonnegative");
        }
        long pruned = prunedBeforeSeq.getOrDefault(id, 0L);
        if (seq < pruned || (seq == 0L && pruned > 0L)) {
            throw Errors.of("CURSOR_EXPIRED", ctx.traceId());
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = B64_ENC.encodeToString(raw);
        String hash = ExecutionCodec.sha256Hex(raw);
        Instant now = currentUtc();
        Instant expiry = now.plusMillis(Validation.MAX_DURATION_MILLIS);
        if (ctx.deadline().isBefore(expiry)) {
            expiry = ctx.deadline();
        }
        cursorsByHash.put(
                hash,
                new CursorRecord(
                        id,
                        ctx.subject(),
                        scopeDigest(ctx.scopes()),
                        seq,
                        retentionEpoch.getOrDefault(id, 1L),
                        expiry,
                        false));
        persistToDisk();
        return new Cursor(token);
    }

    // ---- EvidenceStore (fenced, clonable streaming SHA-256) ----

    /** Appends raw bytes at exact contiguous offset under live owner epoch fence. */
    @Override
    public synchronized void append(
            ExecutionId id, long writerEpoch, Channel channel, long offset, byte[] bytes) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(bytes, "bytes");
        if (spoolFailure) {
            throw Errors.of("OUTPUT_INCOMPLETE", Errors.INTERNAL_TRACE);
        }
        JobRecord jr = requireActiveFence(id, writerEpoch);
        SpoolState spool = spools.computeIfAbsent(
                spoolKey(id, channel),
                unused -> new SpoolState(jr.row.spec().output().bytesPerChannel()));
        if (spool.frozen) {
            throw Errors.of("CLOSED", Errors.INTERNAL_TRACE);
        }
        if (offset != spool.observedLength) {
            throw Errors.of("INTEGRITY_FAILURE", Errors.INTERNAL_TRACE);
        }
        spool.observedDigest.update(bytes);
        spool.observedLength = Math.addExact(spool.observedLength, bytes.length);
        long remainingCap = spool.cap - spool.retained.size();
        if (remainingCap > 0L) {
            int toKeep = (int) Math.min(remainingCap, bytes.length);
            spool.retained.write(bytes, 0, toKeep);
            spool.retainedDigest.update(bytes, 0, toKeep);
        }
        spool.appendCount++;
    }

    /** Reads retained prefix bytes under raw-read authority and OutputReader bounds. */
    @Override
    public synchronized OutputChunk read(
            ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx) {
        require(id, "read", ctx);
        if (offset < 0L || maxBytes < 1 || maxBytes > Validation.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("invalid read bounds");
        }
        SpoolState spool = spools.get(spoolKey(id, channel));
        if (spool == null) {
            return new OutputChunk(channel, offset, new byte[0], false, false);
        }
        byte[] retained = spool.retained.toByteArray();
        boolean truncated = (spool.observedLength > retained.length) || (spool.frozen && !spool.eof);
        if (offset > spool.observedLength) {
            throw Errors.outputGap(channel, offset, ctx.traceId());
        }
        if (offset >= retained.length && spool.observedLength > retained.length) {
            throw Errors.outputGap(channel, offset, ctx.traceId());
        }
        if (offset == retained.length) {
            return new OutputChunk(channel, offset, new byte[0], spool.frozen && spool.eof && !truncated, truncated);
        }
        int start = (int) offset;
        int end = Math.min(retained.length, start + maxBytes);
        byte[] slice = Arrays.copyOfRange(retained, start, end);
        boolean atNaturalEnd = spool.frozen && spool.eof && !truncated && end == retained.length;
        return new OutputChunk(channel, offset, slice, atNaturalEnd, truncated);
    }

    /** Idempotently freezes one channel under live epoch fence, never upgrading a failed EOF. */
    @Override
    public synchronized ChannelEnd freeze(ExecutionId id, long writerEpoch, Channel channel, boolean eof) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(channel, "channel");
        JobRecord jr = requireActiveFence(id, writerEpoch);
        SpoolState spool = spools.computeIfAbsent(
                spoolKey(id, channel),
                unused -> new SpoolState(jr.row.spec().output().bytesPerChannel()));
        if (spool.frozen) {
            return spool.sealedEnd;
        }
        spool.frozen = true;
        spool.eof = eof;
        boolean truncated = !eof || spool.observedLength > spool.retained.size();
        String obsHex = cloneHex(spool.observedDigest);
        String retHex = cloneHex(spool.retainedDigest);
        spool.sealedEnd = new ChannelEnd(
                spool.observedLength,
                spool.retained.size(),
                truncated,
                eof,
                obsHex,
                retHex);
        spool.freezeCount++;
        return spool.sealedEnd;
    }

    /** Returns the count of successful appends/freezes on {@code (id, channel)} for XA-T assertions. */
    public synchronized int[] spoolCounts(ExecutionId id, Channel channel) {
        SpoolState spool = spools.get(spoolKey(id, channel));
        if (spool == null) {
            return new int[] {0, 0};
        }
        return new int[] {spool.appendCount, spool.freezeCount};
    }

    // ---- ResourceObserver (fenced sequential sampleOrd + SampleAccumulator) ----

    /** Records a fenced sample at sequential {@code sampleOrd}, returning cached value on identical retry. */
    @Override
    public synchronized ResourceSample sample(
            ExecutionId id, long writerEpoch, long sampleOrd, ProcessView view) {
        requireActiveFence(id, writerEpoch);
        if (sampleOrd <= 0L) {
            throw new IllegalArgumentException("sampleOrd must be positive");
        }
        ResourceTracking tracking = resourceState.computeIfAbsent(id, unused -> new ResourceTracking());
        if (tracking.boundProcessRef != null && !tracking.boundProcessRef.equals(view.processRef())) {
            throw Errors.of("ACCESS_DENIED", Errors.INTERNAL_TRACE);
        }
        tracking.boundProcessRef = view.processRef();
        String key = writerEpoch + ":" + sampleOrd;
        ResourceSample existing = tracking.byEpochOrd.get(key);
        if (existing != null) {
            return existing;
        }
        long lastOrd = tracking.lastOrdByEpoch.getOrDefault(writerEpoch, 0L);
        if (sampleOrd != lastOrd + 1L) {
            throw Errors.of("INVALID_SPEC", Errors.INTERNAL_TRACE);
        }
        ResourceSample provided = tracking.scriptedSamples.isEmpty()
                ? SampleAccumulator.ofObserved(
                        "process", currentUtc(), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 0L), "monitor")
                : tracking.scriptedSamples.remove(0);
        tracking.lastOrdByEpoch.put(writerEpoch, sampleOrd);
        tracking.byEpochOrd.put(key, provided);
        tracking.rawTicks.add(provided);
        return provided;
    }

    /** Returns immutable aggregated summary groups using {@link SampleAccumulator}. */
    @Override
    public synchronized List<ResourceSample> summary(ExecutionId id) {
        ResourceTracking tracking = resourceState.get(id);
        if (tracking == null) {
            return List.of();
        }
        return SampleAccumulator.aggregate(tracking.rawTicks);
    }

    /** Queues deterministic ticks to be returned by {@link #sample} for XA-I / XA-U tests. */
    public synchronized void enqueueSamples(ExecutionId id, List<ResourceSample> samples) {
        ResourceTracking tracking = resourceState.computeIfAbsent(id, unused -> new ResourceTracking());
        tracking.scriptedSamples.addAll(samples);
    }

    /** Checks live owner fence matching {@code writerEpoch}. */
    private JobRecord requireActiveFence(ExecutionId id, long writerEpoch) {
        JobRecord jr = jobs.get(id);
        if (jr == null || jr.row.epoch() != writerEpoch) {
            throw Errors.of("ACCESS_DENIED", Errors.INTERNAL_TRACE);
        }
        return jr;
    }

    /** Resolves an event cursor token against subject, scope, retention epoch, and expiry. */
    private long resolveCursor(ExecutionId id, Cursor cursor, CallContext ctx) {
        long pruned = prunedBeforeSeq.getOrDefault(id, 0L);
        if (cursor.value().isEmpty()) {
            if (pruned > 0L) {
                throw Errors.of("CURSOR_EXPIRED", ctx.traceId());
            }
            return 0L;
        }
        byte[] raw;
        try {
            raw = B64_DEC.decode(cursor.value());
        } catch (IllegalArgumentException ex) {
            throw Errors.of("CURSOR_EXPIRED", ctx.traceId());
        }
        if (!B64_ENC.encodeToString(raw).equals(cursor.value())) {
            throw Errors.of("CURSOR_EXPIRED", ctx.traceId());
        }
        CursorRecord rec = cursorsByHash.get(ExecutionCodec.sha256Hex(raw));
        if (rec == null
                || rec.revoked
                || !rec.executionId.equals(id)
                || !rec.subject.equals(ctx.subject())
                || !rec.scopeDigest.equals(scopeDigest(ctx.scopes()))
                || rec.retentionEpoch != retentionEpoch.getOrDefault(id, 1L)
                || rec.seq < pruned
                || currentUtc().isAfter(rec.expiresAt)) {
            throw Errors.of("CURSOR_EXPIRED", ctx.traceId());
        }
        return rec.seq;
    }

    /** Mints an HMAC-SHA-256 authenticated keyset continuation token (version 1, lane, C, A, MAC). */
    private String mintScanToken(byte lane, long ceiling, long afterOrd) {
        ByteBuffer prefix = ByteBuffer.allocate(18);
        prefix.put((byte) 1);
        prefix.put(lane);
        prefix.putLong(ceiling);
        prefix.putLong(afterOrd);
        byte[] p = prefix.array();
        byte[] mac = hmacSha256(p);
        byte[] full = new byte[50];
        System.arraycopy(p, 0, full, 0, 18);
        System.arraycopy(mac, 0, full, 18, 32);
        return B64_ENC.encodeToString(full);
    }

    /** Verifies exact length, canonical base64url, constant-time MAC, lane, and {@code 0 < A < C <= current}. */
    private long[] verifyScanToken(String token, byte expectedLane, long currentClock) {
        byte[] raw;
        try {
            raw = B64_DEC.decode(token);
        } catch (IllegalArgumentException ex) {
            throw Errors.of("CURSOR_EXPIRED", Errors.INTERNAL_TRACE);
        }
        if (raw.length != 50 || !B64_ENC.encodeToString(raw).equals(token)) {
            throw Errors.of("CURSOR_EXPIRED", Errors.INTERNAL_TRACE);
        }
        byte[] prefix = Arrays.copyOfRange(raw, 0, 18);
        byte[] suppliedMac = Arrays.copyOfRange(raw, 18, 50);
        byte[] expectedMac = hmacSha256(prefix);
        if (!MessageDigest.isEqual(suppliedMac, expectedMac)) {
            throw Errors.of("CURSOR_EXPIRED", Errors.INTERNAL_TRACE);
        }
        ByteBuffer buf = ByteBuffer.wrap(prefix);
        byte ver = buf.get();
        byte lane = buf.get();
        long ceiling = buf.getLong();
        long afterOrd = buf.getLong();
        if (ver != 1 || lane != expectedLane || afterOrd <= 0L || afterOrd >= ceiling || ceiling > currentClock) {
            throw Errors.of("CURSOR_EXPIRED", Errors.INTERNAL_TRACE);
        }
        return new long[] {ceiling, afterOrd};
    }

    /** Computes 32-byte HMAC-SHA-256 with the partition MAC key. */
    private byte[] hmacSha256(byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(macKey, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    /** Computes a deterministic digest of an authorization scope set. */
    private static String scopeDigest(Set<String> scopes) {
        List<String> sorted = scopes.stream().sorted().toList();
        return ExecutionCodec.sha256Hex(String.join("\u0000", sorted).getBytes(StandardCharsets.UTF_8));
    }

    /** Clones a running SHA-256 digest without disturbing its live state and returns lowercase hex. */
    private static String cloneHex(MessageDigest md) {
        try {
            MessageDigest copy = (MessageDigest) md.clone();
            return ExecutionCodec.toHex(copy.digest());
        } catch (CloneNotSupportedException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest clone unsupported", ex);
        }
    }

    /** Checks whether {@code subject} has been revoked globally or for {@code id}. */
    private boolean isRevoked(ExecutionId id, String subject) {
        if (globallyRevokedSubjects.contains(subject)) {
            return true;
        }
        return id != null && revokedSubjects.getOrDefault(id, Set.of()).contains(subject);
    }

    /** Fails fast with {@code UNAVAILABLE} when a journal outage is simulated. */
    private void checkJournalAvailable(String traceId) {
        if (journalOutage) {
            throw Errors.unavailable(traceId, Optional.of(Duration.ofSeconds(1)));
        }
    }

    /** Returns current UTC instant truncated to whole milliseconds. */
    private Instant currentUtc() {
        return Instant.ofEpochMilli(utc.millis());
    }

    /** Formats composite outbox map key. */
    private static String outboxKey(String receiptId, long revision) {
        return receiptId + "#" + revision;
    }

    /** Formats composite spool map key. */
    private static String spoolKey(ExecutionId id, Channel channel) {
        return id.value() + "#" + channel.name();
    }

    // ---- Disk persistence (atomic temp file + fsync + ATOMIC_MOVE) ----

    /** Atomically persists the complete durable journal state to disk. */
    private void persistToDisk() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            try (DataOutputStream out = new DataOutputStream(baos)) {
                out.writeInt(1); // format version
                out.writeLong(pendingOrdClock);
                out.writeLong(outboxOrdClock);
                out.writeInt(grantChargeCount.get());

                out.writeInt(plans.size());
                for (PlanRecord p : plans.values()) {
                    out.writeUTF(p.planId);
                    writeBytes(out, ExecutionCodec.encodeSpec(p.spec));
                    out.writeUTF(p.subject);
                    out.writeInt(p.scopes.size());
                    for (String s : p.scopes) {
                        out.writeUTF(s);
                    }
                    out.writeUTF(p.replayKey);
                    out.writeUTF(p.policyDigest);
                    out.writeUTF(p.evidenceDigest);
                    out.writeLong(p.expiresAt.toEpochMilli());
                    out.writeBoolean(p.revoked);
                }

                out.writeInt(approvalsByPlan.size());
                for (Map.Entry<String, ApprovedPlan> e : approvalsByPlan.entrySet()) {
                    out.writeUTF(e.getKey());
                    ApprovedPlan ap = e.getValue();
                    out.writeUTF(ap.planId());
                    out.writeUTF(ap.specDigest());
                    out.writeUTF(ap.workspace().target().deviceId());
                    out.writeUTF(ap.workspace().target().applicationId());
                    out.writeUTF(ap.workspace().target().instanceId());
                    out.writeUTF(ap.workspace().workspaceId());
                    out.writeLong(ap.workspace().generation());
                    out.writeUTF(ap.policyDigest());
                    out.writeUTF(ap.evidenceDigest());
                    out.writeUTF(ap.authorizationRef());
                    out.writeLong(ap.expiresAt().toEpochMilli());
                }

                out.writeInt(consumedGrants.size());
                for (String g : consumedGrants) {
                    out.writeUTF(g);
                }

                out.writeInt(scopedKeyToId.size());
                for (Map.Entry<String, ExecutionId> e : scopedKeyToId.entrySet()) {
                    out.writeUTF(e.getKey());
                    out.writeUTF(e.getValue().value());
                }

                out.writeInt(jobs.size());
                for (JobRecord j : jobs.values()) {
                    out.writeLong(j.admissionOrd);
                    out.writeUTF(j.subject);
                    writeBytes(out, ExecutionCodec.encodeRow(j.row));
                }

                out.writeInt(eventsByJob.size());
                for (Map.Entry<ExecutionId, List<ExecutionEvent>> e : eventsByJob.entrySet()) {
                    out.writeUTF(e.getKey().value());
                    out.writeInt(e.getValue().size());
                    for (ExecutionEvent ev : e.getValue()) {
                        writeBytes(out, ExecutionCodec.encodeEvent(ev));
                    }
                }

                out.writeInt(outbox.size());
                for (OutboxRecord o : outbox.values()) {
                    out.writeLong(o.deliveryOrd);
                    writeBytes(out, ExecutionCodec.encodeReceipt(o.receipt));
                    out.writeLong(o.attempts);
                    out.writeLong(o.dueAt.toEpochMilli());
                    out.writeBoolean(o.acknowledged);
                }

                out.writeInt(rev1Receipts.size());
                for (Map.Entry<ExecutionId, ExecutionReceipt> e : rev1Receipts.entrySet()) {
                    out.writeUTF(e.getKey().value());
                    writeBytes(out, ExecutionCodec.encodeReceipt(e.getValue()));
                }

                out.writeInt(prunedBeforeSeq.size());
                for (Map.Entry<ExecutionId, Long> e : prunedBeforeSeq.entrySet()) {
                    out.writeUTF(e.getKey().value());
                    out.writeLong(e.getValue());
                }

                out.writeInt(retentionEpoch.size());
                for (Map.Entry<ExecutionId, Long> e : retentionEpoch.entrySet()) {
                    out.writeUTF(e.getKey().value());
                    out.writeLong(e.getValue());
                }

                out.writeInt(cursorsByHash.size());
                for (Map.Entry<String, CursorRecord> e : cursorsByHash.entrySet()) {
                    out.writeUTF(e.getKey());
                    CursorRecord c = e.getValue();
                    out.writeUTF(c.executionId.value());
                    out.writeUTF(c.subject);
                    out.writeUTF(c.scopeDigest);
                    out.writeLong(c.seq);
                    out.writeLong(c.retentionEpoch);
                    out.writeLong(c.expiresAt.toEpochMilli());
                    out.writeBoolean(c.revoked);
                }
            }
            writeAtomic(stateFile, baos.toByteArray());
        } catch (IOException ex) {
            throw new IllegalStateException("failed to persist durable test journal", ex);
        }
    }

    /** Reloads the complete durable journal state from disk. */
    private void reloadFromDisk() throws IOException {
        byte[] data = Files.readAllBytes(stateFile);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            int ver = in.readInt();
            if (ver != 1) {
                throw new IOException("unsupported state version: " + ver);
            }
            pendingOrdClock = in.readLong();
            outboxOrdClock = in.readLong();
            grantChargeCount.set(in.readInt());

            int planCount = in.readInt();
            for (int i = 0; i < planCount; i++) {
                String planId = in.readUTF();
                ExecutionSpec spec = ExecutionCodec.decodeSpec(readBytes(in));
                String subject = in.readUTF();
                int scCount = in.readInt();
                Set<String> scopes = new HashSet<>();
                for (int j = 0; j < scCount; j++) {
                    scopes.add(in.readUTF());
                }
                String replayKey = in.readUTF();
                String pd = in.readUTF();
                String ed = in.readUTF();
                Instant exp = Instant.ofEpochMilli(in.readLong());
                boolean revoked = in.readBoolean();
                plans.put(planId, new PlanRecord(planId, spec, ExecutionDigests.spec(spec), subject, scopes, replayKey, pd, ed, exp, revoked));
            }

            int appCount = in.readInt();
            for (int i = 0; i < appCount; i++) {
                String key = in.readUTF();
                String pid = in.readUTF();
                String sd = in.readUTF();
                TargetRef t = new TargetRef(in.readUTF(), in.readUTF(), in.readUTF());
                io.github.izuloom.korda.workspace.WorkspaceRef ws =
                        new io.github.izuloom.korda.workspace.WorkspaceRef(t, in.readUTF(), in.readLong());
                approvalsByPlan.put(
                        key,
                        new ApprovedPlan(pid, sd, ws, in.readUTF(), in.readUTF(), in.readUTF(), Instant.ofEpochMilli(in.readLong())));
            }

            int cgCount = in.readInt();
            for (int i = 0; i < cgCount; i++) {
                consumedGrants.add(in.readUTF());
            }

            int skCount = in.readInt();
            for (int i = 0; i < skCount; i++) {
                scopedKeyToId.put(in.readUTF(), new ExecutionId(in.readUTF()));
            }

            int jobCount = in.readInt();
            for (int i = 0; i < jobCount; i++) {
                long ord = in.readLong();
                String subject = in.readUTF();
                RuntimeRow row = ExecutionCodec.decodeRow(readBytes(in));
                jobs.put(row.snapshot().id(), new JobRecord(ord, row, subject));
            }

            int evMapCount = in.readInt();
            for (int i = 0; i < evMapCount; i++) {
                ExecutionId id = new ExecutionId(in.readUTF());
                int cnt = in.readInt();
                List<ExecutionEvent> list = new ArrayList<>(cnt);
                for (int j = 0; j < cnt; j++) {
                    list.add(ExecutionCodec.decodeEvent(readBytes(in)));
                }
                eventsByJob.put(id, list);
            }

            int obCount = in.readInt();
            for (int i = 0; i < obCount; i++) {
                long ord = in.readLong();
                ExecutionReceipt r = ExecutionCodec.decodeReceipt(readBytes(in));
                long attempts = in.readLong();
                Instant due = Instant.ofEpochMilli(in.readLong());
                boolean acked = in.readBoolean();
                outbox.put(outboxKey(r.receiptId(), r.revision()), new OutboxRecord(ord, r, attempts, due, acked));
            }

            int r1Count = in.readInt();
            for (int i = 0; i < r1Count; i++) {
                ExecutionId id = new ExecutionId(in.readUTF());
                rev1Receipts.put(id, ExecutionCodec.decodeReceipt(readBytes(in)));
            }

            int prCount = in.readInt();
            for (int i = 0; i < prCount; i++) {
                prunedBeforeSeq.put(new ExecutionId(in.readUTF()), in.readLong());
            }

            int reCount = in.readInt();
            for (int i = 0; i < reCount; i++) {
                retentionEpoch.put(new ExecutionId(in.readUTF()), in.readLong());
            }

            int curCount = in.readInt();
            for (int i = 0; i < curCount; i++) {
                String hash = in.readUTF();
                cursorsByHash.put(
                        hash,
                        new CursorRecord(
                                new ExecutionId(in.readUTF()),
                                in.readUTF(),
                                in.readUTF(),
                                in.readLong(),
                                in.readLong(),
                                Instant.ofEpochMilli(in.readLong()),
                                in.readBoolean()));
            }
        }
    }

    /** Writes {@code data} to a sibling temp file, fsyncs, and atomically replaces {@code target}. */
    private static void writeAtomic(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + RANDOM.nextLong());
        try (FileChannel ch = FileChannel.open(
                tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buf = ByteBuffer.wrap(data);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Writes a length-prefixed byte array to {@code out}. */
    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    /** Reads a length-prefixed byte array from {@code in}. */
    private static byte[] readBytes(DataInputStream in) throws IOException {
        int len = in.readInt();
        byte[] data = new byte[len];
        in.readFully(data);
        return data;
    }

    /** Persisted plan decision state. */
    private static final class PlanRecord {
        final String planId;
        final ExecutionSpec spec;
        final String specDigest;
        final String subject;
        final Set<String> scopes;
        final String replayKey;
        final String policyDigest;
        final String evidenceDigest;
        final Instant expiresAt;
        boolean revoked;

        /** Creates a plan record. */
        PlanRecord(
                String planId,
                ExecutionSpec spec,
                String specDigest,
                String subject,
                Set<String> scopes,
                String replayKey,
                String policyDigest,
                String evidenceDigest,
                Instant expiresAt,
                boolean revoked) {
            this.planId = planId;
            this.spec = spec;
            this.specDigest = specDigest;
            this.subject = subject;
            this.scopes = scopes;
            this.replayKey = replayKey;
            this.policyDigest = policyDigest;
            this.evidenceDigest = evidenceDigest;
            this.expiresAt = expiresAt;
            this.revoked = revoked;
        }
    }

    /** Persisted job entry with immutable admission ordinal. */
    private static final class JobRecord {
        final long admissionOrd;
        final String subject;
        RuntimeRow row;

        /** Creates a job record. */
        JobRecord(long admissionOrd, RuntimeRow row, String subject) {
            this.admissionOrd = admissionOrd;
            this.row = row;
            this.subject = subject;
        }
    }

    /** Persisted event cursor entry indexed by SHA-256 hash of raw token bytes. */
    private static final class CursorRecord {
        final ExecutionId executionId;
        final String subject;
        final String scopeDigest;
        final long seq;
        final long retentionEpoch;
        final Instant expiresAt;
        boolean revoked;

        /** Creates a cursor record. */
        CursorRecord(
                ExecutionId executionId,
                String subject,
                String scopeDigest,
                long seq,
                long retentionEpoch,
                Instant expiresAt,
                boolean revoked) {
            this.executionId = executionId;
            this.subject = subject;
            this.scopeDigest = scopeDigest;
            this.seq = seq;
            this.retentionEpoch = retentionEpoch;
            this.expiresAt = expiresAt;
            this.revoked = revoked;
        }
    }

    /** Persisted outbox delivery entry with immutable receipt insertion ordinal. */
    private static final class OutboxRecord {
        final long deliveryOrd;
        final ExecutionReceipt receipt;
        long attempts;
        Instant dueAt;
        boolean acknowledged;

        /** Creates an outbox record. */
        OutboxRecord(
                long deliveryOrd,
                ExecutionReceipt receipt,
                long attempts,
                Instant dueAt,
                boolean acknowledged) {
            this.deliveryOrd = deliveryOrd;
            this.receipt = receipt;
            this.attempts = attempts;
            this.dueAt = dueAt;
            this.acknowledged = acknowledged;
        }
    }

    /** Per-channel spool state with independent clonable observed and retained SHA-256 digests. */
    private static final class SpoolState {
        final long cap;
        final ByteArrayOutputStream retained = new ByteArrayOutputStream();
        final MessageDigest observedDigest = ExecutionCodec.newSha256();
        final MessageDigest retainedDigest = ExecutionCodec.newSha256();
        long observedLength;
        boolean frozen;
        boolean eof;
        ChannelEnd sealedEnd;
        int appendCount;
        int freezeCount;

        /** Creates an empty spool bounded to {@code cap} retained bytes. */
        SpoolState(long cap) {
            this.cap = cap;
        }
    }

    /** Per-execution resource sample tracking state. */
    private static final class ResourceTracking {
        String boundProcessRef;
        final Map<Long, Long> lastOrdByEpoch = new HashMap<>();
        final Map<String, ResourceSample> byEpochOrd = new HashMap<>();
        final List<ResourceSample> rawTicks = new ArrayList<>();
        final List<ResourceSample> scriptedSamples = new ArrayList<>();

        /** Creates an empty tracking record. */
        ResourceTracking() {}
    }
}
