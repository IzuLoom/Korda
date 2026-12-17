package io.github.izuloom.korda.harness.internal.store;

import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.Snapshot;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Serializable, per-partition copy-on-write MVCC in-memory {@link RunStore} for {@link Durability#EPHEMERAL}
 * configurations and deterministic testing.
 *
 * <p>Enforces HNS-01 transaction limits, idempotent mutation deduplication, deleted-revision CAS,
 * store-clock lease fencing, binary key collation, and watermark-consistent tombstone-aware snapshots.
 * Borrowed {@link Clock} and {@link Executor} resources are never closed.</p>
 */
public final class MemoryRunStore implements RunStore {
    private static final int MAX_WRITES = 256;
    private static final int MAX_EVENTS = 256;
    private static final int MAX_ROW_BYTES = 1_048_576;
    private static final int MAX_TOTAL_BYTES = 8_388_608;
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final Clock clock;
    private final Executor worker;
    private final ConcurrentHashMap<String, PartitionState> partitions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentSkipListMap<String, StoreScope>> appRegistry =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<LongConsumer>> streamListeners =
            new ConcurrentHashMap<>();

    /**
     * Creates an ephemeral in-memory {@link RunStore} using borrowed {@code clock} and {@code worker}.
     *
     * @param clock authoritative store clock controlling commit timestamps and lease expiry
     * @param worker borrowed executor for asynchronous operations
     * @throws NullPointerException if {@code clock} or {@code worker} is null
     */
    public MemoryRunStore(Clock clock, Executor worker) {
        this.clock = Validation.requireNonNull(clock, "clock");
        this.worker = Validation.requireNonNull(worker, "worker");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Commit> transact(StoreScope scope, Mutation mutation) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(mutation, "mutation");
        return CompletableFuture.supplyAsync(() -> executeTransact(scope, mutation), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Snapshot> snapshot(StoreScope scope, Selector selector) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(selector, "selector");
        Validation.requireRange(selector.limit(), 1, ScopeChecks.MAX_PAGE_LIMIT, "selector.limit");
        return CompletableFuture.supplyAsync(() -> executeSnapshot(scope, selector), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<RunEvent>> readAfter(StoreScope scope, RunId stream, long seq, int limit) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(stream, "stream");
        Validation.requireNonNegative(seq, "seq");
        Validation.requireRange(limit, 1, ScopeChecks.MAX_PAGE_LIMIT, "limit");
        return CompletableFuture.supplyAsync(() -> executeReadAfter(scope, stream, seq, limit), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Optional<Commit>> proof(StoreScope scope, String mutationId) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireId(mutationId, "mutationId");
        return CompletableFuture.supplyAsync(() -> executeProof(scope, mutationId), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Lease> claim(StoreScope scope, RunId run, String owner, long expectedEpoch) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(run, "run");
        Validation.requireNonBlank(owner, "owner");
        Validation.requireNonNegative(expectedEpoch, "expectedEpoch");
        return CompletableFuture.supplyAsync(() -> executeClaim(scope, run, owner, expectedEpoch), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Lease> renew(StoreScope scope, Lease lease) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(lease, "lease");
        return CompletableFuture.supplyAsync(() -> executeRenew(scope, lease), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Optional<Lease>> currentLease(StoreScope scope, RunId run) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(run, "run");
        return CompletableFuture.supplyAsync(() -> executeCurrentLease(scope, run), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<StoreScope>> partitions(String app, Cursor after, int limit) {
        Validation.requireNonBlank(app, "app");
        Validation.requireNonNull(after, "after");
        Validation.requireRange(limit, 1, ScopeChecks.MAX_PAGE_LIMIT, "limit");
        return CompletableFuture.supplyAsync(() -> executePartitions(app, after, limit), worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Void> flush(StoreScope scope, long through) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNegative(through, "through");
        return CompletableFuture.runAsync(() -> {
            // In-memory store commits are already visible upon transact completion.
        }, worker);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int schemaVersion() {
        return StoreCodec.SCHEMA_VERSION;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Durability durability() {
        return Durability.EPHEMERAL;
    }

    /**
     * Registers a best-effort high-water mark notification hint for a run event stream.
     *
     * @param scope authenticated store scope
     * @param stream run event stream identifier
     * @param listener consumer receiving the latest committed sequence number
     * @return runnable that unregisters the listener
     */
    public Runnable addStreamListener(StoreScope scope, RunId stream, LongConsumer listener) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(stream, "stream");
        Validation.requireNonNull(listener, "listener");
        String key = streamListenerKey(ScopeChecks.partitionDigest(scope), stream);
        CopyOnWriteArrayList<LongConsumer> list =
                streamListeners.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(listener);
        return () -> list.remove(listener);
    }

    /**
     * Returns the current committed event stream bounds {@code [firstAvailable, lastAvailable]} for {@code stream}.
     *
     * @param scope authenticated store scope
     * @param stream run identifier
     * @return two-element array {@code [firstAvailable, lastAvailable]}
     */
    public long[] streamBounds(StoreScope scope, RunId stream) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        if (state == null) {
            return new long[] {0L, 0L};
        }
        synchronized (state) {
            List<RunEvent> list = state.eventStreams.get(stream);
            if (list == null || list.isEmpty()) {
                return new long[] {0L, 0L};
            }
            return new long[] {list.get(0).header().seq(), list.get(list.size() - 1).header().seq()};
        }
    }

    /**
     * Executes the serializable all-or-none transaction protocol for {@code scope}.
     *
     * @param scope authenticated partition scope
     * @param mutation the mutation to apply
     * @return resulting {@link Commit}
     */
    private Commit executeTransact(StoreScope scope, Mutation mutation) {
        prevalidateMutation(mutation);

        String logicalDigest = StoreCodec.computeMutationDigest(
                mutation.expected(), mutation.writes(), mutation.events());
        String effectiveDigest = Validation.sha256Hex(
                CanonicalJson.encodeStringArray(mutation.digest(), logicalDigest));

        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.computeIfAbsent(p, k -> new PartitionState());

        Map<RunId, Long> notifiedStreams = new LinkedHashMap<>();
        Commit commit;
        synchronized (state) {
            Instant now = clock.instant();

            SavedMutation prior = state.mutations.get(mutation.mutationId());
            if (prior != null) {
                if (prior.effectiveDigest().equals(effectiveDigest)) {
                    return prior.commit();
                }
                throw ScopeChecks.exception(
                        "IDEMPOTENCY_CONFLICT",
                        "Mutation ID reused with different content or digest",
                        false,
                        mutation.mutationId());
            }

            if (mutation.lease().isPresent()) {
                Lease claimed = mutation.lease().get();
                Lease current = state.leases.get(claimed.runId());
                if (current == null
                        || !current.owner().equals(claimed.owner())
                        || current.epoch() != claimed.epoch()
                        || !now.isBefore(current.expiresAt())) {
                    throw ScopeChecks.exception(
                            "FENCED",
                            "Lease is missing, expired, or superseded by a newer epoch",
                            false,
                            mutation.mutationId());
                }
            }

            for (Map.Entry<RowKey, Long> exp : mutation.expected().entrySet()) {
                long actual = state.rowHeads.getOrDefault(exp.getKey(), 0L);
                if (actual != exp.getValue()) {
                    throw ScopeChecks.exception(
                            "CONFLICT",
                            "Expected row revision mismatch for key " + exp.getKey().table() + "/" + exp.getKey().key(),
                            false,
                            mutation.mutationId());
                }
            }

            Map<RunId, Long> expectedNextSeq = new HashMap<>();
            for (RunEvent ev : mutation.events()) {
                if (state.eventIds.contains(ev.header().eventId())) {
                    throw ScopeChecks.exception(
                            "CONFLICT",
                            "Duplicate event identifier in partition",
                            false,
                            mutation.mutationId());
                }
                RunId streamId = ev.header().streamId();
                long expectedSeq = expectedNextSeq.computeIfAbsent(streamId, id -> {
                    List<RunEvent> existing = state.eventStreams.get(id);
                    return (existing == null || existing.isEmpty())
                            ? 1L
                            : Math.addExact(existing.get(existing.size() - 1).header().seq(), 1L);
                });
                if (ev.header().seq() != expectedSeq) {
                    throw ScopeChecks.exception(
                            "CONFLICT",
                            "Non-contiguous event sequence number",
                            false,
                            mutation.mutationId());
                }
                expectedNextSeq.put(streamId, Math.addExact(expectedSeq, 1L));
            }

            long watermark = Math.addExact(state.lastCommit, 1L);
            state.lastCommit = watermark;

            Map<RowKey, Long> revisions = new LinkedHashMap<>();
            for (Row write : mutation.writes()) {
                TreeMap<String, List<VersionedRow>> tableMap = state.tables.get(write.key().table());
                List<VersionedRow> history = tableMap.computeIfAbsent(write.key().key(), k -> new ArrayList<>());
                history.add(new VersionedRow(write, watermark));
                state.rowHeads.put(write.key(), write.revision());
                revisions.put(write.key(), write.revision());
            }

            for (RunEvent ev : mutation.events()) {
                RunId streamId = ev.header().streamId();
                List<RunEvent> stream = state.eventStreams.computeIfAbsent(streamId, k -> new ArrayList<>());
                stream.add(ev);
                state.eventIds.add(ev.header().eventId());
                notifiedStreams.put(streamId, ev.header().seq());
            }

            commit = new Commit(watermark, revisions, now);
            state.mutations.put(mutation.mutationId(), new SavedMutation(effectiveDigest, commit));
            registerPartition(scope, p);
        }

        for (Map.Entry<RunId, Long> entry : notifiedStreams.entrySet()) {
            notifyStreamListeners(p, entry.getKey(), entry.getValue());
        }
        return commit;
    }

    /**
     * Validates mutation size bounds, schema versions, revision increments, and JSON syntax before locking.
     *
     * @param mutation mutation to prevalidate
     */
    private void prevalidateMutation(Mutation mutation) {
        if (mutation.writes().size() > MAX_WRITES) {
            throw ScopeChecks.exception("LIMIT", "Mutation exceeds maximum 256 writes", false, mutation.mutationId());
        }
        if (mutation.events().size() > MAX_EVENTS) {
            throw ScopeChecks.exception("LIMIT", "Mutation exceeds maximum 256 events", false, mutation.mutationId());
        }
        long totalBytes = 0L;
        Set<RowKey> seenWriteKeys = new HashSet<>();
        for (Row row : mutation.writes()) {
            if (!seenWriteKeys.add(row.key())) {
                throw ScopeChecks.exception(
                        "INVALID_ARGUMENT", "Duplicate write key in mutation", false, mutation.mutationId());
            }
            if (row.schemaVersion() != StoreCodec.SCHEMA_VERSION) {
                throw ScopeChecks.exception(
                        "SCHEMA_UNSUPPORTED", "Unsupported row schema version", false, mutation.mutationId());
            }
            Long expectedRev = mutation.expected().get(row.key());
            if (expectedRev == null) {
                throw ScopeChecks.exception(
                        "INVALID_ARGUMENT", "Write key missing from expected revision map", false, mutation.mutationId());
            }
            long expectedNext;
            try {
                expectedNext = Math.addExact(expectedRev, 1L);
            } catch (ArithmeticException e) {
                throw ScopeChecks.exception("LIMIT", "Revision overflow", false, mutation.mutationId());
            }
            if (row.revision() != expectedNext) {
                throw ScopeChecks.exception(
                        "CONFLICT", "Write revision must equal expected revision plus one", false, mutation.mutationId());
            }
            if (row.canonicalJson().isPresent()) {
                String json = row.canonicalJson().get();
                int len = json.getBytes(StandardCharsets.UTF_8).length;
                if (len > MAX_ROW_BYTES) {
                    throw ScopeChecks.exception(
                            "LIMIT", "Row payload exceeds 1 MiB limit", false, mutation.mutationId());
                }
                try {
                    CanonicalJson.parseStrict(json, MAX_ROW_BYTES, StoreCodec.MAX_ROW_DEPTH);
                } catch (RuntimeException e) {
                    throw ScopeChecks.exception(
                            "INVALID_ARGUMENT", "Row canonicalJson failed strict JSON validation", false, mutation.mutationId());
                }
                totalBytes += len;
            }
        }
        Set<String> seenEventIds = new HashSet<>();
        for (RunEvent ev : mutation.events()) {
            if (ev.header().schemaVersion() != StoreCodec.SCHEMA_VERSION) {
                throw ScopeChecks.exception(
                        "SCHEMA_UNSUPPORTED", "Unsupported event schema version", false, mutation.mutationId());
            }
            if (!seenEventIds.add(ev.header().eventId())) {
                throw ScopeChecks.exception(
                        "INVALID_ARGUMENT", "Duplicate eventId inside mutation batch", false, mutation.mutationId());
            }
            String encodedEv = CanonicalJson.encode(StoreCodec.encodeRunEventMap(ev));
            totalBytes += encodedEv.getBytes(StandardCharsets.UTF_8).length;
        }
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw ScopeChecks.exception("LIMIT", "Combined mutation payload exceeds 8 MiB limit", false, mutation.mutationId());
        }
    }

    /**
     * Executes a watermark-consistent prefix snapshot scan over {@code selector}.
     *
     * @param scope authenticated partition scope
     * @param selector scan selector
     * @return immutable snapshot page
     */
    private Snapshot executeSnapshot(StoreScope scope, Selector selector) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        Instant now = clock.instant();
        if (state == null) {
            return new Snapshot(0L, List.of(), Optional.empty(), now);
        }
        synchronized (state) {
            now = clock.instant();
            long wm = selector.watermark() == 0L ? state.lastCommit : selector.watermark();
            TreeMap<String, List<VersionedRow>> tableMap = state.tables.get(selector.table());
            List<Row> result = new ArrayList<>();
            boolean hasMore = false;
            String prefix = selector.prefix();
            String after = selector.afterKey().orElse(null);

            for (Map.Entry<String, List<VersionedRow>> entry : tableMap.entrySet()) {
                String key = entry.getKey();
                if (!key.startsWith(prefix)) {
                    continue;
                }
                if (after != null && ScopeChecks.compareUtf8Unsigned(key, after) <= 0) {
                    continue;
                }
                VersionedRow latest = latestAtOrBefore(entry.getValue(), wm);
                if (latest == null) {
                    continue;
                }
                // Tombstone filtering happens strictly AFTER selecting the latest revision <= watermark.
                if (latest.row().canonicalJson().isEmpty()) {
                    continue;
                }
                if (result.size() < selector.limit()) {
                    result.add(latest.row());
                } else {
                    hasMore = true;
                    break;
                }
            }
            Optional<String> nextKey = (hasMore && !result.isEmpty())
                    ? Optional.of(result.get(result.size() - 1).key().key())
                    : Optional.empty();
            return new Snapshot(wm, result, nextKey, now);
        }
    }

    /**
     * Finds the latest versioned row whose watermark is less than or equal to {@code watermark}.
     *
     * @param history chronological row history ordered by ascending watermark
     * @param watermark target read watermark
     * @return latest matching versioned row, or {@code null} if none existed at {@code watermark}
     */
    private static VersionedRow latestAtOrBefore(List<VersionedRow> history, long watermark) {
        for (int i = history.size() - 1; i >= 0; i--) {
            VersionedRow vr = history.get(i);
            if (vr.watermark() <= watermark) {
                return vr;
            }
        }
        return null;
    }

    /**
     * Executes an event read strictly after {@code seq} up to {@code limit}.
     *
     * @param scope authenticated partition scope
     * @param stream run identifier
     * @param seq exclusive lower sequence bound
     * @param limit maximum number of events
     * @return page of committed events
     */
    private Page<RunEvent> executeReadAfter(StoreScope scope, RunId stream, long seq, int limit) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        if (state == null) {
            return new Page<>(List.of(), Optional.empty(), 0L);
        }
        synchronized (state) {
            List<RunEvent> events = state.eventStreams.get(stream);
            if (events == null || events.isEmpty()) {
                return new Page<>(List.of(), Optional.empty(), 0L);
            }
            long lastSeq = events.get(events.size() - 1).header().seq();
            List<RunEvent> page = new ArrayList<>();
            boolean hasMore = false;
            for (RunEvent ev : events) {
                if (ev.header().seq() <= seq) {
                    continue;
                }
                if (page.size() < limit) {
                    page.add(ev);
                } else {
                    hasMore = true;
                    break;
                }
            }
            Optional<Cursor> next = (hasMore && !page.isEmpty())
                    ? Optional.of(encodeSeqCursor(page.get(page.size() - 1).header().seq()))
                    : Optional.empty();
            return new Page<>(page, next, lastSeq);
        }
    }

    /**
     * Performs a read-only proof lookup by {@code mutationId}.
     *
     * @param scope authenticated partition scope
     * @param mutationId mutation identifier
     * @return original commit if committed, otherwise empty
     */
    private Optional<Commit> executeProof(StoreScope scope, String mutationId) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            SavedMutation saved = state.mutations.get(mutationId);
            return saved == null ? Optional.empty() : Optional.of(saved.commit());
        }
    }

    /**
     * Executes an atomic lease claim from epoch 0 (when absent) or from an expired epoch.
     *
     * @param scope authenticated partition scope
     * @param run run identifier
     * @param owner claiming worker identifier
     * @param expectedEpoch expected previous epoch (0 when absent)
     * @return newly issued {@link Lease}
     */
    private Lease executeClaim(StoreScope scope, RunId run, String owner, long expectedEpoch) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.computeIfAbsent(p, k -> new PartitionState());
        synchronized (state) {
            Instant now = clock.instant();
            Lease existing = state.leases.get(run);
            if (existing == null) {
                if (expectedEpoch != 0L) {
                    throw ScopeChecks.exception(
                            "CONFLICT", "No existing lease; expectedEpoch must be 0", false, run.value());
                }
                Lease issued = new Lease(run, owner, 1L, now.plus(LEASE_TTL));
                state.leases.put(run, issued);
                registerPartition(scope, p);
                return issued;
            }
            if (now.isBefore(existing.expiresAt())) {
                throw ScopeChecks.exception(
                        "CONFLICT", "Active lease has not expired yet", false, run.value());
            }
            if (expectedEpoch != existing.epoch()) {
                throw ScopeChecks.exception(
                        "CONFLICT", "Lease expectedEpoch does not match observed epoch", false, run.value());
            }
            long nextEpoch = Math.addExact(existing.epoch(), 1L);
            Lease issued = new Lease(run, owner, nextEpoch, now.plus(LEASE_TTL));
            state.leases.put(run, issued);
            registerPartition(scope, p);
            return issued;
        }
    }

    /**
     * Executes an atomic lease renewal extending TTL by 30 seconds against store time.
     *
     * @param scope authenticated partition scope
     * @param lease lease to renew
     * @return renewed {@link Lease}
     */
    private Lease executeRenew(StoreScope scope, Lease lease) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        if (state == null) {
            throw ScopeChecks.exception("FENCED", "Partition has no active lease", false, lease.runId().value());
        }
        synchronized (state) {
            Instant now = clock.instant();
            Lease existing = state.leases.get(lease.runId());
            if (existing == null
                    || !existing.owner().equals(lease.owner())
                    || existing.epoch() != lease.epoch()
                    || !now.isBefore(existing.expiresAt())) {
                throw ScopeChecks.exception(
                        "FENCED", "Lease renewal rejected because lease is stale or expired", false, lease.runId().value());
            }
            Lease renewed = new Lease(existing.runId(), existing.owner(), existing.epoch(), now.plus(LEASE_TTL));
            state.leases.put(lease.runId(), renewed);
            return renewed;
        }
    }

    /**
     * Reads the last issued lease for {@code run} without modifying store state.
     *
     * @param scope authenticated partition scope
     * @param run run identifier
     * @return optional last issued lease (even if expired)
     */
    private Optional<Lease> executeCurrentLease(StoreScope scope, RunId run) {
        String p = ScopeChecks.partitionDigest(scope);
        PartitionState state = partitions.get(p);
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            return Optional.ofNullable(state.leases.get(run));
        }
    }

    /**
     * Enumerates registered partitions for {@code app} in ascending partition digest order.
     *
     * @param app application name
     * @param after exclusive cursor (empty for first page)
     * @param limit page size (1..200)
     * @return page of {@link StoreScope}
     */
    private Page<StoreScope> executePartitions(String app, Cursor after, int limit) {
        ConcurrentSkipListMap<String, StoreScope> map = appRegistry.get(app);
        if (map == null || map.isEmpty()) {
            return new Page<>(List.of(), Optional.empty(), 0L);
        }
        String afterDigest = after.value().isEmpty() ? null : decodePartitionCursor(after, app);
        List<StoreScope> items = new ArrayList<>();
        String lastDigest = null;
        boolean hasMore = false;
        Map<String, StoreScope> tail = afterDigest == null ? map : map.tailMap(afterDigest, false);
        for (Map.Entry<String, StoreScope> entry : tail.entrySet()) {
            if (items.size() < limit) {
                items.add(entry.getValue());
                lastDigest = entry.getKey();
            } else {
                hasMore = true;
                break;
            }
        }
        Optional<Cursor> next = (hasMore && lastDigest != null)
                ? Optional.of(encodePartitionCursor(lastDigest))
                : Optional.empty();
        return new Page<>(items, next, map.size());
    }

    /**
     * Registers {@code scope} under its application partition index.
     *
     * @param scope store scope
     * @param partitionDigest partition digest {@code P}
     */
    private void registerPartition(StoreScope scope, String partitionDigest) {
        appRegistry.computeIfAbsent(scope.app(), k -> new ConcurrentSkipListMap<>())
                .putIfAbsent(partitionDigest, scope);
    }

    /**
     * Notifies registered listeners about a new committed event sequence number.
     *
     * @param partitionDigest partition digest
     * @param runId run identifier
     * @param seq committed high-water mark
     */
    private void notifyStreamListeners(String partitionDigest, RunId runId, long seq) {
        CopyOnWriteArrayList<LongConsumer> list = streamListeners.get(streamListenerKey(partitionDigest, runId));
        if (list != null) {
            for (LongConsumer listener : list) {
                try {
                    listener.accept(seq);
                } catch (RuntimeException ignored) {
                    // Hint listeners must never break store commits.
                }
            }
        }
    }

    /**
     * Builds the internal listener map key for a partition and run stream.
     *
     * @param partitionDigest partition digest
     * @param runId run identifier
     * @return composite key
     */
    private static String streamListenerKey(String partitionDigest, RunId runId) {
        return partitionDigest + ":" + runId.value();
    }

    /**
     * Encodes a partition hash cursor token.
     *
     * @param partitionDigest 64-character hex partition digest
     * @return opaque base64url cursor
     */
    private static Cursor encodePartitionCursor(String partitionDigest) {
        return new Cursor(B64_ENC.encodeToString(("p:" + partitionDigest).getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Decodes a partition hash cursor token.
     *
     * @param cursor caller cursor
     * @param app application identifier for error diagnostics
     * @return decoded 64-character partition digest
     */
    private static String decodePartitionCursor(Cursor cursor, String app) {
        try {
            String decoded = new String(B64_DEC.decode(cursor.value()), StandardCharsets.UTF_8);
            if (!decoded.startsWith("p:")) {
                throw ScopeChecks.exception("INVALID_ARGUMENT", "Malformed partition cursor", false, app);
            }
            return Validation.requireSha256(decoded.substring(2), "partitionCursor");
        } catch (IllegalArgumentException e) {
            throw ScopeChecks.exception("INVALID_ARGUMENT", "Malformed partition cursor", false, app);
        }
    }

    /**
     * Encodes a stream sequence continuation cursor for {@link #readAfter}.
     *
     * @param seq exclusive sequence number
     * @return opaque base64url cursor
     */
    private static Cursor encodeSeqCursor(long seq) {
        return new Cursor(B64_ENC.encodeToString(("s:" + seq).getBytes(StandardCharsets.UTF_8)));
    }

    /** Versioned row entry pairing an immutable {@link Row} with its commit watermark. */
    private record VersionedRow(Row row, long watermark) {}

    /** Saved mutation deduplication entry pairing the effective digest with its committed result. */
    private record SavedMutation(String effectiveDigest, Commit commit) {}

    /** Per-partition serializable state synchronized on the partition monitor. */
    private static final class PartitionState {
        private long lastCommit;
        private final EnumMap<Table, TreeMap<String, List<VersionedRow>>> tables = new EnumMap<>(Table.class);
        private final Map<RowKey, Long> rowHeads = new HashMap<>();
        private final Map<String, SavedMutation> mutations = new HashMap<>();
        private final Map<RunId, List<RunEvent>> eventStreams = new HashMap<>();
        private final Set<String> eventIds = new HashSet<>();
        private final Map<RunId, Lease> leases = new HashMap<>();

        /** Initializes empty tables and commit watermark zero. */
        private PartitionState() {
            this.lastCommit = 0L;
            for (Table t : Table.values()) {
                tables.put(t, new TreeMap<>(ScopeChecks::compareUtf8Unsigned));
            }
        }
    }
}
