package io.github.izuloom.korda.harness;

/**
 * Capability support status reported by {@link ModelCheck} for each {@link ModelFeature}.
 *
 * <p>Mandatory features must be authoritatively {@link #SUPPORTED}; never infer support from {@link #UNKNOWN}.
 */
public enum Support {
    /** The model capability is authoritatively verified as supported. */
    SUPPORTED,
    /** The model capability is authoritatively verified as unsupported. */
    UNSUPPORTED,
    /** Support could not be authoritatively verified and must not be assumed. */
    UNKNOWN
}
