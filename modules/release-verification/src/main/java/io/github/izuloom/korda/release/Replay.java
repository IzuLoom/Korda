package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Duration;
import java.util.Objects;

/**
 * One immutable scheduled replay entry referencing a host-verified fixture under the runner's
 * immutable fixture root.
 *
 * <p>Locators use root-relative POSIX names and the same no-alias rules as candidate manifests; URIs
 * and remote fetches are never performed. Instances are immutable and thread-safe, with standard
 * component-based {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param index nonnegative original logical operation index
 * @param fixtureRef normalized relative POSIX path under the host fixture root
 * @param fixtureHash expected lowercase 64-hex SHA-256 of the raw fixture bytes
 * @param offset nonnegative launch delay relative to replay start
 */
public record Replay(long index, String fixtureRef, String fixtureHash, Duration offset) {

    /**
     * Validates replay index, relative locator, SHA-256 digest, and nonnegative offset.
     *
     * @param index nonnegative original logical index
     * @param fixtureRef normalized relative POSIX fixture locator
     * @param fixtureHash expected lowercase 64-hex SHA-256 digest
     * @param offset nonnegative relative launch delay
     * @throws NullPointerException if {@code fixtureRef}, {@code fixtureHash}, or {@code offset} is null
     * @throws IllegalArgumentException if any field fails shape or range validation
     */
    public Replay {
        if (index < 0L) {
            throw new IllegalArgumentException("index must be nonnegative: " + index);
        }
        Validation.requireRelativePosixPath(fixtureRef, "fixtureRef");
        Validation.requireSha256(fixtureHash, "fixtureHash");
        Objects.requireNonNull(offset, "offset");
        if (offset.isNegative()) {
            throw new IllegalArgumentException("offset must be nonnegative: " + offset);
        }
    }
}
