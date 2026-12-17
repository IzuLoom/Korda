package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.Objects;

/**
 * Sanitized runtime failure carrying one fixed contract error code and one opaque trace identifier.
 *
 * <p>Valid codes are {@code AUTH}, {@code DEADLINE}, {@code CLOSED}, {@code UNAVAILABLE},
 * {@code BAD_CURSOR}, {@code PROTOCOL}, {@code LIMIT}, {@code BAD_SCHEMA}, {@code BAD_INPUT},
 * {@code BAD_OUTPUT}, and {@code VERSION}. Neither the exception message nor any cause carries
 * caller arguments, credentials, or raw remote diagnostics. Exceptions must never be serialized
 * across protocol boundaries.
 */
public final class McpFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Fixed allowlisted MCP failure code.
     *
     * @serial fixed allowlisted MCP failure code
     */
    private final String code;

    /**
     * Opaque sanitized trace identifier associated with this failure.
     *
     * @serial opaque sanitized trace identifier associated with this failure
     */
    private final String traceId;

    /**
     * Constructs a sanitized failure from an allowlisted error code and opaque trace identifier.
     *
     * @param code non-null error code from the fixed contract set
     * @param traceId non-null opaque trace identifier matching {@code [A-Za-z0-9_-]{1,128}} (use
     *     {@code "local"} during pre-dispatch validation)
     * @throws NullPointerException if {@code code} or {@code traceId} is null
     * @throws IllegalArgumentException if {@code code} is unrecognized or {@code traceId} is malformed
     */
    public McpFailure(String code, String traceId) {
        super(validateCode(code) + ":" + ValueChecks.requireOpaqueId(traceId, "traceId"), null);
        this.code = code;
        this.traceId = traceId;
    }

    /**
     * Returns the original sanitized failure code.
     *
     * @return non-null allowlisted failure code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the original sanitized opaque trace identifier.
     *
     * @return non-null opaque trace identifier
     */
    public String traceId() {
        return traceId;
    }

    /**
     * Validates that {@code code} is non-null and belongs to the fixed contract failure code set.
     *
     * @param code candidate failure code
     * @return the validated failure code unchanged
     * @throws NullPointerException if {@code code} is null
     * @throws IllegalArgumentException if {@code code} is not in the allowlisted set
     */
    private static String validateCode(String code) {
        Objects.requireNonNull(code, "code");
        if (!ValueChecks.ALLOWED_FAILURE_CODES.contains(code)) {
            throw new IllegalArgumentException("Unrecognized McpFailure code");
        }
        return code;
    }
}
