package io.github.izuloom.korda.execution;

import java.util.Objects;
import java.util.Optional;

/**
 * Atomic committed view of an execution carrying its positive journal revision, phase,
 * coordinator observation state, optional process view, authorized cursor, and terminal receipt.
 *
 * @param id execution identifier
 * @param revision strictly positive committed journal revision
 * @param phase durable execution phase
 * @param observation coordinator observation confidence
 * @param process optional target-side process view
 * @param cursor authorized event cursor at this snapshot
 * @param receipt terminal receipt, present if and only if {@code phase == Phase.RECORDED}
 */
public record ExecutionSnapshot(
        ExecutionId id,
        long revision,
        Phase phase,
        Observation observation,
        Optional<ProcessView> process,
        Cursor cursor,
        Optional<ExecutionReceipt> receipt) {
    /**
     * Validates non-null components, positive revision, and exact receipt presence for
     * {@link Phase#RECORDED} with matching execution identifier.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if revision is nonpositive or receipt presence/ID mismatches
     */
    public ExecutionSnapshot {
        Objects.requireNonNull(id, "id");
        if (revision <= 0L) {
            throw new IllegalArgumentException("revision must be positive");
        }
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(cursor, "cursor");
        Objects.requireNonNull(receipt, "receipt");
        if (phase == Phase.RECORDED) {
            if (receipt.isEmpty()) {
                throw new IllegalArgumentException("RECORDED snapshot must carry a receipt");
            }
            if (!receipt.get().executionId().equals(id)) {
                throw new IllegalArgumentException("receipt executionId must match snapshot id");
            }
        } else if (receipt.isPresent()) {
            throw new IllegalArgumentException("non-RECORDED snapshot cannot carry a receipt");
        }
    }

    /**
     * Renders this execution snapshot in redacted form.
     *
     * @return {@code "ExecutionSnapshot[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExecutionSnapshot[redacted]";
    }
}
