package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract tests for {@link ReleaseVerificationExtension} verifying all 11 public getters and
 * {@code evidenceFrom}, property handle identity stability, defaults, null rejection, duplicate
 * producer refusal, and cyclic task refusal (R16–R18, R32).
 */
class ReleaseVerificationExtensionContractTest {

    /** Creates the extension contract test instance. */
    ReleaseVerificationExtensionContractTest() {}

    /**
     * Verifies stable per-project handle identity and documented conventions for every getter.
     *
     * @param tempDir temporary project directory
     */
    @Test
    void gettersReturnStableNonNullHandlesWithExpectedConventions(@TempDir Path tempDir) {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply(ReleaseVerificationPlugin.class);
        ReleaseVerificationExtension ext =
                project.getExtensions().getByType(ReleaseVerificationExtension.class);

        assertSame(ext.getCandidates(), ext.getCandidates());
        assertSame(ext.getRequiredScenarios(), ext.getRequiredScenarios());
        assertSame(ext.getStagingRepository(), ext.getStagingRepository());
        assertSame(ext.getReportsDirectory(), ext.getReportsDirectory());
        assertSame(ext.getProfiles(), ext.getProfiles());
        assertSame(ext.getArtifactsToVerify(), ext.getArtifactsToVerify());
        assertSame(ext.getProtectedPublications(), ext.getProtectedPublications());
        assertSame(ext.getReleaseTasks(), ext.getReleaseTasks());
        assertSame(ext.getRetentionPolicy(), ext.getRetentionPolicy());
        assertSame(ext.getPolicyFile(), ext.getPolicyFile());

        assertEquals(Set.of(), ext.getCandidates().get());
        assertEquals(Set.of(), ext.getRequiredScenarios().get());
        assertEquals(Map.of(), ext.getProfiles().get());
        assertEquals(Map.of(), ext.getArtifactsToVerify().get());
        assertEquals(Set.of(), ext.getProtectedPublications().get());
        assertEquals(Set.of(), ext.getReleaseTasks().get());
        assertEquals("standard", ext.getRetentionPolicy().get());
        assertFalse(ext.getPolicyFile().isPresent());
        assertNotNull(ext.getStagingRepository());
        assertNotNull(ext.getReportsDirectory());
    }

    /**
     * Verifies {@code evidenceFrom} rejects nulls, invalid identifiers, duplicate producers, and
     * cyclic tasks while keeping report providers lazy.
     *
     * @param tempDir temporary project directory
     */
    @Test
    void evidenceFromValidatesInputsAndStaysLazy(@TempDir Path tempDir) {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply(ReleaseVerificationPlugin.class);
        ReleaseVerificationExtension ext =
                project.getExtensions().getByType(ReleaseVerificationExtension.class);

        TaskProvider<Task> producerTask = project.getTasks().register("produceCustomReport");
        Provider<RegularFile> throwingReport =
                project.getLayout()
                        .getBuildDirectory()
                        .file(
                                project.provider(
                                        () -> {
                                            throw new AssertionError("Provider must stay lazy");
                                        }));

        // Registering a throwing report provider must NOT realize it during configuration.
        ext.evidenceFrom("custom-verifier", producerTask, throwingReport);

        assertThrows(NullPointerException.class, () -> ext.evidenceFrom(null, producerTask, throwingReport));
        assertThrows(NullPointerException.class, () -> ext.evidenceFrom("p2", null, throwingReport));
        assertThrows(NullPointerException.class, () -> ext.evidenceFrom("p2", producerTask, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> ext.evidenceFrom("custom-verifier", producerTask, throwingReport));
        assertThrows(
                IllegalArgumentException.class,
                () -> ext.evidenceFrom("bad producer!", producerTask, throwingReport));

        TaskProvider<Task> collectTask = project.getTasks().named("collectEvidence");
        IllegalArgumentException cycleEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ext.evidenceFrom("cyclic", collectTask, throwingReport));
        assertTrue(cycleEx.getMessage().contains("Cyclic"));
    }
}
