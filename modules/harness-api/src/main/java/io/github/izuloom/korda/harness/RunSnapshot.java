package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.Coverage;
import java.util.List;
import java.util.Optional;

/**
 * Immutable point-in-time view of a run's lifecycle state, event position, active approvals, and usage status.
 *
 * <p>Returned by {@link Runs#get(RunId, CallContext)}, {@link RunHandle#snapshot()},
 * {@link RunHandle#completion()}, and terminal {@link RunEvent.RunFinished} events.
 *
 * @param id durable run identifier
 * @param sessionId owning session identifier
 * @param branchId target branch identifier
 * @param state current run lifecycle state
 * @param revision nonnegative run revision
 * @param head branch head observed with this snapshot
 * @param lastSeq nonnegative sequence number of the latest durable event in this run
 * @param cursor exclusive resume cursor corresponding to {@code lastSeq}
 * @param activeApprovalIds immutable list of currently pending approval identifiers
 * @param pendingExecutions immutable list of non-blank unresolved external execution identifiers
 * @param usageRevision nonnegative usage ledger revision reflected by this snapshot
 * @param usageCompleteness coverage status of metered usage for this run
 * @param problem optional safe {@link Problem} describing run failure or cancellation cause
 * @param finalMessageId optional committed final assistant message identifier
 */
public record RunSnapshot(
        RunId id,
        SessionId sessionId,
        BranchId branchId,
        RunState state,
        long revision,
        Head head,
        long lastSeq,
        Cursor cursor,
        List<ApprovalId> activeApprovalIds,
        List<String> pendingExecutions,
        long usageRevision,
        Coverage usageCompleteness,
        Optional<Problem> problem,
        Optional<MessageId> finalMessageId) {
    /**
     * Validates non-null components, nonnegative sequences/revisions, non-blank execution references,
     * and defensively copies lists.
     *
     * @throws NullPointerException if any component or list element is null
     * @throws IllegalArgumentException if any revision or sequence is negative, or any pending execution ID is blank
     */
    public RunSnapshot {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(state, "state");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNull(head, "head");
        Validation.requireNonNegative(lastSeq, "lastSeq");
        Validation.requireNonNull(cursor, "cursor");
        activeApprovalIds = Validation.copyList(activeApprovalIds, "activeApprovalIds");
        pendingExecutions = Validation.copyList(pendingExecutions, "pendingExecutions");
        for (String exec : pendingExecutions) {
            Validation.requireNonBlank(exec, "pendingExecutions element");
        }
        Validation.requireNonNegative(usageRevision, "usageRevision");
        Validation.requireNonNull(usageCompleteness, "usageCompleteness");
        Validation.requireOptional(problem, "problem");
        Validation.requireOptional(finalMessageId, "finalMessageId");
    }
}
