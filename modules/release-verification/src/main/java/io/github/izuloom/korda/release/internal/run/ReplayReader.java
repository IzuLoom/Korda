package io.github.izuloom.korda.release.internal.run;

import io.github.izuloom.korda.release.Replay;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Validates immutable replay timelines and verifies every referenced fixture file against its
 * declared SHA-256 under the host-configured {@code fixtureRoot} prior to scheduling callbacks.
 */
public final class ReplayReader {

    /** Prevents instantiation of this stateless replay validator. */
    private ReplayReader() {}

    /**
     * One validated replay step paired with its verified file length and hash.
     *
     * @param replay validated replay descriptor
     * @param offsetNanos nonnegative launch delay in nanoseconds
     * @param verifiedSize verified fixture byte length
     */
    public record VerifiedStep(Replay replay, long offsetNanos, long verifiedSize) {
        /**
         * Validates step components.
         *
         * @param replay replay record
         * @param offsetNanos nonnegative offset in nanoseconds
         * @param verifiedSize verified byte size
         */
        public VerifiedStep {
            Objects.requireNonNull(replay, "replay");
            if (offsetNanos < 0L || verifiedSize < 0L) {
                throw new IllegalArgumentException("offsetNanos and verifiedSize must be nonnegative");
            }
        }
    }

    /**
     * Validates that {@code inputs} is nonempty, has strictly increasing indices and nondecreasing
     * offsets, resolves every fixture relative to {@code realFixtureRoot} with no symlink or
     * traversal aliases, and verifies every fixture's raw SHA-256 against
     * {@link Replay#fixtureHash()}.
     *
     * @param realFixtureRoot verified canonical fixture root directory
     * @param inputs replay timeline supplied by the caller
     * @return immutable list of verified replay steps
     */
    public static List<VerifiedStep> validateAndVerify(Path realFixtureRoot, List<Replay> inputs) {
        Objects.requireNonNull(realFixtureRoot, "realFixtureRoot");
        Objects.requireNonNull(inputs, "inputs");
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("Replay inputs must not be empty");
        }
        List<VerifiedStep> steps = new ArrayList<>(inputs.size());
        long prevIndex = -1L;
        Duration prevOffset = null;
        for (Replay item : inputs) {
            Objects.requireNonNull(item, "replay element");
            if (item.index() <= prevIndex) {
                throw new IllegalArgumentException(
                        "Replay indices must be strictly increasing: " + prevIndex + " then " + item.index());
            }
            if (prevOffset != null && item.offset().compareTo(prevOffset) < 0) {
                throw new IllegalArgumentException(
                        "Replay offsets must be nondecreasing: " + prevOffset + " then " + item.offset());
            }
            prevIndex = item.index();
            prevOffset = item.offset();

            long offsetNanos;
            try {
                offsetNanos = Math.addExact(
                        Math.multiplyExact(item.offset().getSeconds(), 1_000_000_000L),
                        item.offset().getNano());
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("Replay offset overflow: " + item.offset(), ex);
            }

            Path resolved;
            try {
                resolved = SecureFiles.resolveUnderRoot(realFixtureRoot, item.fixtureRef());
            } catch (IOException ex) {
                throw new IllegalArgumentException("Invalid or aliased replay fixture: " + item.fixtureRef(), ex);
            }

            SecureFiles.FileHash hash;
            try {
                hash = SecureFiles.streamHashRegularFile(resolved, SecureFiles.MAX_CANDIDATE_TOTAL_BYTES);
            } catch (IOException ex) {
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                if (msg.contains("Symbolic link") || msg.contains("Hard-link")) {
                    throw new IllegalArgumentException("Aliased replay fixture forbidden: " + item.fixtureRef(), ex);
                }
                throw new UncheckedIOException("Unreadable or missing replay fixture: " + item.fixtureRef(), ex);
            }
            if (!hash.sha256().equals(item.fixtureHash())) {
                throw new IllegalArgumentException(
                        "Replay fixture hash mismatch for " + item.fixtureRef()
                                + ": expected " + item.fixtureHash() + " got " + hash.sha256());
            }
            steps.add(new VerifiedStep(item, offsetNanos, hash.size()));
        }
        return List.copyOf(steps);
    }
}
