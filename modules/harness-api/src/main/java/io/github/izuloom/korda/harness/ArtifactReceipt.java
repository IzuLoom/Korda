package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Receipt returned by artifact retention or deletion operations.
 *
 * @param id the affected artifact version identifier
 * @param revision the nonnegative revision after the operation
 * @param available whether the artifact remains readable
 * @param cleanupPending whether asynchronous storage cleanup is still pending
 */
public record ArtifactReceipt(
        ArtifactId id,
        long revision,
        boolean available,
        boolean cleanupPending) {

    /** Validates non-null identifier and nonnegative revision synchronously. */
    public ArtifactReceipt {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(revision, "revision");
    }
}
