package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Retrieval result item referencing a source chunk, scalar locator, score, and content payload.
 *
 * <p>Exactly one of {@code text} or {@code blob} must be present. Inline text is redacted by
 * {@link #toString()} to avoid leaking user or document content in diagnostics.</p>
 *
 * @param chunkId non-blank chunk identifier within the source
 * @param source the versioned source reference
 * @param locator the scalar-offset locator within the source
 * @param text optional UTF-8 text payload, mutually exclusive with {@code blob}
 * @param blob optional content-addressed blob payload, mutually exclusive with {@code text}
 * @param scoreKind non-blank name of the scoring metric
 * @param direction whether higher or lower scores rank better under {@code scoreKind}
 * @param score finite numeric score in the declared metric
 * @param digest lowercase SHA-256 hex digest of the hit content
 */
public record Hit(
        String chunkId,
        SourceRef source,
        Locator locator,
        Optional<String> text,
        Optional<Blob> blob,
        String scoreKind,
        Direction direction,
        double score,
        String digest) {

    /** Validates mutual exclusion of text and blob, finite score, and digest synchronously. */
    public Hit {
        Validation.requireNonBlank(chunkId, "chunkId");
        Validation.requireNonNull(source, "source");
        Validation.requireNonNull(locator, "locator");
        Validation.requireOptional(text, "text");
        Validation.requireOptional(blob, "blob");
        if (text.isPresent() == blob.isPresent()) {
            throw new IllegalArgumentException("exactly one of text or blob must be present");
        }
        text.ifPresent(value -> Validation.requireUtf8(value, "text"));
        Validation.requireNonBlank(scoreKind, "scoreKind");
        Validation.requireNonNull(direction, "direction");
        Validation.requireFinite(score, "score");
        Validation.requireSha256(digest, "digest");
    }

    /**
     * Returns a redacted diagnostic representation that omits inline text content.
     *
     * @return a redacted string summary of this retrieval hit
     */
    @Override
    public final String toString() {
        return "Hit[chunkId=" + chunkId
                + ", source=" + source
                + ", locator=" + locator
                + ", text=" + (text.isPresent() ? "<redacted>" : "Optional.empty")
                + ", blob=" + blob
                + ", scoreKind=" + scoreKind
                + ", direction=" + direction
                + ", score=" + score
                + ", digest=" + digest + "]";
    }
}
