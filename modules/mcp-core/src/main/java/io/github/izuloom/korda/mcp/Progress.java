package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable progress observation emitted for an active {@link ToolCall}.
 *
 * <p>Sequence numbers start at {@code 1} and increase per call; gaps remain explicit through
 * {@code sequence}. Values are finite and nonnegative, bounded by any positive finite
 * {@code total}, and optional messages are sanitized and capped at 256 UTF-8 bytes.
 *
 * @param sequence positive 1-based monotonic observation sequence number
 * @param value finite nonnegative progress reading
 * @param total optional positive finite upper bound with {@code value <= total}
 * @param message optional sanitized message of at most 256 UTF-8 bytes
 */
public record Progress(
        long sequence,
        double value,
        Optional<Double> total,
        Optional<String> message) {

    /**
     * Validates sequence positivity, numeric finiteness and bounds, and message sanitization.
     *
     * @throws NullPointerException if {@code total} or {@code message} is null
     * @throws IllegalArgumentException if {@code sequence < 1}, {@code value} is non-finite or
     *     negative, {@code total} is non-finite, non-positive, or smaller than {@code value}, or
     *     {@code message} exceeds 256 UTF-8 bytes or contains control characters or unpaired surrogates
     */
    public Progress {
        if (sequence < 1L) {
            throw new IllegalArgumentException("sequence must be at least 1");
        }
        if (!Double.isFinite(value) || value < 0.0d) {
            throw new IllegalArgumentException("value must be finite and nonnegative");
        }
        Objects.requireNonNull(total, "total");
        if (total.isPresent()) {
            double bound = total.get();
            if (!Double.isFinite(bound) || bound <= 0.0d) {
                throw new IllegalArgumentException("total must be finite and strictly positive");
            }
            if (value > bound) {
                throw new IllegalArgumentException("value must not exceed total");
            }
        }
        Objects.requireNonNull(message, "message");
        if (message.isPresent()) {
            ValueChecks.requireProgressMessage(message.get());
        }
    }

    /**
     * Returns only the simple type name so progress messages never leak in diagnostics.
     *
     * @return the constant string {@code "Progress"}
     */
    @Override
    public final String toString() {
        return "Progress";
    }
}
