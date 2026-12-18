package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Sanitized runtime operational failure thrown or completed exceptionally by execution-api services
 * and independent providers.
 *
 * <p>Unrecognized well-formed codes are normalized to {@code UNKNOWN} with {@code retryable=false},
 * only {@code BUSY} and {@code UNAVAILABLE} may retain retryability, the exception message is
 * strictly the accepted code, no cause is ever attached, and only allowlisted validated details
 * ({@code channel}, {@code limit}, {@code offset}) survive sanitization.
 */
public final class ExecutionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Immutable sanitized problem exposed by this exception. */
    private final transient Problem problem;

    /**
     * Constructs a sanitized {@code ExecutionException} from {@code problem}.
     *
     * @param problem source problem descriptor to sanitize
     * @throws NullPointerException if {@code problem} is null
     */
    ExecutionException(Problem problem) {
        this(Validation.sanitizeForException(problem), true);
    }

    /**
     * Initializes the superclass with the sanitized code only and disables cause attachment.
     *
     * @param sanitized already-sanitized immutable problem
     * @param marker internal overload discriminator
     */
    private ExecutionException(Problem sanitized, boolean marker) {
        super(sanitized.code(), null, false, true);
        this.problem = sanitized;
    }

    /**
     * Validates and sanitizes {@code problem} into a safe {@link ExecutionException} for providers
     * and host ports.
     *
     * @param problem source problem descriptor
     * @return sanitized {@link ExecutionException} carrying only allowed code, trace, retry, and detail fields
     * @throws NullPointerException if {@code problem} is null
     */
    public static ExecutionException of(Problem problem) {
        return new ExecutionException(problem);
    }

    /**
     * Returns the immutable sanitized problem describing this operational failure.
     *
     * @return immutable sanitized {@link Problem}
     */
    public Problem problem() {
        return problem;
    }
}
