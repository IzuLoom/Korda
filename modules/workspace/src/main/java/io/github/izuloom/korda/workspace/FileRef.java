package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.util.List;
import java.util.Objects;

/**
 * Addresses a logical directory or file within one workspace area using validated NFC segments.
 *
 * <p>An empty segment list refers to the area directory itself. Display paths are never parsed and
 * grants are never inferred from this value.
 *
 * @param workspace owning workspace reference
 * @param area workspace area
 * @param segments ordered, validated NFC path segments (empty for the area root)
 */
public record FileRef(WorkspaceRef workspace, Area area, List<String> segments) {
    /**
     * Validates workspace, area, and every path segment and defensively copies {@code segments}.
     *
     * @throws NullPointerException if {@code workspace}, {@code area}, {@code segments}, or any segment is null
     * @throws IllegalArgumentException if any segment or path length violates Format and namespace rules
     */
    public FileRef {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(area, "area");
        segments = SegmentRules.validateAndCopySegments(segments);
    }

    /**
     * Renders this file reference in redacted form without exposing workspace or path segments.
     *
     * @return {@code "FileRef[redacted]"}
     */
    @Override
    public final String toString() {
        return "FileRef[redacted]";
    }
}
