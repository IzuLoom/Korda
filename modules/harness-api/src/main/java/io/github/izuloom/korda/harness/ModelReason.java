package io.github.izuloom.korda.harness;

/**
 * Reason code summarizing the availability outcome of a {@link ModelCheck}.
 */
public enum ModelReason {

    /** Model is verified and available for the requested features. */
    AVAILABLE,

    /** Required SDK integration path is absent in the host runtime. */
    SDK_PATH_MISSING,

    /** Configured ADK runtime does not support the requested model or feature. */
    ADK_UNSUPPORTED,

    /** Model is unavailable in the requested serving region or location. */
    REGION_UNAVAILABLE,

    /** Caller or service identity lacks IAM permission for the model. */
    IAM_DENIED,

    /** Verification or access was rejected due to rate limiting. */
    RATE_LIMITED,

    /** Referenced model or explicit version is not recognized. */
    MODEL_UNKNOWN,

    /** Capability check could not be authoritatively verified. */
    UNVERIFIED
}
