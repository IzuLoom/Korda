package io.github.izuloom.korda.harness.usage;

/**
 * Epistemic state of a token {@link Count}.
 */
public enum CountState {
    /** Value is unavailable and requires an explanatory reason. */
    UNKNOWN,
    /** Dimension does not apply to this operation and requires an explanatory reason. */
    NOT_APPLICABLE,
    /** Value is a local or provisional estimate not suitable for hard admission or confirmed totals. */
    ESTIMATED,
    /** Value was measured by an official counting endpoint for an exact request digest. */
    COUNTED,
    /** Value was authoritatively confirmed by the provider for a physical attempt. */
    CONFIRMED,
    /** Value was deterministically derived from other validated counts. */
    DERIVED
}
