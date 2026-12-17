package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Sealed algebra of immutable message content parts.
 *
 * <p>Part identifiers are unique within a single message. Public history retains only safe projections
 * of tool invocations and results; raw user or model text is redacted from {@link Object#toString()}.
 */
public sealed interface Part permits Part.Text, Part.Attachment, Part.Invocation, Part.Result, Part.Reference, Part.Artifact {
    /**
     * Returns the message-scoped identifier of this part.
     *
     * @return non-blank part identifier
     */
    String id();

    /**
     * Plain UTF-8 text content part.
     *
     * @param id non-blank message-scoped part identifier
     * @param text valid UTF-8 text content, redacted in {@link #toString()}
     */
    record Text(String id, String text) implements Part {
        /**
         * Validates that {@code id} is non-blank and {@code text} is valid UTF-8.
         *
         * @throws NullPointerException if {@code id} or {@code text} is null
         * @throws IllegalArgumentException if {@code id} is blank or {@code text} contains unpaired surrogates
         */
        public Text {
            Validation.requireNonBlank(id, "id");
            Validation.requireUtf8(text, "text");
        }

        /**
         * Returns a diagnostic string with the raw text redacted.
         *
         * @return safe string representation omitting raw text
         */
        @Override
        public final String toString() {
            return "Text[id=" + id + ", text=<redacted>]";
        }
    }

    /**
     * Binary or structured blob attachment part referenced by content digest.
     *
     * @param id non-blank message-scoped part identifier
     * @param blob verified content-addressed blob reference
     * @param mediaType non-blank MIME media type of the attachment
     */
    record Attachment(String id, Blob blob, String mediaType) implements Part {
        /**
         * Validates non-null components and non-blank {@code id} and {@code mediaType}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code id} or {@code mediaType} is blank or malformed
         */
        public Attachment {
            Validation.requireNonBlank(id, "id");
            Validation.requireNonNull(blob, "blob");
            Validation.requireNonBlank(mediaType, "mediaType");
        }
    }

    /**
     * Safe history projection of a requested tool invocation.
     *
     * @param id non-blank message-scoped part identifier
     * @param callId durable identifier of the tool call
     * @param key registered tool key invoked
     * @param argumentsDigest lowercase 64-character SHA-256 hex digest of canonical tool arguments
     */
    record Invocation(String id, ToolCallId callId, ToolKey key, String argumentsDigest) implements Part {
        /**
         * Validates non-null references, non-blank {@code id}, and lowercase SHA-256 {@code argumentsDigest}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code id} is blank or {@code argumentsDigest} is not valid SHA-256 hex
         */
        public Invocation {
            Validation.requireNonBlank(id, "id");
            Validation.requireNonNull(callId, "callId");
            Validation.requireNonNull(key, "key");
            Validation.requireSha256(argumentsDigest, "argumentsDigest");
        }
    }

    /**
     * Safe history projection of a completed tool call outcome.
     *
     * @param id non-blank message-scoped part identifier
     * @param callId durable identifier of the corresponding tool call
     * @param status terminal status of the tool call
     * @param summary UTF-8 safe summary of the tool outcome, redacted in {@link #toString()}
     */
    record Result(String id, ToolCallId callId, ToolStatus status, String summary) implements Part {
        /**
         * Validates non-null components, non-blank {@code id}, and UTF-8 {@code summary}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code id} is blank or {@code summary} contains unpaired surrogates
         */
        public Result {
            Validation.requireNonBlank(id, "id");
            Validation.requireNonNull(callId, "callId");
            Validation.requireNonNull(status, "status");
            Validation.requireUtf8(summary, "summary");
        }

        /**
         * Returns a diagnostic string with the summary text redacted.
         *
         * @return safe string representation omitting the result summary
         */
        @Override
        public final String toString() {
            return "Result[id=" + id + ", callId=" + callId + ", status=" + status + ", summary=<redacted>]";
        }
    }

    /**
     * Grounded citation reference part linking to an authorized source chunk.
     *
     * @param id non-blank message-scoped part identifier
     * @param citation immutable source citation
     */
    record Reference(String id, Citation citation) implements Part {
        /**
         * Validates non-blank {@code id} and non-null {@code citation}.
         *
         * @throws NullPointerException if {@code id} or {@code citation} is null
         * @throws IllegalArgumentException if {@code id} is blank or malformed
         */
        public Reference {
            Validation.requireNonBlank(id, "id");
            Validation.requireNonNull(citation, "citation");
        }
    }

    /**
     * Versioned artifact reference part bound to a persisted artifact version.
     *
     * @param id non-blank message-scoped part identifier
     * @param artifactId version-specific artifact identifier
     * @param version nonnegative artifact version number
     */
    record Artifact(String id, ArtifactId artifactId, long version) implements Part {
        /**
         * Validates non-blank {@code id}, non-null {@code artifactId}, and nonnegative {@code version}.
         *
         * @throws NullPointerException if {@code id} or {@code artifactId} is null
         * @throws IllegalArgumentException if {@code id} is blank or {@code version} is negative
         */
        public Artifact {
            Validation.requireNonBlank(id, "id");
            Validation.requireNonNull(artifactId, "artifactId");
            Validation.requireNonNegative(version, "version");
        }
    }
}
