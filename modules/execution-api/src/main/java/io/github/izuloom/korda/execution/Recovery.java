package io.github.izuloom.korda.execution;

import java.util.Objects;
import java.util.Optional;

/**
 * Verified recovery evidence returned by {@link ExecutionBackend#recover(String)}, reporting at
 * most one of a live {@link Running} handle or a proven {@link ExitFact}.
 *
 * @param observation coordinator observation confidence after inspecting the target
 * @param running optional reattached live process handle (requires {@link Observation#OBSERVED} and {@link Cleanup#CLEANUP_PENDING})
 * @param exit optional verified terminal exit fact (mutually exclusive with {@code running})
 * @param cleanup verified cleanup disposition (must be {@link Cleanup#CLEANUP_PENDING} when live or {@link Observation#UNKNOWN})
 */
public record Recovery(
        Observation observation,
        Optional<Running> running,
        Optional<ExitFact> exit,
        Cleanup cleanup) {
    /**
     * Validates non-null components, mutual exclusion of {@code running} and {@code exit}, and
     * consistency with {@code observation} and {@code cleanup}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if live/exit mutual exclusion or observation/cleanup invariants fail
     */
    public Recovery {
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(running, "running");
        Objects.requireNonNull(exit, "exit");
        Objects.requireNonNull(cleanup, "cleanup");
        if (running.isPresent() && exit.isPresent()) {
            throw new IllegalArgumentException("running and exit are mutually exclusive");
        }
        if (running.isPresent()) {
            if (observation != Observation.OBSERVED || cleanup != Cleanup.CLEANUP_PENDING) {
                throw new IllegalArgumentException(
                        "live running handle requires OBSERVED and CLEANUP_PENDING");
            }
        }
        if (observation == Observation.UNKNOWN) {
            if (running.isPresent() || exit.isPresent() || cleanup != Cleanup.CLEANUP_PENDING) {
                throw new IllegalArgumentException(
                        "UNKNOWN recovery cannot carry running/exit or CLEAN cleanup");
            }
        }
    }

    /**
     * Renders this recovery record in redacted form.
     *
     * @return {@code "Recovery[redacted]"}
     */
    @Override
    public final String toString() {
        return "Recovery[redacted]";
    }
}
