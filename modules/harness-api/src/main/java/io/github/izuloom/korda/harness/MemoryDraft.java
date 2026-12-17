package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Uncommitted memory payload specifying scope, text content, provenance, consent, and expiry.
 *
 * <p>The {@code text} content is redacted by {@link #toString()} so raw user memory content is
 * never emitted in diagnostics or logs.</p>
 *
 * @param scope the namespace, subject, and collection owning this memory
 * @param text non-blank UTF-8 memory text
 * @param source non-blank provenance label identifying where this memory originated
 * @param consentRef non-blank consent record reference authorizing retention
 * @param expiresAt UTC instant when this memory expires
 */
public record MemoryDraft(
        MemoryScope scope,
        String text,
        String source,
        String consentRef,
        Instant expiresAt) {

    /** Validates all memory draft fields synchronously. */
    public MemoryDraft {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonBlank(text, "text");
        Validation.requireNonBlank(source, "source");
        Validation.requireNonBlank(consentRef, "consentRef");
        Validation.requireNonNull(expiresAt, "expiresAt");
    }

    /**
     * Returns a redacted diagnostic representation that omits the raw memory text.
     *
     * @return a redacted string summary of this memory draft
     */
    @Override
    public final String toString() {
        return "MemoryDraft[scope=" + scope
                + ", text=<redacted>"
                + ", source=" + source
                + ", consentRef=" + consentRef
                + ", expiresAt=" + expiresAt + "]";
    }
}
