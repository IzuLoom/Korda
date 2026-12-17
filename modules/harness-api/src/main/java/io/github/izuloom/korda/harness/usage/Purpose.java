package io.github.izuloom.korda.harness.usage;

/**
 * Functional purpose attributed to a model call at invocation time.
 */
public enum Purpose {
    /** Primary user-facing assistant answer. */
    ANSWER,
    /** Delegated subagent invocation. */
    SUBAGENT,
    /** Metered context compaction step. */
    COMPACT,
    /** Retrieval candidate reranking step. */
    RERANK,
    /** Context preparation or counting step. */
    CONTEXT,
    /** Knowledge indexing or embedding step. */
    INDEX,
    /** Explicit context cache lifecycle management. */
    CACHE,
    /** Host-defined or uncategorized purpose. */
    OTHER
}
