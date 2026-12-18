package io.github.izuloom.korda.release.gradle;

import org.gradle.api.Task;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.TaskProvider;

/**
 * Project-local Gradle configuration extension for the Korda release verification plugin.
 *
 * <p>All getter methods return stable, non-null, per-project Gradle property handles without
 * performing I/O or realizing providers. Configuration mutations occur on the project
 * configuration thread and finalize lazily on first execution-time read.
 */
public interface ReleaseVerificationExtension {

    /**
     * Returns the set of exact Maven publication names staged and verified as this release
     * candidate.
     *
     * @return managed set property of candidate publication names
     */
    SetProperty<String> getCandidates();

    /**
     * Returns the set of protected scenario identifiers required for this worker target.
     *
     * @return managed set property of required scenario identifiers
     */
    SetProperty<String> getRequiredScenarios();

    /**
     * Returns the private local staging repository directory for this run.
     *
     * @return managed directory property defaulting to {@code build/release/<runId>/stage}
     */
    DirectoryProperty getStagingRepository();

    /**
     * Returns the private sibling reports directory for this run.
     *
     * @return managed directory property defaulting to {@code build/release/<runId>/reports}
     */
    DirectoryProperty getReportsDirectory();

    /**
     * Returns optional profile names keyed by required scenario identifier.
     *
     * @return managed map property from scenario ID to protected profile name
     */
    MapProperty<String, String> getProfiles();

    /**
     * Returns the mapping from each candidate publication name to its approved verifier ID.
     *
     * @return managed map property from publication name to verifier ID
     */
    MapProperty<String, String> getArtifactsToVerify();

    /**
     * Returns exact formal Maven publication repository names recognized as protected targets.
     *
     * @return managed set property of protected repository names
     */
    SetProperty<String> getProtectedPublications();

    /**
     * Returns exact absolute project task paths that represent formal release writers gated by
     * {@code releaseGate}.
     *
     * @return managed set property of formal release task paths
     */
    SetProperty<String> getReleaseTasks();

    /**
     * Returns the retention policy profile name, defaulting to {@code standard}.
     *
     * @return managed property holding the approved retention profile name
     */
    Property<String> getRetentionPolicy();

    /**
     * Returns the host-supplied read-only release policy file property.
     *
     * @return managed regular file property for the protected policy document
     */
    RegularFileProperty getPolicyFile();

    /**
     * Registers an external evidence producer task and its lazy report file output with
     * {@code collectEvidence} without realizing {@code report} during configuration.
     *
     * @param producer unique validated producer identifier
     * @param task lazy Gradle task provider producing {@code report}
     * @param report lazy file provider referencing the report produced by {@code task}
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code producer} is malformed or already registered
     */
    void evidenceFrom(
            String producer, TaskProvider<? extends Task> task, Provider<RegularFile> report);
}
