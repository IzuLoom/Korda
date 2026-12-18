package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Snapshot of a receiving store's transfer state carrying opaque transfer ID, fixed 4 MiB part
 * size, distinct zero-based staged part indexes, commit flag, and expiry.
 *
 * @param id opaque transfer identifier
 * @param partSize fixed part size in bytes (must be {@code 4194304})
 * @param present immutable set of nonnegative zero-based staged part indexes
 * @param committed {@code true} if the object has been atomically published
 * @param expiresAt UTC transfer expiry instant in whole milliseconds
 */
public record TransferState(
        String id,
        int partSize,
        Set<Integer> present,
        boolean committed,
        Instant expiresAt) {
    /**
     * Validates transfer ID, fixed 4 MiB part size, nonnegative part indexes, and whole-millisecond
     * expiry, defensively copying {@code present}.
     *
     * @throws NullPointerException if {@code id}, {@code present}, {@code expiresAt}, or any index is null
     * @throws IllegalArgumentException if {@code partSize != 4194304}, any index is negative, or ID/timestamp is malformed
     */
    public TransferState {
        Validation.requireId(id, "id");
        if (partSize != Validation.TRANSFER_PART_SIZE) {
            throw new IllegalArgumentException("partSize must be 4194304");
        }
        Objects.requireNonNull(present, "present");
        Set<Integer> copy = new LinkedHashSet<>(present.size());
        for (Integer idx : present) {
            Objects.requireNonNull(idx, "part index");
            if (idx < 0) {
                throw new IllegalArgumentException("part index must be nonnegative");
            }
            copy.add(idx);
        }
        present = Collections.unmodifiableSet(copy);
        Validation.requireWholeMillis(expiresAt, "expiresAt");
    }

    /**
     * Renders this transfer state in redacted form.
     *
     * @return {@code "TransferState[redacted]"}
     */
    @Override
    public final String toString() {
        return "TransferState[redacted]";
    }
}
