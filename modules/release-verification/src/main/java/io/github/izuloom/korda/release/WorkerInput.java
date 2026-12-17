package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Host-supplied worker configuration supplying the absolute immutable fixture directory, distinct
 * private empty output directory, verified environment fingerprint digest, and exact runner tool
 * version.
 *
 * <p>Construction validates shape only (absolute non-overlapping paths, valid SHA-256 digest, and
 * 1 to 128 printable ASCII tool version excluding spaces); {@link ScenarioRunner#create} validates
 * directory existence, ownership, non-symlink ancestry, and emptiness before admission. No path
 * enters portable {@link Evidence}. Instances are immutable and thread-safe, with standard
 * component-based {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param fixtureRoot absolute path to the host's immutable fixture root
 * @param outputRoot absolute path to a distinct, private, empty output root for this runner
 * @param environmentDigest lowercase 64-hex SHA-256 of the observed environment fingerprint
 * @param toolVersion exact runner tool version (1 to 128 printable ASCII chars excluding spaces)
 */
public record WorkerInput(
        Path fixtureRoot, Path outputRoot, String environmentDigest, String toolVersion) {

    /**
     * Validates path shape (absolute and non-overlapping), environment digest, and tool version.
     *
     * @param fixtureRoot absolute fixture root path
     * @param outputRoot absolute non-overlapping output root path
     * @param environmentDigest lowercase 64-hex environment fingerprint digest
     * @param toolVersion runner tool version token
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if either path is relative, paths overlap, or digest or
     *     toolVersion is malformed
     */
    public WorkerInput {
        Objects.requireNonNull(fixtureRoot, "fixtureRoot");
        Objects.requireNonNull(outputRoot, "outputRoot");
        if (!fixtureRoot.isAbsolute()) {
            throw new IllegalArgumentException("fixtureRoot must be an absolute path: " + fixtureRoot);
        }
        if (!outputRoot.isAbsolute()) {
            throw new IllegalArgumentException("outputRoot must be an absolute path: " + outputRoot);
        }
        Path normFix = fixtureRoot.normalize();
        Path normOut = outputRoot.normalize();
        if (normFix.equals(normOut) || normFix.startsWith(normOut) || normOut.startsWith(normFix)) {
            throw new IllegalArgumentException("fixtureRoot and outputRoot must be distinct and non-overlapping");
        }
        Validation.requireSha256(environmentDigest, "environmentDigest");
        Validation.requireToolVersion(toolVersion, "toolVersion");
    }
}
