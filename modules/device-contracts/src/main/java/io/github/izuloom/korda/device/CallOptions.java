package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

/**
 * Per-attempt invocation metadata carrying correlation, idempotency, deadline and authorization
 * reference.
 *
 * <p>Raw credentials must never be placed in {@code grantRef}. A repeated intent preserves
 * {@code idempotencyKey} while allocating a distinct {@code requestId}.
 *
 * @param requestId unique attempt identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param idempotencyKey stable logical effect key matching {@code [A-Za-z0-9_-]{1,128}}
 * @param deadlineMs positive absolute UTC epoch deadline in milliseconds
 * @param traceId correlation trace identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param grantRef opaque host authorization reference matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record CallOptions(
        String requestId, String idempotencyKey, long deadlineMs, String traceId, String grantRef) {
    /**
     * Validates all identifier fields and requires a positive UTC deadline.
     *
     * @throws NullPointerException if any string component is null
     * @throws IllegalArgumentException if any ID violates DEV-C01 syntax or {@code deadlineMs <= 0}
     */
    public CallOptions {
        FieldLimits.requirePlainId(requestId, "requestId");
        FieldLimits.requirePlainId(idempotencyKey, "idempotencyKey");
        FieldLimits.requirePositiveLong(deadlineMs, "deadlineMs");
        FieldLimits.requirePlainId(traceId, "traceId");
        FieldLimits.requirePlainId(grantRef, "grantRef");
    }

    /**
     * Returns a sanitized type-name representation omitting grant and correlation metadata.
     *
     * @return {@code "CallOptions"}
     */
    @Override
    public final String toString() {
        return "CallOptions";
    }
}
