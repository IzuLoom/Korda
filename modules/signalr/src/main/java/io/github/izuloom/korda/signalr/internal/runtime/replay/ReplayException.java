package io.github.izuloom.korda.signalr.internal.runtime.replay;

import io.github.izuloom.korda.signalr.HubFailure;
import java.util.Objects;

/**
 * Categorized runtime exception signaling a replay protocol, timeout, cancellation, or transport failure
 * with a safe single-line diagnostic summary.
 */
public final class ReplayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Categorized failure code mapped to {@link HubFailure.Code}.
     *
     * @serial failure category
     */
    private final HubFailure.Code code;

    /**
     * Creates a replay exception carrying a categorized {@link HubFailure.Code} and safe diagnostic summary.
     *
     * @param code non-null failure category
     * @param message non-null safe single-line diagnostic summary
     */
    public ReplayException(HubFailure.Code code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * Creates a replay exception wrapping an underlying cause with a categorized {@link HubFailure.Code}.
     *
     * @param code non-null failure category
     * @param message non-null safe single-line diagnostic summary
     * @param cause underlying failure cause, may be null
     */
    public ReplayException(HubFailure.Code code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * Returns the categorized {@link HubFailure.Code} associated with this replay failure.
     *
     * @return non-null failure code
     */
    public HubFailure.Code code() {
        return code;
    }
}
