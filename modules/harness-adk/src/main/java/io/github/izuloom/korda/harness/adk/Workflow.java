package io.github.izuloom.korda.harness.adk;

/**
 * Supported v1 ADK orchestration workflows for an {@link AgentDefinition} tree.
 *
 * <p>{@link #SINGLE} denotes a leaf {@code LlmAgent} with no children. {@link #SEQUENTIAL} and
 * {@link #PARALLEL} denote workflow containers with nonempty ordered children. Experimental graph
 * workflows remain disabled in v1.</p>
 */
public enum Workflow {
    /** Single leaf {@code LlmAgent} node with no child definitions. */
    SINGLE,
    /** Ordered sequential composite delegating to nonempty child agents one after another. */
    SEQUENTIAL,
    /** Concurrent composite restricted to independent read-only children with disjoint state keys. */
    PARALLEL
}
