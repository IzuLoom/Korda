package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Preparation gate returned by {@link RunChannel#prepare(ToolCall)} indicating approval, prior completion, or dispatch readiness.
 *
 * <p>{@code approval} and {@code completed} cannot both be present. When both are absent, the tool call
 * is prepared and exempt from approval, ready for explicit dispatch via {@link RunChannel#invoke(ToolCallId)}.
 * A gate alone never dispatches side effects.
 *
 * @param id durable identifier of the prepared tool call
 * @param approval optional pending approval view when human or policy approval is required
 * @param completed optional terminal result when the call was already resolved (e.g. refused or idempotently replayed)
 */
public record ToolGate(
        ToolCallId id,
        Optional<ApprovalView> approval,
        Optional<ToolResult<?>> completed) {
    /**
     * Validates non-null components and enforces mutual exclusion between {@code approval} and {@code completed}.
     *
     * @throws NullPointerException if {@code id}, {@code approval}, or {@code completed} is null
     * @throws IllegalArgumentException if both {@code approval} and {@code completed} are present
     */
    public ToolGate {
        Validation.requireNonNull(id, "id");
        Validation.requireOptional(approval, "approval");
        Validation.requireOptional(completed, "completed");
        if (approval.isPresent() && completed.isPresent()) {
            throw new IllegalArgumentException("approval and completed cannot both be present");
        }
    }
}
