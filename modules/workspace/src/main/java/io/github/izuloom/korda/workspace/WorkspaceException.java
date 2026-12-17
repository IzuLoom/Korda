package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;

/**
 * Operational workspace failure carrying only a contract-defined stable error code and a validated
 * correlation trace identifier.
 *
 * <p>No raw host path, caller credential, payload, or diagnostic cause is ever attached.
 */
public final class WorkspaceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Stable contract error code identifying the operational failure category. */
    private final String code;

    /** Validated correlation trace identifier associated with the failing request. */
    private final String traceId;

    /**
     * Constructs a sanitized workspace exception after validating {@code code} and {@code traceId}.
     *
     * @param code one of the nine contract error codes
     * @param traceId validated correlation trace identifier
     * @throws NullPointerException if {@code code} or {@code traceId} is null
     * @throws IllegalArgumentException if {@code code} is unrecognized or {@code traceId} is malformed
     */
    WorkspaceException(String code, String traceId) {
        super(SegmentRules.requireErrorCode(code), null, false, true);
        this.code = code;
        this.traceId = SegmentRules.requireId(traceId, "traceId");
    }

    /**
     * Creates a sanitized {@link WorkspaceException} for independent implementations and guards.
     *
     * @param code one of the nine contract error codes
     * @param traceId validated correlation trace identifier
     * @return new exception carrying only {@code code} and {@code traceId}
     * @throws NullPointerException if {@code code} or {@code traceId} is null
     * @throws IllegalArgumentException if {@code code} is unrecognized or {@code traceId} is malformed
     */
    public static WorkspaceException of(String code, String traceId) {
        return new WorkspaceException(code, traceId);
    }

    /**
     * Returns the stable contract error code (also used as {@link #getMessage()}).
     *
     * @return stable error code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the validated correlation trace identifier associated with this failure.
     *
     * @return validated trace identifier
     */
    public String traceId() {
        return traceId;
    }
}
