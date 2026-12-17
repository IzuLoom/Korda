package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Optimistic concurrency mutation payload for {@link Sessions} rename, archive, delete, and restore operations.
 *
 * <p>Rename requires a present non-blank {@code title}; archive, delete, and restore omit {@code title}.
 *
 * @param id durable identifier of the target session
 * @param expectedRevision nonnegative session revision expected by the caller
 * @param title optional replacement non-blank title (present only for rename)
 */
public record SessionChange(SessionId id, long expectedRevision, Optional<String> title) {
    /**
     * Validates non-null {@code id} and {@code title}, nonnegative {@code expectedRevision}, and non-blank title when present.
     *
     * @throws NullPointerException if {@code id} or {@code title} is null
     * @throws IllegalArgumentException if {@code expectedRevision} is negative or {@code title} is present and blank
     */
    public SessionChange {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireOptional(title, "title");
        title.ifPresent(t -> Validation.requireNonBlank(t, "title"));
    }
}
