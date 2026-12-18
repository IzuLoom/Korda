package io.github.izuloom.korda.harness.adk.internal.usage;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.UsageStore;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Trusted host projector draining committed {@link UsageStore} entries past
 * {@link StoreHead#acknowledged()} into durable run projections and advancing contiguous store ACK
 * strictly independently from read-side observers (UA-R03).
 *
 * <p>Uses {@code usage/<factId>/<revision>} for definitive revisions ({@code revision >= 1}) and
 * {@code usage/<factId>/seq/<entrySeq>} for provisional or coverage-only changes
 * ({@code revision == 0}) so revision-zero updates never collide with or overwrite authoritative
 * terminal proofs. Eventless corroborations validate their entry and advance ACK without emitting
 * a duplicate projection. Authorization failures halt ACK at the failing ordinal while leaving
 * capture of subsequent usage observations intact.</p>
 */
public final class UsageProjection {
    private final String partition;
    private final UsageStore store;
    private final Function<ProjectedRecord, CompletionStage<Void>> runProjector;

    /**
     * Immutable projection descriptor handed to the host run projector.
     *
     * @param receiptKey unique outbox receipt key ({@code usage/<factId>/<rev>} or {@code usage/<factId>/seq/<seq>})
     * @param entry committed {@link StoreEntry} from the usage store
     */
    public record ProjectedRecord(String receiptKey, StoreEntry entry) {}

    /**
     * Constructs a durable usage projector.
     *
     * @param partition opaque usage partition identifier
     * @param store borrowed {@link UsageStore}
     * @param runProjector trusted callback applying one visible usage event to the run store
     */
    public UsageProjection(
            String partition,
            UsageStore store,
            Function<ProjectedRecord, CompletionStage<Void>> runProjector) {
        this.partition = AdkChecks.requireNonBlank(partition, "partition");
        this.store = AdkChecks.requireNonNull(store, "store");
        this.runProjector = AdkChecks.requireNonNull(runProjector, "runProjector");
    }

    /**
     * Computes the deterministic run-outbox receipt key for {@code entry}.
     *
     * @param entry committed store entry
     * @return {@code usage/<factId>/<revision>} for definitive facts, or
     *     {@code usage/<factId>/seq/<seq>} for provisional/coverage-only entries
     */
    public static String receiptKeyFor(StoreEntry entry) {
        AdkChecks.requireNonNull(entry, "entry");
        if (entry.revision() >= 1L) {
            return "usage/" + entry.factId().value() + "/" + entry.revision();
        }
        return "usage/" + entry.factId().value() + "/seq/" + entry.seq();
    }

    /**
     * Drains all contiguous unacknowledged entries from {@link StoreHead#acknowledged()} through
     * {@link StoreHead#committed()}, projecting visible events via {@code runProjector}, skipping
     * eventless corroborations, and advancing store ACK strictly per contiguous processed ordinal.
     *
     * @return stage completing with the final acknowledged watermark reached
     */
    public CompletionStage<Long> drainContiguous() {
        return store.head(partition).thenCompose(head -> drainBatch(head.acknowledged(), head.committed()));
    }

    /** Recursively reads and processes pages in {@code (currentAck, committed]}. */
    private CompletionStage<Long> drainBatch(long currentAck, long committed) {
        if (currentAck >= committed) {
            return CompletableFuture.completedFuture(currentAck);
        }
        int limit = (int) Math.min(200L, committed - currentAck);
        return store.read(partition, currentAck, committed, limit)
                .thenCompose(entries -> processSequential(entries, 0, currentAck, committed));
    }

    /** Processes one page sequentially so ACK never advances past an unprojected or denied entry. */
    private CompletionStage<Long> processSequential(
            List<StoreEntry> entries, int idx, long currentAck, long committed) {
        if (idx >= entries.size()) {
            return currentAck < committed
                    ? drainBatch(currentAck, committed)
                    : CompletableFuture.completedFuture(currentAck);
        }
        StoreEntry entry = entries.get(idx);
        long expectedNext = Math.addExact(currentAck, 1L);
        if (entry.seq() != expectedNext) {
            return CompletableFuture.failedFuture(AdkChecks.failure(
                    "STORE_GAP", "Non-contiguous UsageStore sequence " + entry.seq(), false, AdkChecks.randomTraceId()));
        }
        CompletionStage<Void> step;
        if (entry.event().isPresent()) {
            step = runProjector.apply(new ProjectedRecord(receiptKeyFor(entry), entry));
        } else {
            // Eventless corroboration: no public run projection, advance ACK only.
            step = CompletableFuture.completedFuture(null);
        }
        return step.thenCompose(ignored -> store.acknowledge(partition, currentAck, entry.seq()))
                .thenCompose(newAck -> processSequential(entries, idx + 1, newAck, committed));
    }
}
