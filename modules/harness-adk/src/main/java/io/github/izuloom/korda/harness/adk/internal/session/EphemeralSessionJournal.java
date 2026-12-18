package io.github.izuloom.korda.harness.adk.internal.session;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.JournalAppend;
import io.github.izuloom.korda.harness.adk.JournalBytes;
import io.github.izuloom.korda.harness.adk.JournalCommit;
import io.github.izuloom.korda.harness.adk.JournalEvent;
import io.github.izuloom.korda.harness.adk.JournalKey;
import io.github.izuloom.korda.harness.adk.JournalSlot;
import io.github.izuloom.korda.harness.adk.Projection;
import io.github.izuloom.korda.harness.adk.ProtectedValue;
import io.github.izuloom.korda.harness.adk.SessionImage;
import io.github.izuloom.korda.harness.adk.SessionJournal;
import io.github.izuloom.korda.harness.adk.ValueRole;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiPredicate;

/**
 * Per-harness ephemeral {@link SessionJournal} enforcing the complete ADK-01 journal contract in
 * memory: AES-GCM per-object authenticated encryption, wrapping-key rotation, staging caps (32
 * uncommitted objects / 32 MiB), duplicate-before-CAS, lease epoch validation, contiguous
 * projection outbox and acknowledgment, tombstone deletion, and age-bounded orphan sweeping.
 */
public final class EphemeralSessionJournal implements SessionJournal {
    /** Maximum uncommitted staged objects per session. */
    public static final int MAX_STAGED_OBJECTS = 32;

    /** Maximum uncommitted staged bytes per session (32 MiB). */
    public static final long MAX_STAGED_BYTES = 32L * 1024L * 1024L;

    /** Minimum age in milliseconds before an orphaned staged object is eligible for sweep (1 hour). */
    public static final long ORPHAN_SWEEP_AGE_MS = 3_600_000L;

    private final Clock clock;
    private final Map<String, byte[]> wrappingKeys = new HashMap<>();
    private final Map<String, Boolean> writableWrappingKeys = new HashMap<>();
    private volatile String activeWrapId;
    private final BiPredicate<JournalKey, Long> leaseValidator;

    private final Map<SessionKey, HeadRecord> heads = new HashMap<>();
    private final Map<BranchBindingKey, String> branchBindings = new HashMap<>();
    private final Map<ObjectKey, StoredObject> objects = new HashMap<>();
    private final Map<SessionKey, TreeMap<Long, JournalEvent>> eventsBySession = new HashMap<>();
    private final Map<SessionKey, Map<String, JournalEvent>> eventsById = new HashMap<>();
    private final Map<SessionKey, Map<String, String>> outboxToEventId = new HashMap<>();
    private final Map<SessionKey, TreeMap<Long, ProjectionRow>> projections = new HashMap<>();
    private final Map<String, List<JournalKey>> cursorSnapshots = new HashMap<>();
    private volatile boolean retentionHeld;

    /** Creates an ephemeral journal with a fresh default wrapping key and permissive local lease check. */
    public EphemeralSessionJournal(Clock clock) {
        this(clock, (key, epoch) -> true);
    }

    /** Creates an ephemeral journal with an explicit lease/epoch validator. */
    public EphemeralSessionJournal(Clock clock, BiPredicate<JournalKey, Long> leaseValidator) {
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.leaseValidator = AdkChecks.requireNonNull(leaseValidator, "leaseValidator");
        byte[] initialWrap = ProtectedCodec.generateDataKey();
        this.wrappingKeys.put("wrap-v1", initialWrap);
        this.writableWrappingKeys.put("wrap-v1", Boolean.TRUE);
        this.activeWrapId = "wrap-v1";
    }

    /** Registers a new wrapping key and optionally makes it active for new stages. */
    public synchronized void registerWrappingKey(String wrapId, byte[] keyMaterial, boolean makeActive) {
        AdkChecks.requireNonBlank(wrapId, "wrapId");
        if (keyMaterial == null || keyMaterial.length != ProtectedCodec.AES_KEY_BYTES) {
            throw new IllegalArgumentException("Wrapping key must be 32 bytes");
        }
        wrappingKeys.put(wrapId, Arrays.copyOf(keyMaterial, keyMaterial.length));
        writableWrappingKeys.put(wrapId, Boolean.TRUE);
        if (makeActive) {
            activeWrapId = wrapId;
        }
    }

    /** Marks a wrapping key decrypt-only (forbidden for new stages). */
    public synchronized void markWrappingKeyDecryptOnly(String wrapId) {
        writableWrappingKeys.put(wrapId, Boolean.FALSE);
    }

    /** Sets whether retention hold prevents physical sweep of revoked tombstoned objects. */
    public synchronized void setRetentionHeld(boolean held) {
        this.retentionHeld = held;
    }

    /** {@inheritDoc} */
    @Override
    public int schemaVersion() {
        return 1;
    }

    /** {@inheritDoc} */
    @Override
    public Durability durability() {
        return Durability.EPHEMERAL;
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ProtectedValue> stage(JournalSlot slot, JournalBytes plaintext) {
        AdkChecks.requireNonNull(slot, "slot");
        AdkChecks.requireNonNull(plaintext, "plaintext");
        // Synchronously copy plaintext before returning a stage so caller may close immediately.
        byte[] copy = plaintext.copy();
        String traceId = AdkChecks.randomTraceId();
        try {
            if (copy.length < 1 || copy.length > AdkChecks.MAX_JOURNAL_BYTES) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("INVALID_ARGUMENT", "Payload outside 1..4194304 bytes", false, traceId));
            }
            String pHex = partitionHexFor(slot.key());
            String digest = AdkChecks.sha256Hex(copy);
            String objectRef = AdkChecks.randomBase64Url(32);
            String objectKeyId = AdkChecks.randomBase64Url(16);
            byte[] dataKey = ProtectedCodec.generateDataKey();
            byte[] iv = ProtectedCodec.generateIv();
            String wrapId;
            byte[] wrapKey;
            synchronized (this) {
                wrapId = activeWrapId;
                wrapKey = wrappingKeys.get(wrapId);
                if (wrapKey == null || !Boolean.TRUE.equals(writableWrappingKeys.get(wrapId))) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Wrapping key unavailable", false, traceId));
                }
                wrapKey = Arrays.copyOf(wrapKey, wrapKey.length);
            }
            byte[] aad = ProtectedCodec.buildAad(pHex, slot, objectRef, objectKeyId, copy.length, digest);
            byte[] sealed;
            byte[] wrapped;
            try {
                sealed = ProtectedCodec.seal(dataKey, iv, aad, copy);
                wrapped = ProtectedCodec.wrapDataKey(wrapKey, pHex, slot.key().sessionRef(), objectRef, objectKeyId, dataKey);
            } catch (GeneralSecurityException e) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Encryption failed", false, traceId));
            } finally {
                Arrays.fill(dataKey, (byte) 0);
                Arrays.fill(wrapKey, (byte) 0);
            }

            synchronized (this) {
                if (!Boolean.TRUE.equals(writableWrappingKeys.get(wrapId))) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Wrapping key no longer writable", false, traceId));
                }
                SessionKey sk = SessionKey.of(pHex, slot.key().sessionRef());
                HeadRecord head = heads.get(sk);
                if (head != null && head.image.deleted()) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("DENIED", "Session is tombstoned", false, traceId));
                }
                if (head == null && !(slot.seq() == 0L && slot.role() == ValueRole.STATE && "seed".equals(slot.eventId()))) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("JOURNAL_CONFLICT", "Only seed may precede head creation", false, traceId));
                }
                int stagedCount = 0;
                long stagedBytes = 0L;
                for (StoredObject existing : objects.values()) {
                    if (existing.sessionKey.equals(sk) && existing.status == ObjectStatus.STAGED) {
                        stagedCount++;
                        stagedBytes += existing.length;
                    }
                }
                if (stagedCount + 1 > MAX_STAGED_OBJECTS || stagedBytes + copy.length > MAX_STAGED_BYTES) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("CAPACITY", "Session staging quota exceeded", false, traceId));
                }
                ObjectKey ok = new ObjectKey(pHex, slot.key().sessionRef(), objectRef);
                if (objects.containsKey(ok)) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("JOURNAL_CONFLICT", "Object reference collision", false, traceId));
                }
                objects.put(ok, new StoredObject(
                        sk,
                        slot,
                        objectRef,
                        objectKeyId,
                        wrapId,
                        wrapped,
                        iv,
                        sealed,
                        digest,
                        copy.length,
                        clock.instant().toEpochMilli(),
                        ObjectStatus.STAGED));
                return CompletableFuture.completedFuture(
                        new ProtectedValue(objectRef, digest, objectKeyId, copy.length));
            }
        } finally {
            Arrays.fill(copy, (byte) 0);
        }
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<JournalBytes> open(JournalSlot slot, ProtectedValue value) {
        AdkChecks.requireNonNull(slot, "slot");
        AdkChecks.requireNonNull(value, "value");
        String traceId = AdkChecks.randomTraceId();
        String pHex = partitionHexFor(slot.key());
        SessionKey sk = SessionKey.of(pHex, slot.key().sessionRef());
        ObjectKey ok = new ObjectKey(pHex, slot.key().sessionRef(), value.objectRef());

        StoredObject obj;
        byte[] wrapKey;
        synchronized (this) {
            HeadRecord head = heads.get(sk);
            if (head == null || head.image.deleted() || !head.image.key().equals(slot.key())) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("DENIED", "Session absent, tombstoned, or mismatched", false, traceId));
            }
            obj = objects.get(ok);
            if (obj == null || obj.status != ObjectStatus.LIVE) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("DENIED", "Object not live or unauthorized", false, traceId));
            }
            if (!obj.slot.equals(slot)
                    || !obj.objectKeyId.equals(value.keyVersion())
                    || obj.length != value.length()
                    || !obj.digest.equals(value.digest())) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_CORRUPT", "Protected value slot or metadata mismatch", false, traceId));
            }
            byte[] wk = wrappingKeys.get(obj.wrapId);
            if (wk == null) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Wrapping key unavailable", false, traceId));
            }
            wrapKey = Arrays.copyOf(wk, wk.length);
            obj = obj.snapshot();
        }

        byte[] dataKey = null;
        byte[] plaintext = null;
        try {
            dataKey = ProtectedCodec.unwrapDataKey(
                    wrapKey, pHex, slot.key().sessionRef(), obj.objectRef, obj.objectKeyId, obj.wrapped);
            byte[] aad = ProtectedCodec.buildAad(
                    pHex, slot, obj.objectRef, obj.objectKeyId, obj.length, obj.digest);
            plaintext = ProtectedCodec.unseal(dataKey, obj.iv, aad, obj.sealed);
            if (plaintext.length != value.length() || !AdkChecks.sha256Hex(plaintext).equals(value.digest())) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_CORRUPT", "Authenticated plaintext digest mismatch", false, traceId));
            }
            synchronized (this) {
                HeadRecord currentHead = heads.get(sk);
                StoredObject currentObj = objects.get(ok);
                if (currentHead == null || currentHead.image.deleted()
                        || currentObj == null || currentObj.status != ObjectStatus.LIVE) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("DENIED", "Revoked concurrently before delivery", false, traceId));
                }
            }
            JournalBytes owned = new JournalBytes(plaintext);
            CompletableFuture<JournalBytes> out = new CompletableFuture<>();
            if (!out.complete(owned)) {
                owned.close();
            }
            return out;
        } catch (GeneralSecurityException e) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CORRUPT", "Authenticated decryption failed", false, traceId));
        } finally {
            Arrays.fill(wrapKey, (byte) 0);
            if (dataKey != null) {
                Arrays.fill(dataKey, (byte) 0);
            }
            if (plaintext != null) {
                Arrays.fill(plaintext, (byte) 0);
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<SessionImage> create(SessionImage initial) {
        AdkChecks.requireNonNull(initial, "initial");
        String traceId = AdkChecks.randomTraceId();
        if (initial.schemaVersion() != 1
                || !AdkChecks.PINNED_ADK_SDK_VERSION.equals(initial.sdkVersion())
                || initial.revision() != 0L
                || initial.lastSeq() != 0L
                || initial.deleted()
                || !AdkChecks.EMPTY_SHA256.equals(initial.prefixDigest())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Invalid initial SessionImage parameters", false, traceId));
        }
        String pHex = partitionHexFor(initial.key());
        SessionKey sk = SessionKey.of(pHex, initial.key().sessionRef());
        BranchBindingKey bk = new BranchBindingKey(pHex, initial.key().sessionId(), initial.key().branchId());
        HeadRecord existing = heads.get(sk);
        if (existing != null) {
            if (existing.image.deleted()) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_CONFLICT", "Cannot recreate tombstoned session", false, traceId));
            }
            if (existing.image.revision() == 0L
                    && existing.image.key().equals(initial.key())
                    && existing.image.state().digest().equals(initial.state().digest())) {
                return CompletableFuture.completedFuture(existing.image);
            }
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Session already exists with conflicting state", false, traceId));
        }
        String boundSessionRef = branchBindings.get(bk);
        if (boundSessionRef != null && !boundSessionRef.equals(initial.key().sessionRef())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Branch already bound to another sessionRef", false, traceId));
        }
        ObjectKey seedKey = new ObjectKey(pHex, initial.key().sessionRef(), initial.state().objectRef());
        StoredObject seedObj = objects.get(seedKey);
        JournalSlot expectedSlot = new JournalSlot(initial.key(), ValueRole.STATE, 0L, "seed");
        if (seedObj == null
                || seedObj.status != ObjectStatus.STAGED
                || !seedObj.slot.equals(expectedSlot)
                || !seedObj.digest.equals(initial.state().digest())
                || !seedObj.objectKeyId.equals(initial.state().keyVersion())
                || seedObj.length != initial.state().length()) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Seed object missing or invalid", false, traceId));
        }
        seedObj.status = ObjectStatus.LIVE;
        HeadRecord created = new HeadRecord(initial, seedObj.objectRef, 0L);
        heads.put(sk, created);
        branchBindings.put(bk, initial.key().sessionRef());
        eventsBySession.put(sk, new TreeMap<>());
        eventsById.put(sk, new HashMap<>());
        outboxToEventId.put(sk, new HashMap<>());
        projections.put(sk, new TreeMap<>());
        return CompletableFuture.completedFuture(initial);
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Optional<SessionImage>> get(JournalKey key) {
        AdkChecks.requireNonNull(key, "key");
        String pHex = partitionHexFor(key);
        HeadRecord head = heads.get(SessionKey.of(pHex, key.sessionRef()));
        if (head == null || head.image.deleted() || !head.image.key().equals(key)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return CompletableFuture.completedFuture(Optional.of(head.image));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Page<SessionImage>> list(
            String namespace, String app, String userRef, Cursor cursor) {
        AdkChecks.requireIdentifier(namespace, "namespace");
        AdkChecks.requireIdentifier(app, "app");
        AdkChecks.requireIdentifier(userRef, "userRef");
        AdkChecks.requireNonNull(cursor, "cursor");
        String traceId = AdkChecks.randomTraceId();
        List<JournalKey> keys;
        int offset = 0;
        if (cursor.value().isEmpty()) {
            keys = new ArrayList<>();
            for (HeadRecord head : heads.values()) {
                JournalKey k = head.image.key();
                if (!head.image.deleted()
                        && k.namespace().equals(namespace)
                        && k.app().equals(app)
                        && k.userRef().equals(userRef)) {
                    keys.add(k);
                }
            }
            keys.sort(Comparator.comparing(JournalKey::sessionRef));
        } else {
            int sep = cursor.value().lastIndexOf('_');
            List<JournalKey> snap = sep > 0 ? cursorSnapshots.get(cursor.value().substring(0, sep)) : null;
            if (snap == null) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("CURSOR_EXPIRED", "List cursor expired or invalidated", false, traceId));
            }
            keys = snap;
            offset = Integer.parseInt(cursor.value().substring(sep + 1));
        }
        int pageSize = 50;
        List<SessionImage> items = new ArrayList<>();
        int idx = offset;
        while (idx < keys.size() && items.size() < pageSize) {
            JournalKey k = keys.get(idx++);
            HeadRecord head = heads.get(SessionKey.of(partitionHexFor(k), k.sessionRef()));
            if (head != null && !head.image.deleted()) {
                items.add(head.image);
            }
        }
        Optional<Cursor> next = Optional.empty();
        if (idx < keys.size()) {
            String snapId = AdkChecks.randomBase64Url(12);
            cursorSnapshots.put(snapId, List.copyOf(keys));
            next = Optional.of(new Cursor(snapId + "_" + idx));
        }
        return CompletableFuture.completedFuture(new Page<>(items, next, 0L));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<JournalCommit> append(JournalAppend change) {
        AdkChecks.requireNonNull(change, "change");
        String traceId = AdkChecks.randomTraceId();
        JournalKey key = change.key();
        JournalEvent ev = change.event();
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        HeadRecord head = heads.get(sk);
        if (head == null || head.image.deleted() || !head.image.key().equals(key)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Session missing or deleted", false, traceId));
        }

        // Duplicate-before-CAS check on (P, s, eventId).
        String computedDigest = ProtectedCodec.eventDigest(pHex, key, ev);
        if (!computedDigest.equals(ev.digest())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Event digest does not match canonical fields", false, traceId));
        }
        JournalEvent prior = eventsById.get(sk).get(ev.eventId());
        if (prior != null) {
            String priorOutbox = ProtectedCodec.outboxId(pHex, key.sessionRef(), prior.eventId());
            if (prior.digest().equals(ev.digest())
                    && prior.runId().equals(ev.runId())
                    && prior.invocationId().equals(ev.invocationId())
                    && priorOutbox.equals(change.outboxId())) {
                return CompletableFuture.completedFuture(
                        new JournalCommit(key, prior.seq(), prior.seq(), true));
            }
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Duplicate eventId with conflicting content", false, traceId));
        }

        // Fencing & lease expiry checks.
        if (!change.writer().runId().equals(ev.runId())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("FENCED", "Writer lease runId does not match event.runId", false, traceId));
        }
        Instant now = clock.instant();
        if (!change.writer().expiresAt().isAfter(now)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("FENCED", "Writer lease expired", false, traceId));
        }
        if (!leaseValidator.test(key, change.writer().epoch())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("FENCED", "Writer lease epoch rejected by authority", false, traceId));
        }

        // Revision & sequence CAS.
        if (change.expectedRevision() != head.image.revision()) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Expected head revision mismatch", false, traceId));
        }
        if (ev.seq() != head.image.lastSeq() + 1L) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Non-contiguous event sequence", false, traceId));
        }
        String existingOutboxEvent = outboxToEventId.get(sk).get(change.outboxId());
        if (existingOutboxEvent != null) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Outbox ID collision", false, traceId));
        }

        // Validate staged objects are distinct and match slots.
        StoredObject eventObj = requireStaged(pHex, key, ev.event(), ValueRole.EVENT, ev.seq(), ev.eventId(), traceId);
        StoredObject stateObj = requireStaged(pHex, key, ev.resultingState(), ValueRole.STATE, ev.seq(), ev.eventId(), traceId);
        StoredObject deltaObj = ev.stateDelta().isPresent()
                ? requireStaged(pHex, key, ev.stateDelta().get(), ValueRole.DELTA, ev.seq(), ev.eventId(), traceId)
                : null;
        if (eventObj == null || stateObj == null || (ev.stateDelta().isPresent() && deltaObj == null)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Referenced staged object missing or invalid", false, traceId));
        }
        if (eventObj.objectRef.equals(stateObj.objectRef)
                || (deltaObj != null && (deltaObj.objectRef.equals(eventObj.objectRef)
                || deltaObj.objectRef.equals(stateObj.objectRef)))) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Staged objects must be distinct", false, traceId));
        }

        // Promote to LIVE, insert event & projection, advance head atomically.
        eventObj.status = ObjectStatus.LIVE;
        stateObj.status = ObjectStatus.LIVE;
        if (deltaObj != null) {
            deltaObj.status = ObjectStatus.LIVE;
        }
        long newRev = Math.addExact(head.image.revision(), 1L);
        long newSeq = ev.seq();
        String newPrefix = ProtectedCodec.advancePrefixDigest(head.image.prefixDigest(), newSeq, ev.digest());
        SessionImage updated = new SessionImage(
                key,
                head.image.schemaVersion(),
                head.image.sdkVersion(),
                newRev,
                newSeq,
                newPrefix,
                ev.resultingState(),
                false);
        head.image = updated;
        eventsBySession.get(sk).put(newSeq, ev);
        eventsById.get(sk).put(ev.eventId(), ev);
        outboxToEventId.get(sk).put(change.outboxId(), ev.eventId());
        projections.get(sk).put(newSeq, new ProjectionRow(
                new Projection(key, change.outboxId(), ev, newPrefix), null));
        return CompletableFuture.completedFuture(new JournalCommit(key, newRev, newSeq, false));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<List<JournalEvent>> readAfter(
            JournalKey key, long seq, long through, int limit) {
        AdkChecks.requireNonNull(key, "key");
        String traceId = AdkChecks.randomTraceId();
        if (seq < 0 || through < seq || limit < 1 || limit > 200) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "Invalid readAfter bounds", false, traceId));
        }
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        HeadRecord head = heads.get(sk);
        if (head == null || head.image.deleted() || !head.image.key().equals(key)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Session absent or deleted", false, traceId));
        }
        if (through > head.image.lastSeq()) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "through exceeds committed head.lastSeq", false, traceId));
        }
        TreeMap<Long, JournalEvent> evMap = eventsBySession.get(sk);
        List<JournalEvent> out = new ArrayList<>();
        long expected = seq + 1L;
        while (expected <= through && out.size() < limit) {
            JournalEvent ev = evMap.get(expected);
            if (ev == null) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("RECONCILIATION_REQUIRED", "Missing committed sequence " + expected, false, traceId));
            }
            out.add(ev);
            expected++;
        }
        return CompletableFuture.completedFuture(List.copyOf(out));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<List<Projection>> pending(JournalKey key, int limit) {
        AdkChecks.requireNonNull(key, "key");
        String traceId = AdkChecks.randomTraceId();
        if (limit < 1 || limit > 200) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "pending limit must be in 1..200", false, traceId));
        }
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        HeadRecord head = heads.get(sk);
        if (head == null || head.image.deleted() || !head.image.key().equals(key)) {
            return CompletableFuture.completedFuture(List.of());
        }
        List<Projection> out = new ArrayList<>();
        for (ProjectionRow row : projections.get(sk).values()) {
            if (row.appliedWatermark == null) {
                out.add(row.projection);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return CompletableFuture.completedFuture(List.copyOf(out));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Void> acknowledge(
            JournalKey key, String outboxId, String digest, long runWatermark) {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireSafeId(outboxId, "outboxId");
        AdkChecks.requireSha256(digest, "digest");
        AdkChecks.requireNonNegative(runWatermark, "runWatermark");
        String traceId = AdkChecks.randomTraceId();
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        HeadRecord head = heads.get(sk);
        if (head == null || head.image.deleted() || !head.image.key().equals(key)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Session absent or deleted", false, traceId));
        }
        TreeMap<Long, ProjectionRow> projMap = projections.get(sk);
        for (ProjectionRow row : projMap.values()) {
            if (row.projection.outboxId().equals(outboxId)) {
                if (!row.projection.event().digest().equals(digest)) {
                    return CompletableFuture.failedFuture(
                            AdkChecks.failure("JOURNAL_CONFLICT", "Acknowledgment digest mismatch", false, traceId));
                }
                if (row.appliedWatermark != null) {
                    return CompletableFuture.completedFuture(null);
                }
                // Enforce contiguous in-order acknowledgment.
                for (ProjectionRow earlier : projMap.headMap(row.projection.event().seq(), false).values()) {
                    if (earlier.appliedWatermark == null) {
                        return CompletableFuture.failedFuture(
                                AdkChecks.failure("JOURNAL_CONFLICT", "Out-of-order projection acknowledgment", false, traceId));
                    }
                }
                row.appliedWatermark = runWatermark;
                return CompletableFuture.completedFuture(null);
            }
        }
        return CompletableFuture.failedFuture(
                AdkChecks.failure("JOURNAL_CONFLICT", "Unknown outboxId", false, traceId));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Integer> rewrap(
            JournalKey key, String fromWrappingKey, String toWrappingKey, int limit) {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonBlank(fromWrappingKey, "fromWrappingKey");
        AdkChecks.requireNonBlank(toWrappingKey, "toWrappingKey");
        String traceId = AdkChecks.randomTraceId();
        if (limit < 1 || limit > 200 || fromWrappingKey.equals(toWrappingKey)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "Invalid rewrap parameters", false, traceId));
        }
        byte[] oldKey = wrappingKeys.get(fromWrappingKey);
        byte[] newKey = wrappingKeys.get(toWrappingKey);
        if (oldKey == null || newKey == null || !Boolean.TRUE.equals(writableWrappingKeys.get(toWrappingKey))) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Wrapping key unavailable for rotation", false, traceId));
        }
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        List<StoredObject> candidates = new ArrayList<>();
        for (StoredObject obj : objects.values()) {
            if (obj.sessionKey.equals(sk)
                    && (obj.status == ObjectStatus.LIVE || obj.status == ObjectStatus.STAGED)
                    && obj.wrapId.equals(fromWrappingKey)) {
                candidates.add(obj);
            }
        }
        candidates.sort(Comparator.comparing(o -> o.objectRef));
        int changed = 0;
        for (StoredObject obj : candidates) {
            if (changed >= limit) {
                break;
            }
            byte[] dataKey = null;
            try {
                dataKey = ProtectedCodec.unwrapDataKey(
                        oldKey, pHex, key.sessionRef(), obj.objectRef, obj.objectKeyId, obj.wrapped);
                byte[] rewrapped = ProtectedCodec.wrapDataKey(
                        newKey, pHex, key.sessionRef(), obj.objectRef, obj.objectKeyId, dataKey);
                // Verify decrypt with replacement key before committing CAS.
                byte[] check = ProtectedCodec.unwrapDataKey(
                        newKey, pHex, key.sessionRef(), obj.objectRef, obj.objectKeyId, rewrapped);
                Arrays.fill(check, (byte) 0);
                obj.wrapId = toWrappingKey;
                obj.wrapped = rewrapped;
                changed++;
            } catch (GeneralSecurityException e) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_KEY_UNAVAILABLE", "Key rewrap verification failed", false, traceId));
            } finally {
                if (dataKey != null) {
                    Arrays.fill(dataKey, (byte) 0);
                }
            }
        }
        return CompletableFuture.completedFuture(changed);
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Integer> sweep(JournalKey key, int limit) {
        AdkChecks.requireNonNull(key, "key");
        String traceId = AdkChecks.randomTraceId();
        if (limit < 1 || limit > 200) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "sweep limit must be in 1..200", false, traceId));
        }
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        long nowMs = clock.instant().toEpochMilli();
        HeadRecord head = heads.get(sk);
        boolean tombstoned = head != null && head.image.deleted();

        List<Map.Entry<ObjectKey, StoredObject>> eligible = new ArrayList<>();
        for (Map.Entry<ObjectKey, StoredObject> entry : objects.entrySet()) {
            StoredObject obj = entry.getValue();
            if (!obj.sessionKey.equals(sk)) {
                continue;
            }
            if (obj.status == ObjectStatus.STAGED && (nowMs - obj.createdMs) >= ORPHAN_SWEEP_AGE_MS) {
                eligible.add(entry);
            } else if (obj.status == ObjectStatus.REVOKED && tombstoned && !retentionHeld) {
                eligible.add(entry);
            }
        }
        eligible.sort(Comparator.comparingLong((Map.Entry<ObjectKey, StoredObject> e) -> e.getValue().createdMs)
                .thenComparing(e -> e.getValue().objectRef));
        int removed = 0;
        for (Map.Entry<ObjectKey, StoredObject> entry : eligible) {
            if (removed >= limit) {
                break;
            }
            objects.remove(entry.getKey());
            removed++;
        }
        return CompletableFuture.completedFuture(removed);
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<JournalCommit> delete(
            JournalKey key, long expectedRevision, long epoch) {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonNegative(expectedRevision, "expectedRevision");
        AdkChecks.requirePositive(epoch, "epoch");
        String traceId = AdkChecks.randomTraceId();
        String pHex = partitionHexFor(key);
        SessionKey sk = SessionKey.of(pHex, key.sessionRef());
        HeadRecord head = heads.get(sk);
        if (head == null || !head.image.key().equals(key)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Session absent or unauthorized", false, traceId));
        }
        if (head.image.deleted()) {
            if (head.deleteEpoch == epoch) {
                return CompletableFuture.completedFuture(
                        new JournalCommit(key, head.image.revision(), head.image.lastSeq(), true));
            }
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Session already tombstoned with another epoch", false, traceId));
        }
        if (head.image.revision() != expectedRevision) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Delete expectedRevision mismatch", false, traceId));
        }
        for (ProjectionRow row : projections.get(sk).values()) {
            if (row.appliedWatermark == null) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("JOURNAL_CONFLICT", "Pending projections block deletion", false, traceId));
            }
        }
        long newRev = Math.addExact(head.image.revision(), 1L);
        head.image = new SessionImage(
                key,
                head.image.schemaVersion(),
                head.image.sdkVersion(),
                newRev,
                head.image.lastSeq(),
                head.image.prefixDigest(),
                head.image.state(),
                true);
        head.deleteEpoch = epoch;
        for (StoredObject obj : objects.values()) {
            if (obj.sessionKey.equals(sk)) {
                obj.status = ObjectStatus.REVOKED;
            }
        }
        cursorSnapshots.clear();
        return CompletableFuture.completedFuture(new JournalCommit(key, newRev, head.image.lastSeq(), false));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Void> flush(JournalKey key, long through) {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonNegative(through, "through");
        String traceId = AdkChecks.randomTraceId();
        String pHex = partitionHexFor(key);
        HeadRecord head = heads.get(SessionKey.of(pHex, key.sessionRef()));
        if (head == null || head.image.lastSeq() < through) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("JOURNAL_CONFLICT", "Flush watermark exceeds persisted head.lastSeq", false, traceId));
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Derives the partition hex for {@code key}. */
    private static String partitionHexFor(JournalKey key) {
        return ProtectedCodec.partitionHex(key.namespace(), key.userRef(), key.app());
    }

    /** Validates that a referenced protected value exists in STAGED status matching slot and metadata. */
    private StoredObject requireStaged(
            String pHex,
            JournalKey key,
            ProtectedValue ref,
            ValueRole role,
            long seq,
            String eventId,
            String traceId) {
        StoredObject obj = objects.get(new ObjectKey(pHex, key.sessionRef(), ref.objectRef()));
        JournalSlot expected = new JournalSlot(key, role, seq, eventId);
        if (obj == null
                || obj.status != ObjectStatus.STAGED
                || !obj.slot.equals(expected)
                || !obj.digest.equals(ref.digest())
                || !obj.objectKeyId.equals(ref.keyVersion())
                || obj.length != ref.length()) {
            return null;
        }
        return obj;
    }

    /** Internal lifecycle state of a protected object row. */
    private enum ObjectStatus { STAGED, LIVE, REVOKED }

    /** Composite key for one session within a partition. */
    private record SessionKey(String partitionHex, String sessionRef) {
        /** Factory constructing a {@link SessionKey}. */
        static SessionKey of(String pHex, String sRef) {
            return new SessionKey(pHex, sRef);
        }
    }

    /** Unique binding key preventing one (P, sessionId, branchId) from mapping to two sessionRefs. */
    private record BranchBindingKey(String partitionHex, SessionId sessionId, BranchId branchId) {}

    /** Composite primary key for one stored protected object. */
    private record ObjectKey(String partitionHex, String sessionRef, String objectRef) {}

    /** Mutable session head state guarded by the journal monitor. */
    private static final class HeadRecord {
        SessionImage image;
        final String seedRef;
        long deleteEpoch;

        /** Constructs a head record. */
        HeadRecord(SessionImage image, String seedRef, long deleteEpoch) {
            this.image = image;
            this.seedRef = seedRef;
            this.deleteEpoch = deleteEpoch;
        }
    }

    /** Mutable projection row tracking durable RunStore acknowledgment watermark. */
    private static final class ProjectionRow {
        final Projection projection;
        Long appliedWatermark;

        /** Constructs a projection row. */
        ProjectionRow(Projection projection, Long appliedWatermark) {
            this.projection = projection;
            this.appliedWatermark = appliedWatermark;
        }
    }

    /** Mutable stored encrypted object record. */
    private static final class StoredObject {
        final SessionKey sessionKey;
        final JournalSlot slot;
        final String objectRef;
        final String objectKeyId;
        String wrapId;
        byte[] wrapped;
        final byte[] iv;
        final byte[] sealed;
        final String digest;
        final long length;
        final long createdMs;
        ObjectStatus status;

        /** Constructs a stored encrypted object record. */
        StoredObject(
                SessionKey sessionKey,
                JournalSlot slot,
                String objectRef,
                String objectKeyId,
                String wrapId,
                byte[] wrapped,
                byte[] iv,
                byte[] sealed,
                String digest,
                long length,
                long createdMs,
                ObjectStatus status) {
            this.sessionKey = sessionKey;
            this.slot = slot;
            this.objectRef = objectRef;
            this.objectKeyId = objectKeyId;
            this.wrapId = wrapId;
            this.wrapped = wrapped;
            this.iv = iv;
            this.sealed = sealed;
            this.digest = digest;
            this.length = length;
            this.createdMs = createdMs;
            this.status = status;
        }

        /** Returns a detached snapshot safe for lock-free decryption. */
        StoredObject snapshot() {
            return new StoredObject(
                    sessionKey,
                    slot,
                    objectRef,
                    objectKeyId,
                    wrapId,
                    Arrays.copyOf(wrapped, wrapped.length),
                    Arrays.copyOf(iv, iv.length),
                    Arrays.copyOf(sealed, sealed.length),
                    digest,
                    length,
                    createdMs,
                    status);
        }
    }
}
