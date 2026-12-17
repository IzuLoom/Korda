package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.util.Objects;

/**
 * Binds one target and workspace identifier to a strictly positive generation.
 *
 * <p>A different generation names a distinct workspace even if display paths appear similar.
 *
 * @param target concrete target tuple owning this workspace
 * @param workspaceId workspace identifier (1 to 128 ASCII letters, digits, underscore, or hyphen)
 * @param generation strictly positive workspace generation number
 */
public record WorkspaceRef(TargetRef target, String workspaceId, long generation) {
    /**
     * Validates the target reference, workspace identifier, and positive generation.
     *
     * @throws NullPointerException if {@code target} or {@code workspaceId} is null
     * @throws IllegalArgumentException if {@code workspaceId} is malformed or {@code generation <= 0}
     */
    public WorkspaceRef {
        Objects.requireNonNull(target, "target");
        SegmentRules.requireId(workspaceId, "workspaceId");
        if (generation <= 0L) {
            throw new IllegalArgumentException("generation must be positive");
        }
    }

    /**
     * Renders this workspace reference in redacted form without exposing target or workspace IDs.
     *
     * @return {@code "WorkspaceRef[redacted]"}
     */
    @Override
    public final String toString() {
        return "WorkspaceRef[redacted]";
    }
}
