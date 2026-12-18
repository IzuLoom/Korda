package io.github.izuloom.korda.harness.adk;

import java.util.concurrent.CompletionStage;

/**
 * Trusted host-owned policy decision point gating local operations, outbound Cloud egress, token
 * counting, model generation, tool dispatch, return transfer, resume, and audit operations.
 *
 * <p>Policy evaluation fails closed: exceptional stages, null decisions, expired decisions, or
 * mismatched grant revisions are treated as denials.</p>
 */
public interface PolicyService {
    /**
     * Evaluates whether {@code scope} is explicitly authorized to perform {@code action} on
     * {@code target} with canonical payload fingerprint {@code input}.
     *
     * @param action policy action category being gated
     * @param scope immutable authenticated caller scope
     * @param input canonical request digest, policy version, and request identifier
     * @param target operation and resource target descriptor
     * @return stage completing with an explicit {@link Decision}
     */
    CompletionStage<Decision> evaluate(Action action, Scope scope, InputDigest input, Target target);
}
