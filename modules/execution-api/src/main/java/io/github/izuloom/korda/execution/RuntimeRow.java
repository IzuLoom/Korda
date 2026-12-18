package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Privileged durable recovery row binding an execution's committed snapshot, immutable approved
 * spec and grant, owner fencing epoch, lease and deadline bounds, and cancellation or launch
 * evidence.
 *
 * @param snapshot current committed execution snapshot
 * @param spec immutable approved execution specification
 * @param grant immutable host-issued approval grant
 * @param owner opaque current host owner identifier
 * @param epoch strictly positive fencing epoch incremented on takeover
 * @param leaseUntil UTC owner lease expiry instant in whole milliseconds
 * @param queuedAt UTC reservation instant in whole milliseconds
 * @param startedAt optional UTC process start instant (absent for unlaunched rows)
 * @param jobDeadline UTC absolute job deadline in whole milliseconds
 * @param stop optional durable cancellation request
 * @param stopCause optional uppercase stop cause code
 * @param creationFingerprint optional opaque process creation fingerprint (mandatory once {@link Phase#RUNNING})
 */
public record RuntimeRow(
        ExecutionSnapshot snapshot,
        ExecutionSpec spec,
        ApprovedPlan grant,
        String owner,
        long epoch,
        Instant leaseUntil,
        Instant queuedAt,
        Optional<Instant> startedAt,
        Instant jobDeadline,
        Optional<CancelRequest> stop,
        Optional<String> stopCause,
        Optional<String> creationFingerprint) {
    /**
     * Validates non-null fields, cross-field execution/workspace consistency, positive epoch,
     * whole-millisecond timestamps, and phase-dependent start/fingerprint invariants.
     *
     * @throws NullPointerException if any component or optional container is null
     * @throws IllegalArgumentException if any invariant fails
     */
    public RuntimeRow {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(grant, "grant");
        if (!snapshot.id().equals(spec.executionId())) {
            throw new IllegalArgumentException("snapshot id must match spec executionId");
        }
        if (!grant.workspace().equals(spec.workspace())) {
            throw new IllegalArgumentException("grant workspace must match spec workspace");
        }
        Validation.requireOpaqueToken(owner, "owner");
        if (epoch <= 0L) {
            throw new IllegalArgumentException("epoch must be positive");
        }
        Validation.requireWholeMillis(leaseUntil, "leaseUntil");
        Validation.requireWholeMillis(queuedAt, "queuedAt");
        Objects.requireNonNull(startedAt, "startedAt");
        startedAt.ifPresent(ts -> Validation.requireWholeMillis(ts, "startedAt"));
        Validation.requireWholeMillis(jobDeadline, "jobDeadline");
        Objects.requireNonNull(stop, "stop");
        Objects.requireNonNull(stopCause, "stopCause");
        stopCause.ifPresent(code -> Validation.requireProblemCode(code, "stopCause"));
        Objects.requireNonNull(creationFingerprint, "creationFingerprint");
        creationFingerprint.ifPresent(fp -> Validation.requireOpaqueToken(fp, "creationFingerprint"));

        Phase phase = snapshot.phase();
        if (phase == Phase.PLANNED || phase == Phase.REJECTED || phase == Phase.QUEUED) {
            if (startedAt.isPresent()) {
                throw new IllegalArgumentException("unlaunched row cannot carry startedAt");
            }
        }
        if (phase == Phase.RUNNING && creationFingerprint.isEmpty()) {
            throw new IllegalArgumentException("RUNNING row requires creationFingerprint");
        }
    }

    /**
     * Renders this runtime row in redacted form.
     *
     * @return {@code "RuntimeRow[redacted]"}
     */
    @Override
    public final String toString() {
        return "RuntimeRow[redacted]";
    }
}
