package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped service for inspecting, deciding, and revoking tool approval grants.
 *
 * <p>Implementations reauthorize every operation against the caller context, verify exact request
 * digests prior to grant consumption, and request cancellation of outstanding work upon revocation.</p>
 */
public interface Approvals {

    /**
     * Fetches the current view of an approval request.
     *
     * @param id the approval identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the current approval view
     */
    CompletionStage<ApprovalView> get(ApprovalId id, CallContext caller);

    /**
     * Records an allow or deny decision against a pending approval request.
     *
     * @param decision the decision payload carrying expected revision, digest, uses, and expiry
     * @param caller the authenticated caller context
     * @return a completion stage yielding the committed decision receipt
     */
    CompletionStage<DecisionReceipt> decide(ApprovalDecision decision, CallContext caller);

    /**
     * Revokes an existing approval to prevent future use and trigger cancellation of active work.
     *
     * @param id the approval identifier
     * @param expectedRevision the expected nonnegative revision for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the revocation receipt
     */
    CompletionStage<DecisionReceipt> revoke(ApprovalId id, long expectedRevision, CallContext caller);
}
