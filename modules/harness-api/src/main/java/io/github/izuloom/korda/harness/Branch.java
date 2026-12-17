package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Immutable snapshot of a session branch, its fork lineage, current head, and optional model binding.
 *
 * @param id the branch identifier
 * @param sessionId the owning session identifier
 * @param parent the optional parent branch identifier if forked
 * @param forkPoint the optional message identifier where this branch forked from its parent
 * @param head the current branch head message and revision
 * @param model the optional model selection pinned to this branch
 */
public record Branch(
        BranchId id,
        SessionId sessionId,
        Optional<BranchId> parent,
        Optional<MessageId> forkPoint,
        Head head,
        Optional<ModelSelection> model) {

    /** Validates all branch components synchronously. */
    public Branch {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireOptional(parent, "parent");
        Validation.requireOptional(forkPoint, "forkPoint");
        Validation.requireNonNull(head, "head");
        Validation.requireOptional(model, "model");
    }
}
