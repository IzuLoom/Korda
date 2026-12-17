package io.github.izuloom.korda.skills;

/**
 * Stable failure categories reported by {@link SkillException} across catalog operations.
 */
public enum SkillError {
    /** The catalog has been closed and rejects further work. */
    CLOSED,
    /** An activation or disable expected revision did not match the live revision. */
    CONFLICT,
    /** The backing source violated immutability, no-follow, or case-collision safety rules. */
    UNSAFE_SOURCE,
    /** External provenance or {@link TrustPolicy} rejected or failed for the operation. */
    UNTRUSTED,
    /** Required permissions, live activation binding, scope, or declared path authorization failed. */
    DENIED,
    /** The skill's compatibility metadata did not match the trusted manifest or policy. */
    INCOMPATIBLE,
    /** Frontmatter syntax, UTF-8 encoding, name matching, or manifest structure was invalid. */
    MALFORMED,
    /** A package count, file count, byte size, metadata, event, or concurrent read ceiling was exceeded. */
    LIMIT,
    /** Observed manifest or streamed file lengths or SHA-256 digests did not match pinned values. */
    DIGEST_CHANGED,
    /** The requested skill was absent or not visible to the caller scope. */
    NOT_FOUND,
    /** A backing source I/O failure, cancellation, or executor rejection prevented completion. */
    IO
}
