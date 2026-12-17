package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Immutable mobile-compatible sanitized operational error payload.
 *
 * <p>Only {@code BUSY}, {@code OFFLINE} and {@code STALE_ROUTE} may set {@code retryable = true}.
 * Unknown or non-retryable codes must remain non-retryable with {@code retryAfterMs = 0}. The
 * message is bounded to at most 256 UTF-8 bytes and must omit sensitive inputs or remote details.
 */
public final class Problem {
    private final String code;
    private final String message;
    private final boolean retryable;
    private final long retryAfterMs;
    private final String traceId;

    /**
     * Constructs a validated immutable operational problem description.
     *
     * @param code stable machine error code matching {@code [A-Za-z0-9_-]{1,128}}
     * @param message safe UTF-8 message of at most 256 UTF-8 bytes without control characters
     * @param retryable retry permission flag, permitted to be {@code true} only for {@code BUSY},
     *     {@code OFFLINE} and {@code STALE_ROUTE}
     * @param retryAfterMs nonnegative retry delay in milliseconds ({@code 0} when absent or non-retryable)
     * @param traceId correlation trace identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @throws NullPointerException if {@code code}, {@code message} or {@code traceId} is null
     * @throws IllegalArgumentException if any field violates DEV-C01 bounds or retryability rules
     */
    public Problem(String code, String message, boolean retryable, long retryAfterMs, String traceId) {
        this.code = FieldLimits.requirePlainId(code, "code");
        this.message = FieldLimits.requireProblemMessage(message);
        FieldLimits.validateProblemRetry(this.code, retryable, retryAfterMs);
        this.retryable = retryable;
        this.retryAfterMs = retryAfterMs;
        this.traceId = FieldLimits.requirePlainId(traceId, "traceId");
    }

    /**
     * Returns the stable machine error code.
     *
     * @return validated error code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the sanitized human-readable error message of at most 256 UTF-8 bytes.
     *
     * @return safe error message
     */
    public String message() {
        return message;
    }

    /**
     * Returns whether the caller is permitted to retry before dispatch admission.
     *
     * @return {@code true} only when this problem authorizes a pre-dispatch retry
     */
    public boolean retryable() {
        return retryable;
    }

    /**
     * Returns the suggested nonnegative retry delay in milliseconds, or {@code 0} when absent.
     *
     * @return nonnegative delay in milliseconds
     */
    public long retryAfterMs() {
        return retryAfterMs;
    }

    /**
     * Returns the correlation trace identifier associated with this problem.
     *
     * @return validated trace identifier
     */
    public String traceId() {
        return traceId;
    }

    /**
     * Compares all five fields of this problem.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code Problem} with identical fields
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Problem that)) {
            return false;
        }
        return retryable == that.retryable
                && retryAfterMs == that.retryAfterMs
                && code.equals(that.code)
                && message.equals(that.message)
                && traceId.equals(that.traceId);
    }

    /**
     * Computes a hash code from all five problem fields.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(code, message, retryable, retryAfterMs, traceId);
    }

    /**
     * Returns a sanitized type-name representation omitting message and trace metadata.
     *
     * @return {@code "Problem"}
     */
    @Override
    public String toString() {
        return "Problem";
    }
}
