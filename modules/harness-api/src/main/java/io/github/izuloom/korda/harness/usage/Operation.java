package io.github.izuloom.korda.harness.usage;

/**
 * Provider operation category for a metered usage fact.
 *
 * <p>Operations carry distinct accounting units and are never summed together across categories.</p>
 */
public enum Operation {
    /** Content generation request. */
    GENERATE,
    /** Explicit token-counting request. */
    COUNT,
    /** Embedding generation request. */
    EMBED,
    /** Context cache creation request. */
    CACHE_CREATE,
    /** Context cache deletion request. */
    CACHE_DELETE,
    /** Bidirectional live session request. */
    LIVE
}
