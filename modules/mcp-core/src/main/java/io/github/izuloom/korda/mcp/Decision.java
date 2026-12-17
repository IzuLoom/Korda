package io.github.izuloom.korda.mcp;

/**
 * Authorization decision returned by {@link ToolPolicy#authorize(Invocation)}.
 *
 * <p>Only {@link #ALLOW} admits the exact inspected invocation; neither {@link #DENY} nor
 * {@link #APPROVAL_REQUIRED} permits starting work.
 */
public enum Decision {
    /** Admits execution of the exact inspected invocation. */
    ALLOW,

    /** Refuses the invocation prior to any effect. */
    DENY,

    /** Defers execution until a separate host approval decision and freshly authorized call. */
    APPROVAL_REQUIRED
}
