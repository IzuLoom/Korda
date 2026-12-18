package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable metadata descriptor referencing one encrypted immutable object stored in a
 * {@link SessionJournal}.
 *
 * <p>{@code objectRef} is an opaque base64url object handle (never a filesystem path or URL).
 * {@code keyVersion} identifies the immutable per-object data key ID and never changes during
 * wrapping-key rotation.</p>
 *
 * @param objectRef opaque safe object identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param digest lowercase 64-character SHA-256 hex digest of the authenticated plaintext bytes
 * @param keyVersion non-blank immutable per-object data key identifier
 * @param length exact plaintext byte length in {@code [1, 4194304]}
 */
public record ProtectedValue(String objectRef, String digest, String keyVersion, long length) {

    /**
     * Validates object reference grammar, SHA-256 hex digest, non-blank key version, and byte
     * length bounds synchronously.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if any field fails format or range validation
     */
    public ProtectedValue {
        AdkChecks.requireObjectRef(objectRef, "objectRef");
        AdkChecks.requireSha256(digest, "digest");
        AdkChecks.requireNonBlank(keyVersion, "keyVersion");
        AdkChecks.requireRange(length, 1L, AdkChecks.MAX_JOURNAL_BYTES, "length");
    }
}
