package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Exclusive fencing lease issued by a {@link RunStore} for mutating an active run.
 *
 * <p>Lease expiry is evaluated against store time; epochs start at {@code 1} and strictly increase
 * on takeover.</p>
 *
 * @param runId the leased run identifier
 * @param owner non-blank identifier of the worker holding the lease
 * @param epoch positive monotonically increasing fencing epoch
 * @param expiresAt store UTC instant when this lease expires unless renewed
 */
public record Lease(
        RunId runId,
        String owner,
        long epoch,
        Instant expiresAt) {

    /** Validates non-null fields, non-blank owner, and positive fencing epoch synchronously. */
    public Lease {
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonBlank(owner, "owner");
        Validation.requirePositive(epoch, "epoch");
        Validation.requireNonNull(expiresAt, "expiresAt");
    }
}
