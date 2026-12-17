package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;
import java.time.Instant;

/**
 * Immutable snapshot of a harness conversation session and its branch roots.
 *
 * <p>Every session belongs to a single {@code (namespace, subject, app)} partition, maintains an
 * immutable {@code defaultBranch}, tracks the user's {@code selectedBranch} preference, and obeys
 * host-supplied positive {@code retention}.
 *
 * @param id durable session identifier
 * @param app non-blank application identifier owning this session
 * @param subject non-blank authenticated owner subject
 * @param namespace non-blank tenant or isolation namespace
 * @param title non-blank session display title
 * @param revision nonnegative optimistic concurrency revision
 * @param defaultBranch identifier of the initial branch created with this session
 * @param selectedBranch identifier of the currently selected branch preference
 * @param retention positive host-supplied retention duration
 * @param state current lifecycle state of the session
 * @param createdAt UTC timestamp at which the session was created
 */
public record Session(
        SessionId id,
        String app,
        String subject,
        String namespace,
        String title,
        long revision,
        BranchId defaultBranch,
        BranchId selectedBranch,
        Duration retention,
        SessionState state,
        Instant createdAt) {
    /**
     * Validates non-null components, non-blank strings, nonnegative {@code revision}, and positive {@code retention}.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if any string is blank, {@code revision} is negative, or {@code retention} is not positive
     */
    public Session {
        Validation.requireNonNull(id, "id");
        Validation.requireNonBlank(app, "app");
        Validation.requireNonBlank(subject, "subject");
        Validation.requireNonBlank(namespace, "namespace");
        Validation.requireNonBlank(title, "title");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNull(defaultBranch, "defaultBranch");
        Validation.requireNonNull(selectedBranch, "selectedBranch");
        Validation.requirePositiveDuration(retention, "retention");
        Validation.requireNonNull(state, "state");
        Validation.requireNonNull(createdAt, "createdAt");
    }
}
