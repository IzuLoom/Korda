package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Immutable host-bound workspace placement reference tied to a {@link ToolTarget} and monotonic generation.
 *
 * <p>Identifies a host-managed workspace without exposing raw filesystem paths.
 *
 * @param target host-bound execution target hosting the workspace
 * @param workspaceId non-blank host-assigned workspace identifier
 * @param generation nonnegative workspace generation counter
 */
public record WorkspaceBinding(ToolTarget target, String workspaceId, long generation) {
    /**
     * Validates non-null {@code target}, non-blank {@code workspaceId}, and nonnegative {@code generation}.
     *
     * @throws NullPointerException if {@code target} or {@code workspaceId} is null
     * @throws IllegalArgumentException if {@code workspaceId} is blank or {@code generation} is negative
     */
    public WorkspaceBinding {
        Validation.requireNonNull(target, "target");
        Validation.requireNonBlank(workspaceId, "workspaceId");
        Validation.requireNonNegative(generation, "generation");
    }
}
