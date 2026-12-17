package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;

/**
 * Acknowledgement returned when a run cancellation request is accepted.
 *
 * @param state the resulting run state after cancellation scheduling
 * @param revision the nonnegative run revision after recording cancellation
 * @param pendingExecutions immutable list of non-blank downstream execution identifiers still settling
 */
public record CancelAck(
        RunState state,
        long revision,
        List<String> pendingExecutions) {

    /** Validates state, revision, and defensively copies pending execution identifiers. */
    public CancelAck {
        Validation.requireNonNull(state, "state");
        Validation.requireNonNegative(revision, "revision");
        pendingExecutions = Validation.copyList(pendingExecutions, "pendingExecutions");
        for (String executionId : pendingExecutions) {
            Validation.requireNonBlank(executionId, "pendingExecutions element");
        }
    }
}
