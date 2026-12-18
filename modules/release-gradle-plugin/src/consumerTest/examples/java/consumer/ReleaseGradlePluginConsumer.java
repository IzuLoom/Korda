package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Verdict;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;

/**
 * Standalone external consumer verifying the sealed {@code release-gradle-plugin} artifact's
 * plugin descriptor metadata and transitive {@code release-verification} runtime contract across
 * Maven, Gradle module metadata, and Gradle POM-only resolution.
 */
public final class ReleaseGradlePluginConsumer {

    private static final String DESCRIPTOR_PATH =
            "META-INF/gradle-plugins/io.github.izuloom.korda.release-verification.properties";
    private static final String EXPECTED_IMPL =
            "io.github.izuloom.korda.release.gradle.ReleaseVerificationPlugin";

    /** Prevents instantiation of this standalone consumer entry point. */
    private ReleaseGradlePluginConsumer() {}

    /**
     * Verifies the published plugin descriptor entry and exercises the transitive
     * {@code release-verification} {@link CandidateSet} API without requiring Gradle runtime APIs
     * on a plain Maven classpath.
     *
     * @param args unused command-line arguments
     * @throws Exception if descriptor lookup or candidate verification fails
     */
    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        try (InputStream in =
                ReleaseGradlePluginConsumer.class.getClassLoader().getResourceAsStream(DESCRIPTOR_PATH)) {
            if (in == null) {
                throw new IllegalStateException("Missing plugin descriptor resource: " + DESCRIPTOR_PATH);
            }
            props.load(in);
        }
        String impl = props.getProperty("implementation-class");
        if (!EXPECTED_IMPL.equals(impl)) {
            throw new IllegalStateException(
                    "Unexpected implementation-class in plugin descriptor: " + impl);
        }

        // Verify transitive release-verification contract operates cleanly in this consumer.
        Path tempDir = Files.createTempDirectory("korda-rgp-consumer-").toRealPath();
        try {
            Path payload = tempDir.resolve("x/a/1/a-1.jar");
            Files.createDirectories(payload.getParent());
            byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
            Files.write(payload, bytes);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            CandidateSet set =
                    CandidateSet.manifest(
                            "rel1",
                            "a".repeat(40),
                            tempDir,
                            List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, sha)));
            if (!"3863eda2cf47a5dbbfb759e4a405c606ae0828eac21bac2d31d4e80d1e86129a".equals(set.digest())
                    || Verdict.PASS.name().isEmpty()) {
                throw new IllegalStateException("Unexpected CandidateSet digest: " + set.digest());
            }
        } finally {
            try (var walk = Files.walk(tempDir)) {
                for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
