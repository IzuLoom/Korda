package io.github.izuloom.korda.harness.adk;

/**
 * Policy-gated action categories evaluated by {@link PolicyService}.
 *
 * <p>Local {@link #AUTHORIZE} decisions never substitute for explicit outbound {@link #EGRESS},
 * {@link #COUNT}, {@link #GENERATE}, {@link #TOOL}, {@link #RETRIEVE}, {@link #ARTIFACT},
 * {@link #RESUME}, or {@link #AUDIT} gates.</p>
 */
public enum Action {
    /** General non-transport authorization for local harness port operations. */
    AUTHORIZE,
    /** Outbound network transfer gate to an approved Google Cloud endpoint or return transfer. */
    EGRESS,
    /** Cloud token-counting gate for exact pre-dispatch capacity calculation. */
    COUNT,
    /** Model content generation dispatch gate. */
    GENERATE,
    /** Tool preparation, approval, or execution dispatch gate. */
    TOOL,
    /** Authorized retrieval read gate. */
    RETRIEVE,
    /** Authorized artifact read or export gate. */
    ARTIFACT,
    /** Durable checkpoint resume eligibility and continuation gate. */
    RESUME,
    /** Restricted audit, raw usage inspection, or journal maintenance gate. */
    AUDIT
}
