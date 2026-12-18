package io.github.izuloom.korda.execution;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Synchronous durable transactional execution journal port providing atomic reservation,
 * fenced CAS state and event commits, immutable initial receipt reads, bounded keyset pagination
 * for recovery and outbox sweeps, and recipient-scoped cursor management.
 */
public interface ExecutionJournal {
    /**
     * Atomically enforces execution ID and scoped replay-key uniqueness, queue capacity, and
     * single-use grant consumption, committing a new {@link Phase#QUEUED} reservation or returning
     * an exact authorized duplicate.
     *
     * @param spec immutable approved execution specification
     * @param plan verified host-issued approval grant
     * @param ctx trusted caller context
     * @return {@link Reservation} indicating newly created or existing snapshot
     */
    Reservation reserve(ExecutionSpec spec, ApprovedPlan plan, CallContext ctx);

    /**
     * Loads the latest committed {@link ExecutionSnapshot} for {@code id}.
     *
     * @param id target execution identifier
     * @return committed snapshot
     */
    ExecutionSnapshot load(ExecutionId id);

    /**
     * Reads the immutable revision-1 terminal {@link ExecutionReceipt} under current authority in
     * {@code ctx}, returning empty for known nonterminal work and failing with {@code NOT_FOUND}
     * for retired bodies or {@code INTEGRITY_FAILURE} if a committed revision-1 body is missing.
     *
     * @param id target execution identifier
     * @param ctx trusted caller context
     * @return optional immutable revision-1 receipt
     */
    Optional<ExecutionReceipt> initialReceipt(ExecutionId id, CallContext ctx);

    /**
     * Atomically commits {@code next} (incrementing revision by 1 under matching owner epoch) along
     * with contiguous {@code events} and, for {@link Phase#RECORDED}, the outbox entry.
     *
     * @param expectedRevision expected current journal revision
     * @param next next durable runtime row with revision {@code expectedRevision + 1}
     * @param events contiguous events appended in the same transaction
     * @return {@code true} if CAS committed; {@code false} if revision or owner epoch changed
     */
    boolean commit(long expectedRevision, RuntimeRow next, List<ExecutionEvent> events);

    /**
     * Returns one bounded keyset page ({@code limit} 1..256) of nonterminal or unconfirmed-cleanup
     * execution snapshots in strictly increasing reservation ordinal order up to a fixed sweep
     * ceiling.
     *
     * @param continuation empty to start a new finite pass, or the prior page's continuation token
     * @param limit maximum items to return ({@code 1..256})
     * @return keyset {@link JournalPage} of pending snapshots
     */
    JournalPage<ExecutionSnapshot> pending(Optional<String> continuation, int limit);

    /**
     * Validates both {@code floor} and {@code after} under current authority in {@code ctx} and
     * returns up to {@code limit} (1..256) contiguous events strictly after their resolved maximum
     * sequence in one consistent read.
     *
     * @param id target execution identifier
     * @param floor immutable lower-bound replay floor cursor
     * @param after caller-requested position cursor
     * @param limit maximum events to return ({@code 1..256})
     * @param ctx trusted caller context
     * @return consistent {@link EventPage}
     */
    EventPage events(ExecutionId id, Cursor floor, Cursor after, int limit, CallContext ctx);

    /**
     * Returns one bounded keyset page ({@code limit} 1..256) of due unacknowledged receipt stream
     * heads in strictly increasing receipt insertion ordinal order up to a fixed sweep ceiling.
     *
     * @param continuation empty to start a new finite pass, or the prior page's continuation token
     * @param limit maximum items to return ({@code 1..256})
     * @return keyset {@link JournalPage} of due receipt attempts
     */
    JournalPage<ReceiptAttempt> outbox(Optional<String> continuation, int limit);

    /**
     * Atomically increments the failure attempt count and schedules the next send time using
     * store time plus {@code delay} (1000..60000 ms) if the receipt is still unacknowledged at
     * {@code expectedAttempts}.
     *
     * @param receiptId receipt identifier
     * @param revision receipt revision
     * @param expectedAttempts expected nonnegative prior attempt count
     * @param delay whole-millisecond backoff delay ({@code 1000..60000} ms)
     * @return {@code true} if deferred; {@code false} if stale attempt count or already acknowledged
     */
    boolean defer(String receiptId, long revision, long expectedAttempts, Duration delay);

    /**
     * Idempotently records durable authenticated receiver acknowledgement for the exact receipt
     * revision, failing if the identity is unknown.
     *
     * @param receiptId receipt identifier
     * @param revision receipt revision
     */
    void ack(String receiptId, long revision);

    /**
     * Loads the privileged durable {@link RuntimeRow} for {@code id}.
     *
     * @param id target execution identifier
     * @return current committed {@link RuntimeRow}
     */
    RuntimeRow row(ExecutionId id);

    /**
     * Acquires or renews a host ownership lease until {@code until} under CAS against
     * {@code expectedRevision} and store time, advancing epoch on takeover and returning empty on
     * CAS loss.
     *
     * @param id target execution identifier
     * @param expectedRevision expected current journal revision
     * @param owner claiming host owner identifier
     * @param until requested lease expiry instant in whole milliseconds
     * @return updated {@link RuntimeRow} if claim succeeded, otherwise empty
     */
    Optional<RuntimeRow> claim(ExecutionId id, long expectedRevision, String owner, Instant until);

    /**
     * Mints an authorized recipient-scoped opaque {@link Cursor} positioned at retained sequence
     * {@code seq} ({@code 0} before the first event).
     *
     * @param id target execution identifier
     * @param seq retained nonnegative sequence number
     * @param ctx trusted caller context
     * @return minted opaque {@link Cursor}
     */
    Cursor cursor(ExecutionId id, long seq, CallContext ctx);
}
