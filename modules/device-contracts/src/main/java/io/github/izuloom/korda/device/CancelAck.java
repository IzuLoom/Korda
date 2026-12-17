package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Correlation of a cancellation status report to its original request attempt.
 *
 * @param requestId original request identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param state observed cancellation state without implied physical termination
 */
public record CancelAck(String requestId, CancelState state) {
    /**
     * Validates the original request identifier and non-null cancellation state.
     *
     * @throws NullPointerException if {@code requestId} or {@code state} is null
     * @throws IllegalArgumentException if {@code requestId} violates DEV-C01 ID syntax
     */
    public CancelAck {
        FieldLimits.requirePlainId(requestId, "requestId");
        Objects.requireNonNull(state, "state");
    }

    /**
     * Returns a sanitized type-name representation omitting request correlation metadata.
     *
     * @return {@code "CancelAck"}
     */
    @Override
    public final String toString() {
        return "CancelAck";
    }
}
