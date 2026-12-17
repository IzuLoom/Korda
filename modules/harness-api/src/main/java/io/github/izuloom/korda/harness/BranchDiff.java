package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Optional;

/**
 * Structural comparison between two branches reporting their shared ancestor and divergent suffixes.
 *
 * @param ancestor the optional lowest common ancestor message shared by both branches
 * @param left immutable ordered list of message identifiers unique to the left branch
 * @param right immutable ordered list of message identifiers unique to the right branch
 */
public record BranchDiff(
        Optional<MessageId> ancestor,
        List<MessageId> left,
        List<MessageId> right) {

    /** Validates the optional ancestor and defensively copies both suffix lists. */
    public BranchDiff {
        Validation.requireOptional(ancestor, "ancestor");
        left = Validation.copyList(left, "left");
        right = Validation.copyList(right, "right");
    }
}
