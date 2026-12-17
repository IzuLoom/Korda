package io.github.izuloom.korda.harness;

/**
 * Capability flags evaluated during {@link ModelCatalog} verification and filtering.
 */
public enum ModelFeature {

    /** Standard content generation. */
    GENERATE,

    /** Incremental streaming response delivery. */
    STREAM,

    /** Function or tool calling support. */
    TOOLS,

    /** Multimodal media input support. */
    MEDIA,

    /** Schema-constrained structured output generation. */
    STRUCTURED_OUTPUT,

    /** Explicit reasoning or thinking mode support. */
    THINKING,

    /** Context caching support. */
    CACHE,

    /** Authoritative token counting support. */
    COUNT,

    /** Vector embedding generation support. */
    EMBED
}
