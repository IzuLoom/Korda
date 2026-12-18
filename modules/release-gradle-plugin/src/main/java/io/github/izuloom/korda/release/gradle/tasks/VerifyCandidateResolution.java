package io.github.izuloom.korda.release.gradle.tasks;

import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Gradle task verifying candidate publication coverage, verifier allowlists, and artifact key
 * derivation ({@code artifact.<publicationName>}) against the sealed staging manifest.
 */
@DisableCachingByDefault(because = "Candidate resolution verification always inspects the current run.")
public abstract class VerifyCandidateResolution extends DefaultTask {

    /** Creates the Gradle-instantiated {@code verifyCandidateResolution} task. */
    public VerifyCandidateResolution() {}

    /**
     * Returns the run identifier for this verification run.
     *
     * @return run identifier property
     */
    @Input
    @Optional
    public abstract Property<String> getRunId();

    /**
     * Returns the staged candidate publication names.
     *
     * @return candidate publication name set property
     */
    @Input
    public abstract SetProperty<String> getCandidates();

    /**
     * Returns the candidate-to-verifier mapping configured on the extension.
     *
     * @return candidate-to-verifier map property
     */
    @Input
    public abstract MapProperty<String, String> getArtifactsToVerify();

    /**
     * Returns the sealed staging manifest emitted by {@link StageCandidates}.
     *
     * @return staging manifest file property
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getStagingManifest();

    /**
     * Returns the output JSON report recording verified artifact obligations.
     *
     * @return resolution report file property
     */
    @OutputFile
    public abstract RegularFileProperty getResolutionReport();

    /**
     * Verifies that every staged candidate maps to an approved verifier and derives its exact
     * {@code artifact.<publicationName>} key, writing a deterministic resolution report.
     *
     * @throws IOException if reading the staging manifest or writing the report fails
     */
    @TaskAction
    public void verifyResolution() throws IOException {
        String runId = getRunId().getOrNull();
        if (runId == null || runId.isBlank()) {
            throw new GradleException("Missing korda.release.runId in verifyCandidateResolution");
        }
        PluginValidation.requireIdentifier(runId, "korda.release.runId");

        Set<String> candidates = getCandidates().get();
        Map<String, String> verifiers = getArtifactsToVerify().get();
        if (candidates.isEmpty()) {
            throw new GradleException("No candidates configured for verification");
        }
        for (String cand : candidates) {
            if (!verifiers.containsKey(cand)) {
                throw new GradleException(
                        "Candidate publication '" + cand + "' is missing from artifactsToVerify");
            }
        }
        for (String key : verifiers.keySet()) {
            if (!candidates.contains(key)) {
                throw new GradleException(
                        "artifactsToVerify references unknown candidate publication '" + key + "'");
            }
        }

        Path manifestPath = getStagingManifest().get().getAsFile().toPath();
        PluginValidation.requireNoSymlinks(manifestPath);
        byte[] manifestBytes = Files.readAllBytes(manifestPath);
        String manifestSha = PluginValidation.sha256Hex(manifestBytes);

        List<String> sortedCandidates = candidates.stream().sorted().toList();
        StringBuilder items = new StringBuilder("[");
        for (int i = 0; i < sortedCandidates.size(); i++) {
            if (i > 0) {
                items.append(',');
            }
            String pub = sortedCandidates.get(i);
            String artifactKey;
            String verifierId;
            try {
                artifactKey = PluginValidation.requireArtifactKey(pub);
                verifierId = PluginValidation.requireApprovedVerifier(verifiers.get(pub));
            } catch (IllegalArgumentException ex) {
                throw new GradleException(ex.getMessage(), ex);
            }
            items.append("{\"publication\":")
                    .append(PluginValidation.jsonString(pub))
                    .append(",\"key\":")
                    .append(PluginValidation.jsonString(artifactKey))
                    .append(",\"producer\":")
                    .append(PluginValidation.jsonString(verifierId))
                    .append(",\"status\":\"VERIFIED\"}");
        }
        items.append(']');

        String report =
                "{\"schemaVersion\":1,\"runId\":"
                        + PluginValidation.jsonString(runId)
                        + ",\"stagingManifestSha256\":"
                        + PluginValidation.jsonString(manifestSha)
                        + ",\"obligations\":"
                        + items
                        + "}\n";
        Path out = getResolutionReport().get().getAsFile().toPath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, report, StandardCharsets.UTF_8);
    }
}
