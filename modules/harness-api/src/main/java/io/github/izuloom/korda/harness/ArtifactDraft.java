package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;

/**
 * Draft metadata used to bind a verified staged {@link Blob} into a new immutable artifact version.
 *
 * <p>The initial version of a logical artifact uses {@code expectedRevision == 0}.</p>
 *
 * @param logicalId the logical artifact identifier (1 to 128 ASCII identifier characters)
 * @param expectedRevision the expected nonnegative revision of the logical artifact
 * @param runId the originating run identifier
 * @param toolCallId the optional originating tool call identifier
 * @param producer non-blank identifier of the component producing the artifact
 * @param mediaType non-blank media type describing the staged content
 * @param blob the verified SHA-256 content reference
 * @param policyRef non-blank retention or access policy reference
 * @param expiresAt the UTC instant when the artifact version expires
 */
public record ArtifactDraft(
        String logicalId,
        long expectedRevision,
        RunId runId,
        Optional<ToolCallId> toolCallId,
        String producer,
        String mediaType,
        Blob blob,
        String policyRef,
        Instant expiresAt) {

    /** Validates all artifact draft fields synchronously. */
    public ArtifactDraft {
        Validation.requireId(logicalId, "logicalId");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(runId, "runId");
        Validation.requireOptional(toolCallId, "toolCallId");
        Validation.requireNonBlank(producer, "producer");
        Validation.requireNonBlank(mediaType, "mediaType");
        Validation.requireNonNull(blob, "blob");
        Validation.requireNonBlank(policyRef, "policyRef");
        Validation.requireNonNull(expiresAt, "expiresAt");
    }
}
