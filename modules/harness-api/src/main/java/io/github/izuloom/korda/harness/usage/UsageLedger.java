package io.github.izuloom.korda.harness.usage;

import java.util.concurrent.CompletionStage;

/**
 * Partition-scoped usage ledger exposing separate read ({@link UsageService}) and trusted write
 * ({@link UsageSink}) facets alongside recovery and durability lifecycle operations.
 *
 * <p>{@link #recover()} validates the committed store prefix and rebuilds projections before new
 * writes are admitted. {@link #flush()} waits for local durability through the captured head.
 * {@link #close()} is idempotent, rejects subsequent operations, and never closes borrowed host
 * resources.</p>
 */
public interface UsageLedger extends AutoCloseable {
    /**
     * Returns the read-only query and watch service backed by this ledger.
     *
     * @return the scoped {@link UsageService}
     */
    UsageService service();

    /**
     * Returns the trusted write-side sink backed by this ledger.
     *
     * @return the trusted {@link UsageSink}
     */
    UsageSink sink();

    /**
     * Validates the partition head and committed prefix and rebuilds all in-memory projections.
     *
     * @return stage completing when recovery finishes and the ledger is ready for writes
     */
    CompletionStage<Void> recover();

    /**
     * Captures the current committed head and waits for local store durability through that watermark.
     *
     * @return stage completing when local durability is confirmed
     */
    CompletionStage<Void> flush();

    /**
     * Seals admission, cancels active watch deliveries, and closes ledger-owned state idempotently
     * without closing the borrowed store, clock, or executor.
     */
    @Override
    void close();
}
