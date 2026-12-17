package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped service for creating, listing, inspecting, verifying, and restoring durable run checkpoints.
 *
 * <p>Verification checks all referenced objects, versions, and current grants prior to restoration.
 * Restoring as a branch creates an authorized branch without replaying effects or resuming execution.</p>
 */
public interface Checkpoints {

    /**
     * Captures a durable checkpoint at the current committed event boundary of a run.
     *
     * @param run the run identifier to checkpoint
     * @param caller the authenticated caller context
     * @return a completion stage yielding the saved checkpoint
     */
    CompletionStage<Checkpoint> create(RunId run, CallContext caller);

    /**
     * Lists authorized checkpoints belonging to a run.
     *
     * @param run the run identifier
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of checkpoints
     */
    CompletionStage<Page<Checkpoint>> list(RunId run, Cursor cursor, CallContext caller);

    /**
     * Retrieves metadata for a specific checkpoint.
     *
     * @param id the checkpoint identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the checkpoint metadata
     */
    CompletionStage<Checkpoint> inspect(CheckpointId id, CallContext caller);

    /**
     * Verifies all object digests, versions, and current caller grants associated with a checkpoint.
     *
     * @param id the checkpoint identifier to verify
     * @param caller the authenticated caller context
     * @return a completion stage yielding the verification result
     */
    CompletionStage<Verification> verify(CheckpointId id, CallContext caller);

    /**
     * Restores authorized history from a verified checkpoint onto a new branch without effect replay.
     *
     * @param id the checkpoint identifier to restore
     * @param head the expected target head for compare-and-set verification
     * @param caller the authenticated caller context
     * @return a completion stage yielding the newly created branch
     */
    CompletionStage<Branch> restoreAsBranch(CheckpointId id, Head head, CallContext caller);
}
