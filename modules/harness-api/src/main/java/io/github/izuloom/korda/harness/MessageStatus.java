package io.github.izuloom.korda.harness;

/**
 * Visibility and retention status of a committed {@link Message}.
 */
public enum MessageStatus {

    /** Committed and visible to authorized readers. */
    COMMITTED,

    /** Sensitive content has been redacted while preserving message structure. */
    REDACTED,

    /** Message payload has been removed and replaced by a tombstone marker. */
    TOMBSTONED
}
