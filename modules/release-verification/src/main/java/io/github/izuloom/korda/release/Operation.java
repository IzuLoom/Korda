package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable execution context passed to a single {@link Check} callback invocation.
 *
 * <p>Supplies the zero-based global logical index, deterministic signed seed, absolute UTC
 * deadline (the earlier of per-operation and scenario run limits), and optional verified fixture
 * reference (present only for replay operations). Instances are immutable and thread-safe, with
 * standard component-based {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param index zero-based nonnegative global logical operation index
 * @param seed deterministic signed 64-bit operation seed
 * @param deadline absolute UTC deadline for this operation
 * @param fixtureRef optional normalized relative POSIX fixture locator for replay operations
 */
public record Operation(long index, long seed, Instant deadline, Optional<String> fixtureRef) {

    /**
     * Validates index, deadline, and optional fixture locator shape.
     *
     * @param index zero-based nonnegative logical index
     * @param seed deterministic signed operation seed
     * @param deadline absolute UTC deadline
     * @param fixtureRef optional relative POSIX fixture locator
     * @throws NullPointerException if {@code deadline} or {@code fixtureRef} is null
     * @throws IllegalArgumentException if {@code index} is negative or {@code fixtureRef} is malformed
     */
    public Operation {
        if (index < 0L) {
            throw new IllegalArgumentException("index must be nonnegative: " + index);
        }
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(fixtureRef, "fixtureRef");
        if (fixtureRef.isPresent()) {
            Validation.requireRelativePosixPath(fixtureRef.get(), "fixtureRef");
        }
    }
}
