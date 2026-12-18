package io.github.izuloom.korda.sandbox;

import java.util.Objects;

/**
 * Sanitized runtime exception carrying a closed v1 sandbox failure code and validated trace ID.
 *
 * <p>The exception message is always equal to {@link #code()}, and no underlying native diagnostic
 * cause is ever exposed publicly.
 */
public final class SandboxException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Closed-set sandbox error code. */
    private final String code;

    /** Validated opaque correlation trace identifier. */
    private final String traceId;

    /**
     * Constructs a sanitized {@code SandboxException} with a validated closed-set code and trace ID.
     *
     * @param code closed v1 sandbox failure code
     * @param traceId validated opaque trace identifier
     * @throws NullPointerException if {@code code} or {@code traceId} is null
     * @throws IllegalArgumentException if {@code code} is unrecognized or {@code traceId} is malformed
     */
    SandboxException(String code, String traceId) {
        super(SandboxValidation.requireErrorCode(code));
        this.code = code;
        this.traceId = SandboxValidation.requireId(traceId, "traceId");
    }

    /**
     * Creates a sanitized {@code SandboxException} for adapters and host implementations.
     *
     * @param code closed v1 sandbox failure code
     * @param traceId validated opaque trace identifier
     * @return sanitized exception with message equal to {@code code} and no cause
     * @throws NullPointerException if {@code code} or {@code traceId} is null
     * @throws IllegalArgumentException if {@code code} is unrecognized or {@code traceId} is malformed
     */
    public static SandboxException of(String code, String traceId) {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(traceId, "traceId");
        return new SandboxException(code, traceId);
    }

    /**
     * Returns the immutable closed-set sandbox failure code.
     *
     * @return validated sandbox failure code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the immutable validated trace identifier for correlation in private host logs.
     *
     * @return validated opaque trace identifier
     */
    public String traceId() {
        return traceId;
    }
}
