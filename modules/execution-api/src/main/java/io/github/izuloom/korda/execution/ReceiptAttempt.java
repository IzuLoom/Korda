package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Objects;

/**
 * Durable outbox delivery head pairing an immutable receipt with its prior failed attempt count and
 * next eligible journal delivery time.
 *
 * @param receipt immutable receipt payload awaiting durable acknowledgement
 * @param attempts nonnegative count of prior failed delivery attempts starting at 0
 * @param dueAt UTC next eligible send instant in whole milliseconds from the journal clock
 */
public record ReceiptAttempt(ExecutionReceipt receipt, long attempts, Instant dueAt) {
    /**
     * Validates non-null receipt, nonnegative attempt count, and whole-millisecond {@code dueAt}.
     *
     * @throws NullPointerException if {@code receipt} or {@code dueAt} is null
     * @throws IllegalArgumentException if {@code attempts < 0} or {@code dueAt} has sub-millisecond precision
     */
    public ReceiptAttempt {
        Objects.requireNonNull(receipt, "receipt");
        if (attempts < 0L) {
            throw new IllegalArgumentException("attempts must be nonnegative");
        }
        Validation.requireWholeMillis(dueAt, "dueAt");
    }

    /**
     * Renders this receipt attempt in redacted form.
     *
     * @return {@code "ReceiptAttempt[redacted]"}
     */
    @Override
    public final String toString() {
        return "ReceiptAttempt[redacted]";
    }
}
