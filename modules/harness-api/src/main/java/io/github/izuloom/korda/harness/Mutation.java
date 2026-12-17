package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Atomic compare-and-set store mutation combining expected row revisions, optional fencing lease,
 * row writes, and ordered run events.
 *
 * <p>Row payloads and event contents are redacted by {@link #toString()} so raw user content is
 * never emitted in diagnostics.</p>
 *
 * @param mutationId case-sensitive idempotency identifier for this mutation (1 to 128 ASCII identifier characters)
 * @param digest lowercase SHA-256 hex digest of the canonical mutation payload
 * @param expected immutable map from row keys to expected nonnegative revisions ({@code 0} for absent rows)
 * @param lease optional fencing lease required for mutations to active run state
 * @param writes immutable ordered list of row writes or tombstones to apply atomically
 * @param events immutable ordered list of run events to append atomically
 */
public record Mutation(
        String mutationId,
        String digest,
        Map<RowKey, Long> expected,
        Optional<Lease> lease,
        List<Row> writes,
        List<RunEvent> events) {

    /** Validates mutation ID, digest, expected revisions, lease, and copies collections synchronously. */
    public Mutation {
        Validation.requireId(mutationId, "mutationId");
        Validation.requireSha256(digest, "digest");
        expected = Validation.copyMap(expected, "expected");
        for (Long revision : expected.values()) {
            Validation.requireNonNegative(revision, "expected revision");
        }
        Validation.requireOptional(lease, "lease");
        writes = Validation.copyList(writes, "writes");
        events = Validation.copyList(events, "events");
    }

    /**
     * Returns a redacted diagnostic representation that omits row write and event payloads.
     *
     * @return a redacted string summary of this mutation
     */
    @Override
    public final String toString() {
        return "Mutation[mutationId=" + mutationId
                + ", digest=" + digest
                + ", expectedCount=" + expected.size()
                + ", lease=" + lease
                + ", writeCount=" + writes.size()
                + ", eventCount=" + events.size() + "]";
    }
}
