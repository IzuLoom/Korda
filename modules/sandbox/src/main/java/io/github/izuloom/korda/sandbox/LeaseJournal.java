package io.github.izuloom.korda.sandbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Synchronous host-owned durability port for sandbox lease state transitions, expiry scanning, and
 * externally fenced ownership claims.
 *
 * <p>Implementations persist state outside all job workspace grants and enforce compare-and-swap
 * revision monotonicity starting at revision 1. Storage faults must never be translated into empty
 * results.
 */
public interface LeaseJournal {

    /**
     * Atomically records {@code next} iff the stored entry matches {@code expectedRevision} (0 for
     * initial insert at revision 1) and the caller remains the fenced owner.
     *
     * @param expectedRevision expected current revision ({@code 0} for new insert)
     * @param next next lease entry with {@code next.revision() == expectedRevision + 1}
     * @return {@code true} if the CAS committed durably; {@code false} for stale revision or competing owner
     */
    boolean record(long expectedRevision, LeaseEntry next);

    /**
     * Returns the latest durably committed {@link LeaseEntry} for {@code id}, or empty if unknown.
     *
     * @param id opaque sandbox lease identifier
     * @return latest committed entry or {@link Optional#empty()}
     */
    Optional<LeaseEntry> get(String id);

    /**
     * Returns one immutable page of non-terminal entries due at or before {@code now}, ordered by
     * next-check timestamp, expiry timestamp, and binary lexical ID.
     *
     * @param now current UTC millisecond instant
     * @param limit maximum number of entries to return ({@code 1..256})
     * @return immutable ordered list of due entries
     */
    List<LeaseEntry> listExpired(Instant now, int limit);

    /**
     * Conditionally transfers a due {@code observed} entry to {@code newOwner} only after verifying
     * the host revocation fence, atomically advancing revision and returning the committed entry.
     *
     * @param observed previously read due lease entry
     * @param newOwner fresh opaque owner nonce of the claiming reaper
     * @param now current UTC millisecond instant
     * @return committed successor entry owned by {@code newOwner}, or {@link Optional#empty()} on lost race or live non-due owner
     */
    Optional<LeaseEntry> claimExpired(LeaseEntry observed, String newOwner, Instant now);
}
