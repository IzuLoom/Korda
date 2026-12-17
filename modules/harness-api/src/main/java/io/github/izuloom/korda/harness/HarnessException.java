package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Unchecked domain exception carrying a safe, sanitized {@link Problem} payload.
 *
 * <p>Never exposes raw user content in its message.</p>
 */
public final class HarnessException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** The safe structured problem describing the failure. */
    private final transient Problem problem;

    /**
     * Constructs a harness exception from a non-null {@link Problem}.
     *
     * @param problem the safe structured problem details
     * @throws NullPointerException if {@code problem} is null
     */
    public HarnessException(Problem problem) {
        super(Validation.requireNonNull(problem, "problem").code() + ": " + problem.message());
        this.problem = problem;
    }

    /**
     * Returns the structured {@link Problem} carried by this exception.
     *
     * @return the non-null problem details
     */
    public Problem problem() {
        return problem;
    }
}
