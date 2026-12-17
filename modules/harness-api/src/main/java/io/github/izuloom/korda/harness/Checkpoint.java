package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable durable checkpoint capturing a run boundary, digest bindings, and pending tools for
 * verified resumption or branch restoration.
 *
 * @param id the checkpoint identifier
 * @param runId the originating run identifier
 * @param branchId the branch identifier bound to the checkpoint
 * @param head the committed branch head at the checkpoint boundary
 * @param cursor the stream resume cursor at the checkpoint boundary
 * @param seq the nonnegative durable event sequence number captured
 * @param agentVersion non-blank agent version string
 * @param model the model reference pinned at the checkpoint
 * @param invocationRef non-blank driver invocation reference
 * @param sessionRef non-blank driver session reference
 * @param pendingTools immutable set of tool call identifiers unresolved at the checkpoint
 * @param workspace the optional workspace binding captured at the checkpoint
 * @param stateDigest lowercase SHA-256 hex digest of the serialized checkpoint state
 * @param objectDigests immutable set of lowercase SHA-256 hex digests for referenced objects
 * @param schemaVersion positive checkpoint schema version
 * @param createdAt UTC instant when the checkpoint was created
 */
public record Checkpoint(
        CheckpointId id,
        RunId runId,
        BranchId branchId,
        Head head,
        Cursor cursor,
        long seq,
        String agentVersion,
        ModelRef model,
        String invocationRef,
        String sessionRef,
        Set<ToolCallId> pendingTools,
        Optional<WorkspaceBinding> workspace,
        String stateDigest,
        Set<String> objectDigests,
        int schemaVersion,
        Instant createdAt) {

    /** Validates all checkpoint fields, digests, and defensively copies collection sets. */
    public Checkpoint {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(head, "head");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNegative(seq, "seq");
        Validation.requireNonBlank(agentVersion, "agentVersion");
        Validation.requireNonNull(model, "model");
        Validation.requireNonBlank(invocationRef, "invocationRef");
        Validation.requireNonBlank(sessionRef, "sessionRef");
        pendingTools = Validation.copySet(pendingTools, "pendingTools");
        Validation.requireOptional(workspace, "workspace");
        Validation.requireSha256(stateDigest, "stateDigest");
        objectDigests = Validation.copySet(objectDigests, "objectDigests");
        for (String digest : objectDigests) {
            Validation.requireSha256(digest, "objectDigests element");
        }
        Validation.requirePositive(schemaVersion, "schemaVersion");
        Validation.requireNonNull(createdAt, "createdAt");
    }
}
