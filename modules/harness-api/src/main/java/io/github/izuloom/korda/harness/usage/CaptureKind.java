package io.github.izuloom.korda.harness.usage;

/**
 * Classification of how a raw usage evidence artifact was captured.
 */
public enum CaptureKind {
    /** Redacted usage subtree captured directly from the provider wire protocol. */
    WIRE_USAGE,
    /** Normalized usage snapshot serialized from a provider SDK object. */
    SDK_SNAPSHOT
}
