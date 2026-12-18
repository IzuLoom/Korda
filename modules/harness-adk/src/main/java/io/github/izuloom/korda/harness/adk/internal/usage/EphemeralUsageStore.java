package io.github.izuloom.korda.harness.adk.internal.usage;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.StoreCommit;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.UsageStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Per-harness ephemeral in-memory {@link UsageStore} used exclusively when
 * {@link io.github.izuloom.korda.harness.adk.HarnessBuilder#ephemeral()} is selected.
 *
 * <p>Enforces duplicate-before-CAS on {@code (partition, sourceId)}, contiguous sequence CAS,
 * ordered page reads in {@code (after, through]}, and monotonic contiguous ACK CAS.</p>
 */
public final class EphemeralUsageStore implements UsageStore {
    private final Map<String, PartitionState> partitions = new HashMap<>();

    /** Constructs a fresh ephemeral usage store. */
    public EphemeralUsageStore() {}

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<StoreHead> head(String partition) {
        AdkChecks.requireNonBlank(partition, "partition");
        PartitionState ps = partitions.computeIfAbsent(partition, k -> new PartitionState());
        return CompletableFuture.completedFuture(new StoreHead(1, false, ps.committed, ps.acknowledged));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<StoreCommit> append(
            String partition, long expectedSeq, StoreEntry entry) {
        AdkChecks.requireNonBlank(partition, "partition");
        AdkChecks.requireNonNegative(expectedSeq, "expectedSeq");
        AdkChecks.requireNonNull(entry, "entry");
        String traceId = AdkChecks.randomTraceId();
        PartitionState ps = partitions.computeIfAbsent(partition, k -> new PartitionState());

        StoreEntry prior = ps.bySourceId.get(entry.sourceId());
        if (prior != null) {
            if (prior.sourceDigest().equals(entry.sourceDigest())) {
                return CompletableFuture.completedFuture(
                        new StoreCommit(true, prior.seq(), prior.factId(), prior.revision()));
            }
            String code = entry.correction().isPresent() ? "REVISION_CONFLICT" : "OBSERVATION_CONFLICT";
            return CompletableFuture.failedFuture(
                    AdkChecks.failure(code, "Duplicate sourceId with divergent digest", false, traceId));
        }
        if (ps.committed != expectedSeq || entry.seq() != Math.addExact(expectedSeq, 1L)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("STORE_CONFLICT", "UsageStore sequence CAS mismatch", true, traceId));
        }
        ps.entries.put(entry.seq(), entry);
        ps.bySourceId.put(entry.sourceId(), entry);
        ps.committed = entry.seq();
        return CompletableFuture.completedFuture(
                new StoreCommit(false, entry.seq(), entry.factId(), entry.revision()));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<List<StoreEntry>> read(
            String partition, long after, long through, int limit) {
        AdkChecks.requireNonBlank(partition, "partition");
        String traceId = AdkChecks.randomTraceId();
        PartitionState ps = partitions.computeIfAbsent(partition, k -> new PartitionState());
        if (after < 0 || through < after || through > ps.committed || limit < 1 || limit > 200) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "Invalid UsageStore read bounds", false, traceId));
        }
        List<StoreEntry> out = new ArrayList<>();
        for (long s = after + 1L; s <= through && out.size() < limit; s++) {
            StoreEntry e = ps.entries.get(s);
            if (e == null) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("STORE_GAP", "Missing usage sequence " + s, false, traceId));
            }
            out.add(e);
        }
        return CompletableFuture.completedFuture(List.copyOf(out));
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Long> acknowledge(
            String partition, long expectedAck, long through) {
        AdkChecks.requireNonBlank(partition, "partition");
        String traceId = AdkChecks.randomTraceId();
        PartitionState ps = partitions.computeIfAbsent(partition, k -> new PartitionState());
        if (expectedAck != ps.acknowledged || through < expectedAck || through > ps.committed) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("STORE_CONFLICT", "Invalid ACK CAS watermark", false, traceId));
        }
        ps.acknowledged = through;
        return CompletableFuture.completedFuture(ps.acknowledged);
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletionStage<Void> flush(String partition, long through) {
        AdkChecks.requireNonBlank(partition, "partition");
        PartitionState ps = partitions.computeIfAbsent(partition, k -> new PartitionState());
        if (through < 0 || through > ps.committed) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("STORE_CONFLICT", "Flush watermark exceeds committed", false, AdkChecks.randomTraceId()));
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Per-partition mutable storage state guarded by the store monitor. */
    private static final class PartitionState {
        long committed;
        long acknowledged;
        final TreeMap<Long, StoreEntry> entries = new TreeMap<>();
        final Map<String, StoreEntry> bySourceId = new HashMap<>();
    }
}
