package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Result of an atomic {@link ExecutionJournal#reserve(ExecutionSpec, ApprovedPlan, CallContext)}
 * call distinguishing newly created reservations from exact idempotent duplicate lookups.
 *
 * @param snapshot committed execution snapshot at reservation or duplicate lookup
 * @param created {@code true} if a new execution reservation was created; {@code false} for an exact duplicate
 */
public record Reservation(ExecutionSnapshot snapshot, boolean created) {
    /**
     * Validates that {@code snapshot} is non-null.
     *
     * @throws NullPointerException if {@code snapshot} is null
     */
    public Reservation {
        Objects.requireNonNull(snapshot, "snapshot");
    }

    /**
     * Renders this reservation in redacted form.
     *
     * @return {@code "Reservation[redacted]"}
     */
    @Override
    public final String toString() {
        return "Reservation[redacted]";
    }
}
