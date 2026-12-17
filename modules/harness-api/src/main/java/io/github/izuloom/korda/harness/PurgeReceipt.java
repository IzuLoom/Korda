package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;

/**
 * Receipt returned by memory forget and expiration purge operations.
 *
 * <p>Access to every memory listed in {@code revoked} is revoked synchronously before any asynchronous
 * downstream cache or index invalidations in {@code pendingInvalidations} complete.
 *
 * @param revoked immutable list of memory identifiers whose access has been revoked
 * @param pendingInvalidations immutable list of non-blank asynchronous cleanup or invalidation references
 * @param revision nonnegative store revision committed by the revocation
 */
public record PurgeReceipt(List<MemoryId> revoked, List<String> pendingInvalidations, long revision) {
    /**
     * Defensively copies lists and validates non-blank invalidation entries and nonnegative {@code revision}.
     *
     * @throws NullPointerException if {@code revoked}, {@code pendingInvalidations}, or any element is null
     * @throws IllegalArgumentException if any pending invalidation entry is blank or {@code revision} is negative
     */
    public PurgeReceipt {
        revoked = Validation.copyList(revoked, "revoked");
        pendingInvalidations = Validation.copyList(pendingInvalidations, "pendingInvalidations");
        for (String inv : pendingInvalidations) {
            Validation.requireNonBlank(inv, "pendingInvalidations element");
        }
        Validation.requireNonNegative(revision, "revision");
    }
}
