package io.github.izuloom.korda.harness;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Trusted partitioned persistence SPI backing sessions, branches, messages, runs, approvals, checkpoints, and events.
 *
 * <p>All rows and event streams are strictly partitioned by {@link StoreScope} (namespace, subject, app).
 * Transactions apply expected-revision checks, lease fencing, row writes, and run events all-or-none.
 * The host owns underlying connections and storage resources.
 */
public interface RunStore {
    /**
     * Atomically validates expected revisions and any active lease, then commits row writes and run events.
     *
     * @param scope trusted partition scope isolating namespace, subject, and application
     * @param mutation atomic mutation batch carrying idempotency ID, digest, CAS expectations, lease, writes, and events
     * @return stage completing with the committed {@link Commit}, or failing on conflict or storage error
     */
    CompletionStage<Commit> transact(StoreScope scope, Mutation mutation);

    /**
     * Scans immutable rows in deterministic {@code (table, key)} order at a consistent commit watermark.
     *
     * @param scope trusted partition scope
     * @param selector table, key prefix, exclusive lower bound, watermark, and bounded limit {@code [1, 200]}
     * @return stage completing with a consistent {@link Snapshot} of matching rows
     */
    CompletionStage<Snapshot> snapshot(StoreScope scope, Selector selector);

    /**
     * Reads durable {@link RunEvent} records for {@code stream} strictly after {@code seq}.
     *
     * @param scope trusted partition scope
     * @param stream run identifier naming the event stream
     * @param seq nonnegative exclusive lower sequence bound; {@code 0} starts at sequence {@code 1}
     * @param limit maximum number of events to return, within {@code [1, 200]}
     * @return stage completing with a {@link Page} of ordered run events
     */
    CompletionStage<Page<RunEvent>> readAfter(StoreScope scope, RunId stream, long seq, int limit);

    /**
     * Looks up the original committed watermark, revisions, and commit time for a previously applied mutation ID.
     *
     * @param scope trusted partition scope
     * @param mutationId non-blank idempotent mutation identifier
     * @return stage completing with the original {@link Commit} if present, or empty if absent
     */
    CompletionStage<Optional<Commit>> proof(StoreScope scope, String mutationId);

    /**
     * Atomically claims exclusive writer ownership of {@code run}, issuing epoch {@code 1} from {@code 0}
     * or incrementing an expired epoch.
     *
     * @param scope trusted partition scope
     * @param run run identifier to fence
     * @param owner non-blank caller/worker owner identifier
     * @param expectedEpoch nonnegative epoch expected by the caller ({@code 0} for initial claim)
     * @return stage completing with the newly granted {@link Lease}, or failing with conflict if contested
     */
    CompletionStage<Lease> claim(StoreScope scope, RunId run, String owner, long expectedEpoch);

    /**
     * Atomically extends the expiry of an active {@link Lease} while preserving its epoch and owner.
     *
     * @param scope trusted partition scope
     * @param lease currently held lease to renew
     * @return stage completing with the renewed {@link Lease}, or failing with conflict if lost or expired
     */
    CompletionStage<Lease> renew(StoreScope scope, Lease lease);

    /**
     * Reads the last issued {@link Lease} record for {@code run}, even if expired, or empty before the first claim.
     *
     * @param scope trusted partition scope
     * @param run run identifier
     * @return stage completing with the latest {@link Lease} if any exists, otherwise empty
     */
    CompletionStage<Optional<Lease>> currentLease(StoreScope scope, RunId run);

    /**
     * Enumerates authenticated store partitions registered for {@code app} in stable partition-hash order.
     *
     * @param app non-blank application identifier
     * @param after empty cursor for the first page, or a continuation cursor issued by this store
     * @param limit maximum number of partitions to return, within {@code [1, 200]}
     * @return stage completing with a {@link Page} of {@link StoreScope} partitions
     */
    CompletionStage<Page<StoreScope>> partitions(String app, Cursor after, int limit);

    /**
     * Waits for durable local persistence of all commits in {@code scope} through the given commit watermark.
     *
     * @param scope trusted partition scope
     * @param through nonnegative commit watermark to make durable
     * @return stage completing once writes through {@code through} are durable
     */
    CompletionStage<Void> flush(StoreScope scope, long through);

    /**
     * Returns the schema version supported by this store implementation.
     *
     * @return nonnegative store schema version (schema {@code 1} is required for durable recovery)
     */
    int schemaVersion();

    /**
     * Returns the durability guarantee provided by this store implementation.
     *
     * @return {@link Durability#DURABLE} or {@link Durability#EPHEMERAL}
     */
    Durability durability();
}
