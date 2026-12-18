package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.Objects;

/**
 * Durable receiving-store transfer row pairing immutable specification, current state, positive
 * CAS revision, and abort flag.
 *
 * @param spec immutable transfer specification
 * @param state current transfer state
 * @param revision strictly positive increasing CAS revision
 * @param aborted {@code true} if the uncommitted transfer was sealed as aborted
 */
public record TransferRow(TransferSpec spec, TransferState state, long revision, boolean aborted) {
    /**
     * Validates positive revision, matching expiry, mutual exclusion of committed and aborted,
     * empty staged parts when aborted, and valid part index bounds for {@code spec.blob().length()}.
     *
     * @throws NullPointerException if {@code spec} or {@code state} is null
     * @throws IllegalArgumentException if any state, revision, expiry, or part-index invariant fails
     */
    public TransferRow {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(state, "state");
        if (revision <= 0L) {
            throw new IllegalArgumentException("revision must be positive");
        }
        if (!spec.expiresAt().equals(state.expiresAt())) {
            throw new IllegalArgumentException("state expiresAt must match spec expiresAt");
        }
        if (state.committed() && aborted) {
            throw new IllegalArgumentException("committed and aborted cannot both be true");
        }
        if (aborted && !state.present().isEmpty()) {
            throw new IllegalArgumentException("aborted row must have zero staged part indexes");
        }
        int expectedParts = Validation.transferPartCount(spec.blob().length());
        for (int index : state.present()) {
            if (index < 0 || index >= expectedParts) {
                throw new IllegalArgumentException("present part index exceeds expected part count");
            }
        }
    }

    /**
     * Renders this transfer row in redacted form.
     *
     * @return {@code "TransferRow[redacted]"}
     */
    @Override
    public final String toString() {
        return "TransferRow[redacted]";
    }
}
