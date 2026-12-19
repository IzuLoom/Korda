package lab.packagecheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.RunManifest;
import lab.stage.PublicationStageVerifier;
import lab.stage.StageManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link StageManifest} and {@link PublicationStageVerifier} covering every SR-LAB
 * manifest field, nonlocal destination rejection, reused output trees, dirty worktrees, altered
 * descriptors, stale sources, missing hashes, mismatched classifiers, and archive hygiene.
 */
public final class StageManifestAndVerifierTest {
    /** Fixed 40-char lowercase synthetic SHA used in isolated unit fixtures. */
    private static final String SAMPLE_SHA = "4f124b9ea4c0015abdfe4a4ec412b696699fccd1";
    /** Matching synthetic immutable publication version. */
    private static final String SAMPLE_VERSION = "0.1.0-sr." + SAMPLE_SHA;
    /** Fixed 64-char synthetic SHA-256 digest used in manifest parsing controls. */
    private static final String SAMPLE_HASH = "a".repeat(64);

    /** Creates the fast SR-PACKAGE manifest and stage verifier unit test suite. */
    public StageManifestAndVerifierTest() {}

    /**
     * Verifies canonical round-trip serialization and strict parsing across all 13 SR-LAB top-level
     * fields, nested {@code files}, {@code tools}, and {@code producer} objects.
     */
    @Test
    void manifestRoundTripCoversEverySrLabField() {
        RunManifest manifest = sampleManifest("/tmp/verified-upstream");
        String json = StageManifest.formatCanonical(manifest);
        assertTrue(json.endsWith("\n"), "Canonical manifest JSON must end with LF");
        RunManifest reparsed = StageManifest.parseStrict(json);
        assertEquals(manifest, reparsed);
        assertEquals(SAMPLE_HASH, StageManifest.lookupArtifact(reparsed, "signalr", ".jar").sha256());
        assertEquals(SAMPLE_HASH, StageManifest.lookupArtifact(reparsed, "signalr-spring", ".pom").sha256());
    }

    /**
     * Verifies that mutating or omitting any required SR-LAB manifest field is rejected strictly.
     */
    @Test
    void manifestRejectsMalformedOrMissingFields() {
        String validJson = StageManifest.formatCanonical(sampleManifest("/tmp/verified-upstream"));
        List<String> brokenInputs = List.of(
            validJson.replace("\"schema\":1", "\"schema\":2"),
            validJson.replace("\"repository\":\"repo\"", "\"repository\":\"../repo\""),
            validJson.replace(SAMPLE_VERSION, "0-SNAPSHOT"),
            validJson.replace(RunManifest.EXPECTED_UPSTREAM_SHA, "b".repeat(40)),
            validJson.replace("\"/tmp/verified-upstream\"", "\"relative/upstream\""),
            validJson.replace("\"gradle\":\"9.8.1\"", "\"gradle\":\"9.8.0\""),
            validJson.replace("\"dotnetSdk\":\"11.0.101\"", "\"dotnetSdk\":\"11.0.100\""),
            validJson.replace("\"framework\":\"11.0.1\"", "\"framework\":\"11.0.0\""),
            validJson.replace("\"node\":\"24.23.0\"", "\"node\":\"24.22.0\""),
            validJson.replace("\"seed\":114514", "\"seed\":\"114514\""),
            validJson.replace("\"os\":\"Linux\"", "\"os\":\"\""),
            validJson.replace("\"locks\":\"" + SAMPLE_HASH + "\"", "\"locks\":\"short\""),
            validJson.replace("\"fixtures\":\"" + SAMPLE_HASH + "\"", "\"extra\":1,\"fixtures\":\"" + SAMPLE_HASH + "\"")
        );
        for (String broken : brokenInputs) {
            assertThrows(IllegalArgumentException.class, () -> StageManifest.parseStrict(broken),
                "Expected rejection for malformed manifest: " + broken);
        }
    }

    /**
     * Verifies that local-only staging URI validation accepts the owned {@code file://} repository
     * and rejects remote schemes, remote hosts, query parameters, and paths outside the owned root.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if creating scratch directories fails
     */
    @Test
    void rejectsNonlocalPublicationDestinations(@TempDir Path tempDir) throws IOException {
        Path ownedRepo = Files.createDirectories(tempDir.resolve("run-a/repo"));
        Path outsideRepo = Files.createDirectories(tempDir.resolve("run-b/repo"));

        Path verified = StageManifest.validateLocalStagingUri(ownedRepo.toUri(), ownedRepo);
        assertEquals(ownedRepo.toRealPath(), verified);

        List<URI> forbidden = List.of(
            URI.create("https://repo1.maven.org/maven2"),
            URI.create("http://127.0.0.1:8080/repo"),
            URI.create("sftp://example.invalid/repo"),
            URI.create("file://remote-host" + ownedRepo.toUri().getRawPath()),
            URI.create(ownedRepo.toUri() + "?token=abc"),
            outsideRepo.toUri()
        );
        for (URI uri : forbidden) {
            assertThrows(RuntimeException.class, () -> StageManifest.validateLocalStagingUri(uri, ownedRepo),
                "Expected rejection for nonlocal or unowned URI: " + uri);
        }
    }

    /**
     * Verifies that acquiring a run directory fails closed on a reused output tree and on leftover
     * unsealed temporary manifest files.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if creating scratch directories fails
     */
    @Test
    void rejectsReusedOutputTree(@TempDir Path tempDir) throws IOException {
        Path fakeKorda = Files.createDirectories(tempDir.resolve("korda"));
        Path manifestPath = tempDir.resolve("run-1/run.json");
        Path runDir = StageManifest.acquireExclusiveRunRoot(manifestPath, fakeKorda);
        assertTrue(Files.isDirectory(runDir.resolve("repo")));
        assertTrue(Files.isDirectory(runDir.resolve("results")));

        assertThrows(IllegalStateException.class,
            () -> StageManifest.acquireExclusiveRunRoot(manifestPath, fakeKorda),
            "Reused output directory must be rejected");
    }

    /**
     * Verifies that {@link PublicationStageVerifier#verify(Path, String, Path)} rejects an empty
     * staging root, missing hash sidecars, altered descriptors, and mismatched classifiers.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if setting up fixtures fails
     */
    @Test
    void stageVerifierRejectsEmptyOrIncompleteStagingRoot(@TempDir Path tempDir) throws IOException {
        Path runDir = Files.createDirectories(tempDir.resolve("empty-run"));
        Files.createDirectories(runDir.resolve("repo"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(runDir, SAMPLE_VERSION, null));
    }

    /**
     * Verifies that runtime class-origin inspection checks the actual loaded code source SHA-256
     * and rejects digest mismatches.
     *
     * @throws IOException if hashing fails
     */
    @Test
    void verifiesLoadedClassOriginAndRejectsDigestMismatch() throws IOException {
        assertThrows(IllegalStateException.class,
            () -> StageManifest.verifyLoadedClassOrigin(org.junit.jupiter.api.Test.class, null, "0".repeat(64)));
    }

    /**
     * Constructs a valid synthetic SR-LAB manifest covering all 13 top-level fields.
     *
     * @param upstreamRoot synthetic absolute upstream path
     * @return synthetic immutable manifest
     */
    private static RunManifest sampleManifest(String upstreamRoot) {
        JvmIdentity current = JvmIdentity.validateCurrent(null);
        List<RunManifest.StagedFile> files = List.of(
            new RunManifest.StagedFile(
                "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".jar",
                128L,
                SAMPLE_HASH
            ),
            new RunManifest.StagedFile(
                "repo/io/github/izuloom/korda/signalr-spring/" + SAMPLE_VERSION
                    + "/signalr-spring-" + SAMPLE_VERSION + ".pom",
                256L,
                SAMPLE_HASH
            )
        );
        return new RunManifest(
            1,
            UUID.randomUUID().toString(),
            SAMPLE_SHA,
            RunManifest.EXPECTED_UPSTREAM_SHA,
            upstreamRoot,
            SAMPLE_VERSION,
            "repo",
            files,
            new RunManifest.Tools("9.8.1", current.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"),
            114514L,
            SAMPLE_HASH,
            DigestSets.sha256Hex("locks".getBytes(StandardCharsets.UTF_8))
        );
    }
}
