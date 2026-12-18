package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.Page;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Trusted host-owned durable session journal SPI backing isolated ADK session state, encrypted
 * event envelopes, transactional outbox projections, key rotation, and bounded garbage collection.
 *
 * <p>Host implementations remain storage-independent at this boundary and share transactional
 * writer-lease authority with {@link io.github.izuloom.korda.harness.RunStore} in
 * {@link Durability#DURABLE} mode. All bounded queries ({@link #pending}, {@link #rewrap},
 * {@link #sweep}, {@link #readAfter}) enforce limits within {@code [1, 200]}. Journal operations
 * report failures as {@link io.github.izuloom.korda.harness.HarnessException} with stable error
 * codes.</p>
 */
public interface SessionJournal {

    /**
     * Synchronously snapshots {@code plaintext}, encrypts it under a fresh per-object key bound to
     * {@code slot}, and durably reserves one immutable {@code STAGED} object without advancing the
     * visible session head.
     *
     * @param slot destination session, role, sequence, and source event binding
     * @param plaintext owned payload bytes ({@code 1..4194304}); caller closes immediately after return
     * @return stage completing with the immutable {@link ProtectedValue} descriptor
     */
    CompletionStage<ProtectedValue> stage(JournalSlot slot, JournalBytes plaintext);

    /**
     * Authenticates and decrypts a committed {@code LIVE} protected object matching {@code slot}
     * and {@code value}, returning an owned {@link JournalBytes} handle that the caller must close.
     *
     * @param slot expected session, role, sequence, and source event binding
     * @param value committed protected value descriptor to authenticate
     * @return stage completing with owned plaintext bytes, or failing closed with zero bytes leaked
     */
    CompletionStage<JournalBytes> open(JournalSlot slot, ProtectedValue value);

    /**
     * Lists up to {@code limit} ({@code 1..200}) unacknowledged outbox projections for {@code key}
     * in strictly increasing sequence order.
     *
     * @param key durable session identity key
     * @param limit maximum projections to return, in {@code [1, 200]}
     * @return stage completing with ordered unacknowledged {@link Projection} entries
     */
    CompletionStage<List<Projection>> pending(JournalKey key, int limit);

    /**
     * Contiguously acknowledges a projected outbox entry after verifying its {@code RunStore}
     * receipt digest and committed run watermark.
     *
     * @param key durable session identity key
     * @param outboxId deterministic outbox identifier to acknowledge
     * @param digest lowercase 64-character SHA-256 source event digest
     * @param runWatermark committed {@code RunStore} watermark covering the receipt
     * @return stage completing once the acknowledgment is durably recorded
     */
    CompletionStage<Void> acknowledge(JournalKey key, String outboxId, String digest, long runWatermark);

    /**
     * Rotates only the host wrapping key from {@code fromWrappingKey} to {@code toWrappingKey} for
     * up to {@code limit} ({@code 1..200}) live or staged objects in ascending {@code objectRef}
     * order without mutating logical {@code keyVersion}, ciphertext, digests, or head revision.
     *
     * @param key durable session identity key
     * @param fromWrappingKey prior decrypt-only wrapping key identifier
     * @param toWrappingKey distinct active replacement wrapping key identifier
     * @param limit maximum objects to rewrap in one batch, in {@code [1, 200]}
     * @return stage completing with the count of objects rewrapped by CAS winners
     */
    CompletionStage<Integer> rewrap(JournalKey key, String fromWrappingKey, String toWrappingKey, int limit);

    /**
     * Reclaims up to {@code limit} ({@code 1..200}) eligible orphaned staged objects (age
     * {@code >= 3600000 ms}) or revoked objects of tombstoned sessions cleared of retention holds
     * using authoritative database time without advancing visible session revision.
     *
     * @param key durable session identity key
     * @param limit maximum eligible objects to reclaim in one batch, in {@code [1, 200]}
     * @return stage completing with the count of reclaimed objects
     */
    CompletionStage<Integer> sweep(JournalKey key, int limit);

    /**
     * Returns the supported journal schema version ({@code 1} for v1).
     *
     * @return positive schema version number
     */
    int schemaVersion();

    /**
     * Returns the durability guarantee provided by this journal implementation.
     *
     * @return {@link Durability#DURABLE} or {@link Durability#EPHEMERAL}
     */
    Durability durability();

    /**
     * Atomically promotes the staged seed object at sequence {@code 0} and inserts the session head
     * at revision {@code 0} with {@code prefixDigest == SHA-256(empty)}.
     *
     * @param initial initial session image at {@code revision == 0}, {@code lastSeq == 0}, {@code deleted == false}
     * @return stage completing with the created (or identically replayed rev-0) {@link SessionImage}
     */
    CompletionStage<SessionImage> create(SessionImage initial);

    /**
     * Reads the current {@link SessionImage} for {@code key}, returning {@link Optional#empty()}
     * when missing, tombstoned, or unauthorized.
     *
     * @param key durable session identity key
     * @return stage completing with the authorized live session image, or empty
     */
    CompletionStage<Optional<SessionImage>> get(JournalKey key);

    /**
     * Lists authorized live {@link SessionImage} heads for {@code (namespace, app, userRef)},
     * filtering authorization and tombstones before keyset pagination by {@code cursor}.
     *
     * @param namespace non-blank tenant/authority namespace
     * @param app non-blank application identifier
     * @param userRef non-blank opaque user reference
     * @param cursor opaque HNS pagination cursor (empty for the first page)
     * @return stage completing with one page of authorized live session images
     */
    CompletionStage<Page<SessionImage>> list(String namespace, String app, String userRef, Cursor cursor);

    /**
     * Atomically deduplicates by {@code (key, eventId)}, validates writer lease fencing, promotes
     * staged objects to {@code LIVE}, appends the event and pending outbox projection, and advances
     * head revision and sequence by compare-and-set.
     *
     * @param change fenced append request with expected revision and staged object references
     * @return stage completing with the {@link JournalCommit} receipt
     */
    CompletionStage<JournalCommit> append(JournalAppend change);

    /**
     * Reads committed {@link JournalEvent} records strictly after {@code seq} through the fixed
     * committed upper bound {@code through} in ascending sequence order, bounded by {@code limit}.
     *
     * @param key durable session identity key
     * @param seq nonnegative exclusive lower sequence bound
     * @param through inclusive committed upper sequence bound ({@code seq <= through <= head.lastSeq})
     * @param limit maximum events to return, in {@code [1, 200]}
     * @return stage completing with contiguous ordered {@link JournalEvent} records
     */
    CompletionStage<List<JournalEvent>> readAfter(JournalKey key, long seq, long through, int limit);

    /**
     * Atomically tombstones the session head under a non-reusable administrative deletion epoch,
     * advancing head revision without advancing sequence, revoking all objects, and invalidating
     * open cursors.
     *
     * @param key durable session identity key
     * @param expectedRevision expected current head revision
     * @param epoch non-reusable administrative deletion epoch validated against authority
     * @return stage completing with the tombstone {@link JournalCommit}
     */
    CompletionStage<JournalCommit> delete(JournalKey key, long expectedRevision, long epoch);

    /**
     * Waits until local journal persistence covers committed sequence {@code through}.
     *
     * @param key durable session identity key
     * @param through nonnegative committed sequence watermark to flush
     * @return stage completing once local durability through {@code through} is confirmed
     */
    CompletionStage<Void> flush(JournalKey key, long through);
}
