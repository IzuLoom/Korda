package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.Objects;

/**
 * Per-channel output retention limit and overflow behavior applied independently to stdout and
 * stderr.
 *
 * @param bytesPerChannel retained prefix limit per channel in bytes (1 to 1,073,741,824)
 * @param overflow action taken when a channel exceeds {@code bytesPerChannel}
 */
public record OutputPolicy(long bytesPerChannel, Overflow overflow) {
    /**
     * Validates the per-channel byte bound and non-null overflow strategy.
     *
     * @throws NullPointerException if {@code overflow} is null
     * @throws IllegalArgumentException if {@code bytesPerChannel} is outside {@code 1..1073741824}
     */
    public OutputPolicy {
        if (bytesPerChannel < 1L || bytesPerChannel > Validation.MAX_OUTPUT_BYTES) {
            throw new IllegalArgumentException("bytesPerChannel must be 1..1073741824");
        }
        Objects.requireNonNull(overflow, "overflow");
    }

    /**
     * Renders this output policy in redacted form.
     *
     * @return {@code "OutputPolicy[redacted]"}
     */
    @Override
    public final String toString() {
        return "OutputPolicy[redacted]";
    }
}
