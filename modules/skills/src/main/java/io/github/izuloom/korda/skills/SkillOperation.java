package io.github.izuloom.korda.skills;

/**
 * Catalog operations evaluated by {@link TrustPolicy} before accessing package sources or exposing
 * verified bytes.
 */
public enum SkillOperation {
    /** Enumerating authorized skill headers in a caller scope. */
    DISCOVER,
    /** Reading the progressive-disclosure header of one named skill. */
    INSPECT,
    /** Streaming and verifying every pinned file in a skill manifest. */
    VERIFY,
    /** Resolving and verifying a skill pinned to an expected manifest digest. */
    RESOLVE,
    /** Activating a verified skill snapshot at an expected per-scope revision. */
    ACTIVATE,
    /** Disabling a skill at an expected per-scope revision and revoking active handles. */
    DISABLE,
    /** Reading verified bytes of a declared resource under a live activation. */
    READ
}
