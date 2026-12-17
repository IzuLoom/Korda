package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Committed head pointer of a branch identifying its last message and revision.
 *
 * <p>An empty branch carries an absent {@code messageId}.</p>
 *
 * @param messageId optional identifier of the last committed message on the branch
 * @param revision nonnegative monotonic branch revision
 */
public record Head(Optional<MessageId> messageId, long revision) {

    /** Validates the optional message identifier and nonnegative revision synchronously. */
    public Head {
        Validation.requireOptional(messageId, "messageId");
        Validation.requireNonNegative(revision, "revision");
    }
}
