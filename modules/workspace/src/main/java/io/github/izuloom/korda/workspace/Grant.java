package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.util.Set;

/**
 * Binds one logical subtree within a workspace area to a non-empty set of access rights.
 *
 * <p>Grant lookup selects the longest exact segment prefix within the same workspace and area.
 * {@link Access#EXPORT} is allowed only under {@link Area#ARTIFACTS} and requires
 * {@link Access#READ}.
 *
 * @param subtree logical subtree root for this grant
 * @param rights non-empty immutable set of access rights
 */
public record Grant(FileRef subtree, Set<Access> rights) {
    /**
     * Validates subtree and access rights and defensively copies {@code rights}.
     *
     * @throws NullPointerException if {@code subtree}, {@code rights}, or any access element is null
     * @throws IllegalArgumentException if {@code rights} is empty or misuses {@link Access#EXPORT}
     */
    public Grant {
        rights = SegmentRules.validateAndCopyRights(subtree, rights);
    }

    /**
     * Renders this grant in redacted form without exposing subtrees or permissions.
     *
     * @return {@code "Grant[redacted]"}
     */
    @Override
    public final String toString() {
        return "Grant[redacted]";
    }
}
