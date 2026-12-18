package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract tests for {@link ReleaseVerificationPlugin} verifying stateless construction, null
 * rejection, extension registration under the public interface type, lazy task registration,
 * conflicting extension/task rejection, and isolated {@code releaseTest} wiring (R16–R18).
 */
class ReleaseVerificationPluginContractTest {

    /** Creates the plugin contract test instance. */
    ReleaseVerificationPluginContractTest() {}

    /** Verifies null project is rejected with {@link NullPointerException}. */
    @Test
    void rejectsNullProject() {
        ReleaseVerificationPlugin plugin = new ReleaseVerificationPlugin();
        assertThrows(NullPointerException.class, () -> plugin.apply(null));
    }

    /**
     * Verifies extension registration, task presence, {@code java} and {@code maven-publish}
     * callbacks, and isolation of {@code releaseTest} from {@code main} outputs.
     *
     * @param tempDir temporary project directory
     */
    @Test
    void registersExtensionAndLazyTasksWithIsolatedReleaseTest(@TempDir Path tempDir) {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPlugins().apply("java");
        project.getPlugins().apply("maven-publish");
        new ReleaseVerificationPlugin().apply(project);

        ReleaseVerificationExtension ext =
                project.getExtensions().findByType(ReleaseVerificationExtension.class);
        assertNotNull(ext);
        assertSame(ext, project.getExtensions().getByName("releaseVerification"));
        assertTrue(project.getTasks().getNames().contains("stageCandidates"));
        assertTrue(project.getTasks().getNames().contains("verifyCandidateResolution"));
        assertTrue(project.getTasks().getNames().contains("collectEvidence"));
        assertTrue(project.getTasks().getNames().contains("releaseGate"));
        assertTrue(project.getTasks().getNames().contains("releaseScenarios"));

        SourceSetContainer sets = project.getExtensions().getByType(SourceSetContainer.class);
        SourceSet releaseTest = sets.getByName("releaseTest");
        SourceSet main = sets.getByName("main");
        assertTrue(
                releaseTest.getCompileClasspath().getFiles().stream()
                        .noneMatch(f -> main.getOutput().getFiles().contains(f)));
    }

    /**
     * Verifies conflicting extension or task names fail with {@link GradleException}.
     *
     * @param tempDir temporary project directory
     */
    @Test
    void rejectsConflictingExtensionOrManagedTask(@TempDir Path tempDir) {
        Project p1 = ProjectBuilder.builder().withProjectDir(tempDir.resolve("ext").toFile()).build();
        p1.getExtensions().add("releaseVerification", "conflict");
        assertThrows(GradleException.class, () -> new ReleaseVerificationPlugin().apply(p1));

        Project p2 = ProjectBuilder.builder().withProjectDir(tempDir.resolve("task").toFile()).build();
        p2.getTasks().register("releaseGate");
        GradleException ex = assertThrows(GradleException.class, () -> new ReleaseVerificationPlugin().apply(p2));
        assertTrue(ex.getMessage().contains("releaseGate"));

        Project p3 = ProjectBuilder.builder().withProjectDir(tempDir.resolve("idemp").toFile()).build();
        p3.getPluginManager().apply(ReleaseVerificationPlugin.class);
        p3.getPluginManager().apply(ReleaseVerificationPlugin.class);
        assertEquals("standard", p3.getExtensions().getByType(ReleaseVerificationExtension.class).getRetentionPolicy().get());
    }
}
