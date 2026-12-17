package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;

/**
 * Result of verifying a durable checkpoint's references, versions, digests, and grants via {@link Checkpoints#verify(CheckpointId, CallContext)}.
 *
 * @param id verified checkpoint identifier
 * @param valid {@code true} if all integrity, reference, and authorization checks passed; {@code false} otherwise
 * @param failures immutable list of safe {@link Problem} details explaining any verification failures
 */
public record Verification(CheckpointId id, boolean valid, List<Problem> failures) {
    /**
     * Validates non-null {@code id} and defensively copies {@code failures}.
     *
     * @throws NullPointerException if {@code id}, {@code failures}, or any element of {@code failures} is null
     */
    public Verification {
        Validation.requireNonNull(id, "id");
        failures = Validation.copyList(failures, "failures");
    }
}
