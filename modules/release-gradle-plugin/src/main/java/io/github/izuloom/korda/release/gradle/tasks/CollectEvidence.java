package io.github.izuloom.korda.release.gradle.tasks;

import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Gradle task importing bounded evidence report files from all registered {@code evidenceFrom}
 * producers and validating file ownership, run-directory containment, and SHA-256 digests.
 */
@DisableCachingByDefault(because = "Evidence collection hashes live run outputs without cache reuse.")
public abstract class CollectEvidence extends DefaultTask {

    private static final long MAX_REPORT_BYTES = 32L * 1024L * 1024L;

    /** Creates the Gradle-instantiated {@code collectEvidence} task. */
    public CollectEvidence() {}

    /**
     * Returns the run identifier for this verification run.
     *
     * @return run identifier property
     */
    @Input
    @Optional
    public abstract Property<String> getRunId();

    /**
     * Returns the sealed staging manifest emitted by {@link StageCandidates}.
     *
     * @return staging manifest file property
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getStagingManifest();

    /**
     * Returns the collection of registered producer report files wired via {@code evidenceFrom}.
     *
     * @return configurable file collection of producer report files
     */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getProducerReports();

    /**
     * Returns the lazy map from producer identifier to its report file path.
     *
     * @return producer-to-report-path map property
     */
    @Input
    public abstract MapProperty<String, String> getProducerReportPaths();

    /**
     * Returns the run's reports directory root that must contain every registered report file.
     *
     * @return reports directory property
     */
    @Internal
    public abstract DirectoryProperty getReportsDirectory();

    /**
     * Returns the aggregated evidence inventory JSON file written by this task.
     *
     * @return collected evidence output file property
     */
    @OutputFile
    public abstract RegularFileProperty getCollectedEvidenceFile();

    /**
     * Validates every registered producer report file (regular, non-symlink, unique path, inside
     * the assigned run root, bounded to 32 MiB) and writes a canonical collected-evidence index.
     *
     * @throws IOException if reading or hashing any report file fails
     */
    @TaskAction
    public void collectRegisteredEvidence() throws IOException {
        String runId = getRunId().getOrNull();
        if (runId == null || runId.isBlank()) {
            throw new GradleException("Missing korda.release.runId in collectEvidence");
        }
        PluginValidation.requireIdentifier(runId, "korda.release.runId");

        Path manifestPath = getStagingManifest().get().getAsFile().toPath();
        PluginValidation.requireNoSymlinks(manifestPath);
        String manifestSha = PluginValidation.sha256Hex(Files.readAllBytes(manifestPath));

        Path reportsRoot = getReportsDirectory().get().getAsFile().toPath().toAbsolutePath().normalize();
        Path runRoot = reportsRoot.getParent() != null ? reportsRoot.getParent() : reportsRoot;

        Map<String, String> producerPaths = getProducerReportPaths().get();
        List<String> sortedProducers = producerPaths.keySet().stream().sorted().toList();
        Set<Path> seenPaths = new HashSet<>();

        StringBuilder items = new StringBuilder("[");
        for (int i = 0; i < sortedProducers.size(); i++) {
            if (i > 0) {
                items.append(',');
            }
            String producer = sortedProducers.get(i);
            PluginValidation.requireIdentifier(producer, "producer");
            Path reportPath = Path.of(producerPaths.get(producer)).toAbsolutePath().normalize();
            PluginValidation.requireNoSymlinks(reportPath);
            if (!reportPath.startsWith(runRoot)) {
                throw new GradleException(
                        "Evidence report for producer '"
                                + producer
                                + "' escapes assigned run root ("
                                + runRoot
                                + "): "
                                + reportPath);
            }
            if (!seenPaths.add(reportPath)) {
                throw new GradleException(
                        "Competing evidence writers mapped to the same report file: " + reportPath);
            }
            if (!Files.isRegularFile(reportPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new GradleException(
                        "Missing report file for producer '" + producer + "': " + reportPath);
            }
            long size = Files.size(reportPath);
            if (size <= 0L || size > MAX_REPORT_BYTES) {
                throw new GradleException(
                        "Evidence report for producer '" + producer + "' has invalid size " + size);
            }
            byte[] bytes = Files.readAllBytes(reportPath);
            String sha = PluginValidation.sha256Hex(bytes);
            items.append("{\"producer\":")
                    .append(PluginValidation.jsonString(producer))
                    .append(",\"size\":")
                    .append(bytes.length)
                    .append(",\"sha256\":")
                    .append(PluginValidation.jsonString(sha))
                    .append('}');
        }
        items.append(']');

        String json =
                "{\"schemaVersion\":1,\"runId\":"
                        + PluginValidation.jsonString(runId)
                        + ",\"stagingManifestSha256\":"
                        + PluginValidation.jsonString(manifestSha)
                        + ",\"records\":"
                        + items
                        + "}\n";
        Path out = getCollectedEvidenceFile().get().getAsFile().toPath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, json, StandardCharsets.UTF_8);
    }
}
