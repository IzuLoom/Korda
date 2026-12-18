package io.github.izuloom.korda.release.gradle;

import io.github.izuloom.korda.release.gradle.internal.DefaultReleaseVerificationExtension;
import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import io.github.izuloom.korda.release.gradle.tasks.CollectEvidence;
import io.github.izuloom.korda.release.gradle.tasks.ReleaseGateTask;
import io.github.izuloom.korda.release.gradle.tasks.StageCandidates;
import io.github.izuloom.korda.release.gradle.tasks.VerifyCandidateResolution;
import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;

/**
 * Stateless Gradle plugin implementing Korda REL-1 release candidate staging, isolated candidate
 * verification, evidence collection, and local gate orchestration.
 *
 * <p>Applying this plugin registers the {@code releaseVerification} extension under public
 * interface {@link ReleaseVerificationExtension} and declares lazy lifecycle tasks
 * {@code stageCandidates}, {@code verifyCandidateResolution}, {@code collectEvidence}, and
 * {@code releaseGate}, plus {@code releaseScenarios} when the {@code java} plugin is present. No
 * file, credential, or network access occurs during {@link #apply(Project)}.
 */
public final class ReleaseVerificationPlugin implements Plugin<Project> {

    private static final String EXTENSION_NAME = "releaseVerification";
    private static final String GROUP_VERIFICATION = "release verification";
    private static final Set<String> MANAGED_TASK_NAMES =
            Set.of(
                    "stageCandidates",
                    "verifyCandidateResolution",
                    "collectEvidence",
                    "releaseGate");

    /**
     * Constructs a stateless {@code ReleaseVerificationPlugin} with no side effects.
     */
    public ReleaseVerificationPlugin() {
        // Stateless by contract; all state lives on each Gradle Project instance.
    }

    /**
     * Registers the {@code releaseVerification} extension and lazy release verification lifecycle
     * tasks on {@code project}, wiring {@code maven-publish} and {@code java} integrations via
     * plugin callbacks.
     *
     * @param project target Gradle project
     * @throws NullPointerException if {@code project} is null
     * @throws GradleException if a conflicting extension or managed task already exists
     */
    @Override
    public void apply(Project project) {
        Objects.requireNonNull(project, "project");

        if (project.getExtensions().findByName(EXTENSION_NAME) != null) {
            throw new GradleException(
                    "Conflicting extension '" + EXTENSION_NAME + "' already registered on " + project.getPath());
        }
        for (String taskName : MANAGED_TASK_NAMES) {
            if (project.getTasks().getNames().contains(taskName)) {
                throw new GradleException(
                        "Conflicting task '" + taskName + "' already registered on " + project.getPath());
            }
        }

        Provider<String> runIdProvider = project.getProviders().gradleProperty("korda.release.runId");
        List<DefaultReleaseVerificationExtension.RegisteredEvidence> pendingRegistrations =
                new ArrayList<>();

        AtomicReference<TaskProvider<CollectEvidence>> collectRef = new AtomicReference<>();

        DefaultReleaseVerificationExtension extension =
                new DefaultReleaseVerificationExtension(
                        project.getObjects(),
                        project.getLayout(),
                        project.getProviders(),
                        (producer, entry) -> {
                            TaskProvider<CollectEvidence> collectTask = collectRef.get();
                            if (collectTask != null) {
                                wireEvidenceProducer(collectTask, entry);
                            } else {
                                pendingRegistrations.add(entry);
                            }
                        });

        project.getExtensions()
                .add(ReleaseVerificationExtension.class, EXTENSION_NAME, extension);

        TaskProvider<StageCandidates> stageCandidates =
                project.getTasks()
                        .register(
                                "stageCandidates",
                                StageCandidates.class,
                                task -> {
                                    task.setGroup(GROUP_VERIFICATION);
                                    task.setDescription(
                                            "Seal selected Maven publication payloads into the run's immutable staging manifest.");
                                    task.getRunId().set(runIdProvider);
                                    task.getCandidates().set(extension.getCandidates());
                                    task.getStagingRepository().set(extension.getStagingRepository());
                                    task.getManifestFile()
                                            .set(extension.getReportsDirectory().file("staging-manifest.json"));
                                    task.getOutputs().upToDateWhen(t -> false);
                                    task.getOutputs().doNotCacheIf("Live candidate staging", t -> true);
                                });

        TaskProvider<VerifyCandidateResolution> verifyResolution =
                project.getTasks()
                        .register(
                                "verifyCandidateResolution",
                                VerifyCandidateResolution.class,
                                task -> {
                                    task.setGroup(GROUP_VERIFICATION);
                                    task.setDescription(
                                            "Verify staged candidate resolution and artifact verifier obligations.");
                                    task.dependsOn(stageCandidates);
                                    task.getRunId().set(runIdProvider);
                                    task.getCandidates().set(extension.getCandidates());
                                    task.getArtifactsToVerify().set(extension.getArtifactsToVerify());
                                    task.getStagingManifest().set(stageCandidates.flatMap(StageCandidates::getManifestFile));
                                    task.getResolutionReport()
                                            .set(extension.getReportsDirectory().file("resolution-report.json"));
                                    task.getOutputs().upToDateWhen(t -> false);
                                    task.getOutputs().doNotCacheIf("Live resolution verification", t -> true);
                                });

        TaskProvider<CollectEvidence> collectEvidence =
                project.getTasks()
                        .register(
                                "collectEvidence",
                                CollectEvidence.class,
                                task -> {
                                    task.setGroup(GROUP_VERIFICATION);
                                    task.setDescription(
                                            "Collect and validate bounded evidence reports from all registered producers.");
                                    task.dependsOn(stageCandidates);
                                    task.getRunId().set(runIdProvider);
                                    task.getStagingManifest().set(stageCandidates.flatMap(StageCandidates::getManifestFile));
                                    task.getReportsDirectory().set(extension.getReportsDirectory());
                                    task.getCollectedEvidenceFile()
                                            .set(extension.getReportsDirectory().file("collected-evidence.json"));
                                    task.getOutputs().upToDateWhen(t -> false);
                                    task.getOutputs().doNotCacheIf("Live evidence collection", t -> true);
                                });
        collectRef.set(collectEvidence);
        for (DefaultReleaseVerificationExtension.RegisteredEvidence entry : pendingRegistrations) {
            wireEvidenceProducer(collectEvidence, entry);
        }

        TaskProvider<ReleaseGateTask> releaseGate =
                project.getTasks()
                        .register(
                                "releaseGate",
                                ReleaseGateTask.class,
                                task -> {
                                    task.setGroup(GROUP_VERIFICATION);
                                    task.setDescription(
                                            "Evaluate the local release gate across policy, staging, resolution, and evidence.");
                                    task.dependsOn(verifyResolution, collectEvidence);
                                    task.getRunId().set(runIdProvider);
                                    task.getCandidates().set(extension.getCandidates());
                                    task.getRequiredScenarios().set(extension.getRequiredScenarios());
                                    task.getProfiles().set(extension.getProfiles());
                                    task.getArtifactsToVerify().set(extension.getArtifactsToVerify());
                                    task.getRetentionPolicy().set(extension.getRetentionPolicy());
                                    task.getPolicyFile().set(extension.getPolicyFile());
                                    task.getStagingRepository().set(extension.getStagingRepository());
                                    task.getReportsDirectory().set(extension.getReportsDirectory());
                                    task.getStagingManifest().set(stageCandidates.flatMap(StageCandidates::getManifestFile));
                                    task.getResolutionReport()
                                            .set(verifyResolution.flatMap(VerifyCandidateResolution::getResolutionReport));
                                    task.getCollectedEvidenceFile()
                                            .set(collectEvidence.flatMap(CollectEvidence::getCollectedEvidenceFile));
                                    task.getDecisionFile()
                                            .set(extension.getReportsDirectory().file("release-gate-decision.json"));
                                    task.getOutputs().upToDateWhen(t -> false);
                                    task.getOutputs().doNotCacheIf("Live gate evaluation", t -> true);
                                });

        configureMavenPublishIntegration(project, extension, stageCandidates, releaseGate);
        configureJavaIntegration(project, extension, stageCandidates, releaseGate);
        configureFormalReleaseTasks(project, extension, releaseGate);
    }

    /**
     * Attaches a lazy producer task and report file provider to {@code collectEvidence}.
     *
     * @param collectEvidence collectEvidence task provider
     * @param entry registered producer record
     */
    private static void wireEvidenceProducer(
            TaskProvider<CollectEvidence> collectEvidence,
            DefaultReleaseVerificationExtension.RegisteredEvidence entry) {
        collectEvidence.configure(
                task -> {
                    task.dependsOn(entry.task());
                    task.getProducerReports().from(entry.report());
                    task.getProducerReportPaths()
                            .put(entry.producer(), entry.report().map(r -> r.getAsFile().getAbsolutePath()));
                });
    }

    /**
     * Wires {@code maven-publish} lazily: adds the local {@code releaseStaging} repository, binds
     * {@code stageCandidates} to exact publication tasks, and guards all
     * {@link PublishToMavenRepository} tasks against remote regeneration or URL substitution.
     *
     * @param project target Gradle project
     * @param extension project extension
     * @param stageCandidates stageCandidates task provider
     * @param releaseGate releaseGate task provider
     */
    private static void configureMavenPublishIntegration(
            Project project,
            DefaultReleaseVerificationExtension extension,
            TaskProvider<StageCandidates> stageCandidates,
            TaskProvider<ReleaseGateTask> releaseGate) {
        project.getPluginManager()
                .withPlugin(
                        "maven-publish",
                        applied -> {
                            PublishingExtension publishing =
                                    project.getExtensions().getByType(PublishingExtension.class);
                            publishing.repositories(
                                    repos ->
                                            repos.maven(
                                                    repo -> repo.setName(PluginValidation.RELEASE_STAGING_REPO)));

                            stageCandidates.configure(
                                    task ->
                                            task.dependsOn(
                                                    extension
                                                            .getCandidates()
                                                            .map(
                                                                    cands -> {
                                                                        List<String> taskNames = new ArrayList<>();
                                                                        for (String pubName : cands) {
                                                                            String cap =
                                                                                    PluginValidation.capitalizePublication(
                                                                                            pubName);
                                                                            taskNames.add(
                                                                                    "publish"
                                                                                            + cap
                                                                                            + "PublicationToReleaseStagingRepository");
                                                                        }
                                                                        return taskNames;
                                                                    })));

                            project.afterEvaluate(
                                    evaluated -> {
                                        if (evaluated.getGradle().getStartParameter().getTaskNames().equals(List.of("help"))) {
                                            return;
                                        }
                                        URI resolvedStageUri =
                                                extension.getStagingRepository().get().getAsFile().toURI();
                                        MavenArtifactRepository stageRepo =
                                                (MavenArtifactRepository)
                                                        publishing
                                                                .getRepositories()
                                                                .findByName(PluginValidation.RELEASE_STAGING_REPO);
                                        if (stageRepo != null && stageRepo.getUrl() == null) {
                                            stageRepo.setUrl(resolvedStageUri);
                                        }
                                        List<String> resolvedProtected =
                                                List.copyOf(extension.getProtectedPublications().get());
                                        String resolvedStageUriStr = resolvedStageUri.toString();
                                        evaluated
                                                .getTasks()
                                                .withType(PublishToMavenRepository.class)
                                                .configureEach(
                                                        pubTask -> {
                                                            boolean isStagingTask =
                                                                    pubTask.getName()
                                                                            .endsWith("ToReleaseStagingRepository");
                                                            if (!isStagingTask) {
                                                                pubTask.dependsOn(releaseGate);
                                                            }
                                                            MavenArtifactRepository repo = pubTask.getRepository();
                                                            String repoName = repo == null ? null : repo.getName();
                                                            URI repoUrl = repo == null ? null : repo.getUrl();
                                                            String repoUrlStr = repoUrl == null ? null : repoUrl.toString();
                                                            pubTask.doFirst(
                                                                    new PublishRepositoryGuard(
                                                                            isStagingTask,
                                                                            repoName,
                                                                            repoUrlStr,
                                                                            resolvedStageUriStr,
                                                                            resolvedProtected));
                                                        });
                                    });
                        });
    }

    /**
     * Wires {@code java} plugin integration lazily: creates the isolated {@code releaseTest} source
     * set (excluding {@code main.output} and {@code main.runtimeClasspath}), excludes the
     * {@code release} tag from ordinary {@code test}, and registers {@code releaseScenarios}.
     *
     * @param project target Gradle project
     * @param extension project extension
     * @param stageCandidates stageCandidates task provider
     * @param releaseGate releaseGate task provider
     */
    private static void configureJavaIntegration(
            Project project,
            DefaultReleaseVerificationExtension extension,
            TaskProvider<StageCandidates> stageCandidates,
            TaskProvider<ReleaseGateTask> releaseGate) {
        project.getPluginManager()
                .withPlugin(
                        "java",
                        applied -> {
                            if (project.getTasks().getNames().contains("releaseScenarios")) {
                                throw new GradleException(
                                        "Conflicting task 'releaseScenarios' already registered on "
                                                + project.getPath());
                            }
                            JavaPluginExtension javaExt =
                                    project.getExtensions().getByType(JavaPluginExtension.class);
                            SourceSet releaseTest = javaExt.getSourceSets().create("releaseTest");
                            releaseTest.getJava().srcDir("src/releaseTest/java");
                            releaseTest.getResources().srcDir("src/releaseTest/resources");

                            project.getTasks()
                                    .named("test", Test.class)
                                    .configure(
                                            t ->
                                                    t.useJUnitPlatform(
                                                            opts -> opts.excludeTags("release")));

                            TaskProvider<Test> releaseScenarios =
                                    project.getTasks()
                                            .register(
                                                    "releaseScenarios",
                                                    Test.class,
                                                    task -> {
                                                        task.setGroup(GROUP_VERIFICATION);
                                                        task.setDescription(
                                                                "Run isolated release-tagged JUnit scenarios against staged candidates.");
                                                        task.dependsOn(stageCandidates);
                                                        task.setTestClassesDirs(releaseTest.getOutput().getClassesDirs());
                                                        task.setClasspath(releaseTest.getRuntimeClasspath());
                                                        task.useJUnitPlatform(
                                                                opts -> opts.includeTags("release"));
                                                        task.setMaxParallelForks(1);
                                                        task.getOutputs().upToDateWhen(t -> false);
                                                        task.getOutputs().doNotCacheIf("Live release scenarios", t -> true);
                                                    });

                            releaseGate.configure(
                                    gate ->
                                            gate.dependsOn(
                                                    extension
                                                            .getRequiredScenarios()
                                                            .map(
                                                                    ids ->
                                                                            ids.isEmpty()
                                                                                    ? List.of()
                                                                                    : List.of(releaseScenarios))));
                        });
    }

    /**
     * Binds declared project-local formal release tasks to depend on {@code releaseGate}, rejecting
     * wildcards, cross-project paths, or unknown task names.
     *
     * @param project target Gradle project
     * @param extension project extension
     * @param releaseGate releaseGate task provider
     */
    private static void configureFormalReleaseTasks(
            Project project,
            DefaultReleaseVerificationExtension extension,
            TaskProvider<ReleaseGateTask> releaseGate) {
        String projectPrefix = ":".equals(project.getPath()) ? ":" : project.getPath() + ":";
        project.afterEvaluate(
                evaluated -> {
                    if (evaluated.getGradle().getStartParameter().getTaskNames().equals(List.of("help"))) {
                        return;
                    }
                    Set<String> formalPaths = extension.getReleaseTasks().get();
                    for (String path : formalPaths) {
                        if (path == null || path.isBlank() || path.contains("*")) {
                            throw new GradleException(
                                    "Invalid or wildcard formal release task path: '" + path + "'");
                        }
                        if (!path.startsWith(projectPrefix)) {
                            throw new GradleException(
                                    "Cross-project or relative formal release task path forbidden: '"
                                            + path
                                            + "' (expected prefix '"
                                            + projectPrefix
                                            + "')");
                        }
                        String localName = path.substring(projectPrefix.length());
                        if (localName.isEmpty() || localName.contains(":")) {
                            throw new GradleException(
                                    "Invalid local formal release task path: '" + path + "'");
                        }
                        Task target = evaluated.getTasks().findByName(localName);
                        if (target == null) {
                            throw new GradleException("Missing formal release task: '" + path + "'");
                        }
                        target.dependsOn(releaseGate);
                    }
                });
    }

    /**
     * Configuration-cache-safe {@link org.gradle.api.Action} enforcing repository URL integrity on
     * {@code releaseStaging} and blocking direct source-to-remote publication tasks.
     */
    private static final class PublishRepositoryGuard implements org.gradle.api.Action<Task> {
        private final boolean isStagingTask;
        private final String repoName;
        private final String repoUrlStr;
        private final String expectedStageUri;
        private final List<String> allowedProtected;

        /**
         * Creates a publication repository guard capturing only immutable value types.
         *
         * @param isStagingTask {@code true} for local {@code releaseStaging} tasks
         * @param repoName target repository name captured at configuration time
         * @param repoUrlStr target repository URI string captured at configuration time
         * @param expectedStageUri expected local staging directory URI string
         * @param allowedProtected configured protected remote repository names
         */
        private PublishRepositoryGuard(
                boolean isStagingTask,
                String repoName,
                String repoUrlStr,
                String expectedStageUri,
                List<String> allowedProtected) {
            this.isStagingTask = isStagingTask;
            this.repoName = repoName;
            this.repoUrlStr = repoUrlStr;
            this.expectedStageUri = expectedStageUri;
            this.allowedProtected = allowedProtected;
        }

        /**
         * Enforces repository boundaries immediately before a {@link PublishToMavenRepository} task
         * executes without reading discarded configuration-cache properties.
         *
         * @param task executing publish task
         */
        @Override
        public void execute(Task task) {
            if (repoName == null || repoUrlStr == null) {
                throw new GradleException("Publication task " + task.getPath() + " has no target repository");
            }
            if (isStagingTask || PluginValidation.RELEASE_STAGING_REPO.equals(repoName)) {
                URI expected = URI.create(expectedStageUri);
                URI actual = URI.create(repoUrlStr);
                if (!"file".equalsIgnoreCase(actual.getScheme())) {
                    throw new GradleException(
                            "Same-name URL substitution rejected for releaseStaging: " + actual);
                }
                File expectedDir = new File(expected).getAbsoluteFile();
                File actualDir = new File(actual).getAbsoluteFile();
                if (!expectedDir.toPath().normalize().equals(actualDir.toPath().normalize())) {
                    throw new GradleException(
                            "releaseStaging URL mismatch: expected " + expectedDir + ", saw " + actualDir);
                }
                return;
            }
            if (!allowedProtected.contains(repoName)) {
                throw new GradleException(
                        "Blocked unclassified remote Maven repository '"
                                + repoName
                                + "' in "
                                + task.getPath());
            }
            throw new GradleException(
                    "Direct source-to-remote publication to protected repository '"
                            + repoName
                            + "' is forbidden; promote approved signed bytes through the independent uploader");
        }
    }
}
