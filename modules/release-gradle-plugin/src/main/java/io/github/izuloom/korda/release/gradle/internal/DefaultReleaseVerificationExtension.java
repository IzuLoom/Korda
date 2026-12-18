package io.github.izuloom.korda.release.gradle.internal;

import io.github.izuloom.korda.release.gradle.ReleaseVerificationExtension;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import org.gradle.api.Task;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.TaskProvider;

/**
 * Explicit non-public implementation of {@link ReleaseVerificationExtension} allocating stable
 * Gradle property handles through {@link ObjectFactory} without realizing providers during
 * configuration.
 */
public final class DefaultReleaseVerificationExtension implements ReleaseVerificationExtension {

    private final SetProperty<String> candidates;
    private final SetProperty<String> requiredScenarios;
    private final DirectoryProperty stagingRepository;
    private final DirectoryProperty reportsDirectory;
    private final MapProperty<String, String> profiles;
    private final MapProperty<String, String> artifactsToVerify;
    private final SetProperty<String> protectedPublications;
    private final SetProperty<String> releaseTasks;
    private final Property<String> retentionPolicy;
    private final RegularFileProperty policyFile;
    private final Map<String, RegisteredEvidence> registeredEvidence = new LinkedHashMap<>();
    private final BiConsumer<String, RegisteredEvidence> onEvidenceRegistered;

    /**
     * Immutable lazy registration entry captured by {@link #evidenceFrom}.
     *
     * @param producer unique validated producer identifier
     * @param task lazy producer task handle
     * @param report lazy report file provider
     */
    public record RegisteredEvidence(
            String producer,
            TaskProvider<? extends Task> task,
            Provider<RegularFile> report) {}

    /**
     * Creates a project-local extension backed by {@link ObjectFactory} properties and lazy run-ID
     * conventions.
     *
     * @param objects Gradle object factory for creating managed properties
     * @param layout Gradle project layout for build-directory conventions
     * @param providers Gradle provider factory for lazy {@code korda.release.runId} lookup
     * @param onEvidenceRegistered callback invoked synchronously when {@link #evidenceFrom} adds a
     *     new producer registration
     */
    public DefaultReleaseVerificationExtension(
            ObjectFactory objects,
            ProjectLayout layout,
            ProviderFactory providers,
            BiConsumer<String, RegisteredEvidence> onEvidenceRegistered) {
        Objects.requireNonNull(objects, "objects");
        Objects.requireNonNull(layout, "layout");
        Objects.requireNonNull(providers, "providers");
        this.onEvidenceRegistered = Objects.requireNonNull(onEvidenceRegistered, "onEvidenceRegistered");

        this.candidates = objects.setProperty(String.class).convention(Collections.emptySet());
        this.requiredScenarios = objects.setProperty(String.class).convention(Collections.emptySet());
        this.profiles = objects.mapProperty(String.class, String.class).convention(Collections.emptyMap());
        this.artifactsToVerify =
                objects.mapProperty(String.class, String.class).convention(Collections.emptyMap());
        this.protectedPublications =
                objects.setProperty(String.class).convention(Collections.emptySet());
        this.releaseTasks = objects.setProperty(String.class).convention(Collections.emptySet());
        this.retentionPolicy = objects.property(String.class).convention("standard");
        this.policyFile = objects.fileProperty();

        Provider<String> runId = providers.gradleProperty("korda.release.runId");
        Provider<Directory> defaultStage =
                layout.getBuildDirectory().dir(runId.map(id -> "release/" + id + "/stage"));
        Provider<Directory> defaultReports =
                layout.getBuildDirectory().dir(runId.map(id -> "release/" + id + "/reports"));

        this.stagingRepository = objects.directoryProperty().convention(defaultStage);
        this.reportsDirectory = objects.directoryProperty().convention(defaultReports);

        this.candidates.finalizeValueOnRead();
        this.requiredScenarios.finalizeValueOnRead();
        this.stagingRepository.finalizeValueOnRead();
        this.reportsDirectory.finalizeValueOnRead();
        this.profiles.finalizeValueOnRead();
        this.artifactsToVerify.finalizeValueOnRead();
        this.protectedPublications.finalizeValueOnRead();
        this.releaseTasks.finalizeValueOnRead();
        this.retentionPolicy.finalizeValueOnRead();
        this.policyFile.finalizeValueOnRead();
    }

    /**
     * {@inheritDoc}
     *
     * @return candidate publication name property
     */
    @Override
    public SetProperty<String> getCandidates() {
        return candidates;
    }

    /**
     * {@inheritDoc}
     *
     * @return required scenario ID property
     */
    @Override
    public SetProperty<String> getRequiredScenarios() {
        return requiredScenarios;
    }

    /**
     * {@inheritDoc}
     *
     * @return staging repository directory property
     */
    @Override
    public DirectoryProperty getStagingRepository() {
        return stagingRepository;
    }

    /**
     * {@inheritDoc}
     *
     * @return reports directory property
     */
    @Override
    public DirectoryProperty getReportsDirectory() {
        return reportsDirectory;
    }

    /**
     * {@inheritDoc}
     *
     * @return scenario profile mapping property
     */
    @Override
    public MapProperty<String, String> getProfiles() {
        return profiles;
    }

    /**
     * {@inheritDoc}
     *
     * @return candidate-to-verifier mapping property
     */
    @Override
    public MapProperty<String, String> getArtifactsToVerify() {
        return artifactsToVerify;
    }

    /**
     * {@inheritDoc}
     *
     * @return protected remote repository name property
     */
    @Override
    public SetProperty<String> getProtectedPublications() {
        return protectedPublications;
    }

    /**
     * {@inheritDoc}
     *
     * @return formal release task path property
     */
    @Override
    public SetProperty<String> getReleaseTasks() {
        return releaseTasks;
    }

    /**
     * {@inheritDoc}
     *
     * @return retention policy profile property
     */
    @Override
    public Property<String> getRetentionPolicy() {
        return retentionPolicy;
    }

    /**
     * {@inheritDoc}
     *
     * @return protected policy file property
     */
    @Override
    public RegularFileProperty getPolicyFile() {
        return policyFile;
    }

    /**
     * {@inheritDoc}
     *
     * @param producer unique validated producer identifier
     * @param task lazy Gradle task provider producing {@code report}
     * @param report lazy file provider referencing the report produced by {@code task}
     */
    @Override
    public void evidenceFrom(
            String producer, TaskProvider<? extends Task> task, Provider<RegularFile> report) {
        Objects.requireNonNull(producer, "producer");
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(report, "report");
        PluginValidation.requireIdentifier(producer, "producer");
        if ("collectEvidence".equals(task.getName()) || "releaseGate".equals(task.getName())) {
            throw new IllegalArgumentException(
                    "Cyclic evidence producer task is forbidden: " + task.getName());
        }
        if (registeredEvidence.containsKey(producer)) {
            throw new IllegalArgumentException(
                    "Duplicate evidence producer registration: '" + producer + "'");
        }
        RegisteredEvidence entry = new RegisteredEvidence(producer, task, report);
        registeredEvidence.put(producer, entry);
        onEvidenceRegistered.accept(producer, entry);
    }

    /**
     * Returns an unmodifiable view of all registered evidence producers.
     *
     * @return registered producer map
     */
    public Map<String, RegisteredEvidence> registeredEvidence() {
        return Collections.unmodifiableMap(registeredEvidence);
    }
}
