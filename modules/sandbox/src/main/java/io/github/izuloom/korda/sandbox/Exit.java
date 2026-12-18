package io.github.izuloom.korda.sandbox;

/**
 * Authoritative terminal exit observation of a {@link SandboxedProcess}.
 *
 * <p>Valid {@code reason} values are {@code EXITED}, {@code EXECUTION_TIMEOUT}, {@code CANCELLED},
 * {@code TERMINATED}, {@code CLIENT_CLOSED}, and {@code CAPTURE_LIMIT}.
 *
 * @param value signed exit status code reported by the backend
 * @param reason stable closed-set termination reason name
 * @param timedOut {@code true} if the process terminated due to execution timeout
 */
public record Exit(int value, String reason, boolean timedOut) {

    /**
     * Validates that {@code reason} belongs to the closed v1 set of exit reason names.
     *
     * @throws NullPointerException if {@code reason} is null
     * @throws IllegalArgumentException if {@code reason} is not a recognized exit reason
     */
    public Exit {
        SandboxValidation.requireExitReason(reason);
    }

    /**
     * Renders this exit record in redacted form.
     *
     * @return {@code "Exit[redacted]"}
     */
    @Override
    public final String toString() {
        return "Exit[redacted]";
    }
}
