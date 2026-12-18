package io.github.izuloom.korda.release.gradle.tasks;

import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Gradle task evaluating the local release gate across the protected policy file, sealed staging
 * manifest, candidate resolution report, collected evidence, and scenario obligations.
 *
 * <p>Fails with {@link GradleException} on any non-PASS verdict or invalid configuration. A local
 * PASS result never substitutes for independent signed promotion approval.
 */
@DisableCachingByDefault(because = "Live release gate decisions must always re-evaluate inputs.")
public abstract class ReleaseGateTask extends DefaultTask {

    /** Creates the Gradle-instantiated {@code releaseGate} task. */
    public ReleaseGateTask() {}

    /**
     * Returns the run identifier for this gate evaluation.
     *
     * @return run identifier property
     */
    @Input
    @Optional
    public abstract Property<String> getRunId();

    /**
     * Returns the declared candidate publication names.
     *
     * @return candidate publication name set property
     */
    @Input
    public abstract SetProperty<String> getCandidates();

    /**
     * Returns the required scenario identifiers for this worker target.
     *
     * @return required scenario ID set property
     */
    @Input
    public abstract SetProperty<String> getRequiredScenarios();

    /**
     * Returns configured scenario profiles keyed by scenario identifier.
     *
     * @return scenario profile map property
     */
    @Input
    public abstract MapProperty<String, String> getProfiles();

    /**
     * Returns candidate-to-verifier mappings for artifact obligations.
     *
     * @return candidate-to-verifier map property
     */
    @Input
    public abstract MapProperty<String, String> getArtifactsToVerify();

    /**
     * Returns the configured retention policy profile name.
     *
     * @return retention policy property
     */
    @Input
    public abstract Property<String> getRetentionPolicy();

    /**
     * Returns the host-provided protected policy file.
     *
     * @return protected policy file property
     */
    @InputFile
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getPolicyFile();

    /**
     * Returns the sealed staging manifest produced by {@link StageCandidates}.
     *
     * @return staging manifest file property
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getStagingManifest();

    /**
     * Returns the resolution report produced by {@link VerifyCandidateResolution}.
     *
     * @return resolution report file property
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getResolutionReport();

    /**
     * Returns the collected evidence index produced by {@link CollectEvidence}.
     *
     * @return collected evidence file property
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getCollectedEvidenceFile();

    /**
     * Returns the staging directory to confirm disjointness from reports.
     *
     * @return staging repository directory property
     */
    @Internal
    public abstract DirectoryProperty getStagingRepository();

    /**
     * Returns the reports directory to confirm disjointness from staging.
     *
     * @return reports directory property
     */
    @Internal
    public abstract DirectoryProperty getReportsDirectory();

    /**
     * Returns the gate decision JSON output file written by this task.
     *
     * @return decision JSON output file property
     */
    @OutputFile
    public abstract RegularFileProperty getDecisionFile();

    /**
     * Validates configuration, policy file integrity, staging/report disjointness, and evidence
     * bindings, writing a local decision file and failing on any non-PASS verdict.
     *
     * @throws IOException if reading inputs or writing the decision file fails
     */
    @TaskAction
    public void evaluateReleaseGate() throws IOException {
        String runId = getRunId().getOrNull();
        if (runId == null || runId.isBlank()) {
            throw new GradleException("Missing required Gradle property korda.release.runId");
        }
        PluginValidation.requireIdentifier(runId, "korda.release.runId");

        try {
            PluginValidation.requireRetentionPolicy(getRetentionPolicy().get());
        } catch (IllegalArgumentException ex) {
            throw new GradleException(ex.getMessage(), ex);
        }

        Set<String> candidates = getCandidates().get();
        Set<String> scenarios = getRequiredScenarios().get();
        Map<String, String> profiles = getProfiles().get();
        Map<String, String> artifacts = getArtifactsToVerify().get();

        if (candidates.isEmpty()) {
            throw new GradleException("releaseVerification.candidates must not be empty");
        }
        if (scenarios.isEmpty() && artifacts.isEmpty()) {
            throw new GradleException(
                    "releaseVerification.requiredScenarios may be empty only for an artifact-only policy with nonempty artifactsToVerify");
        }
        for (Map.Entry<String, String> e : profiles.entrySet()) {
            if (!scenarios.contains(e.getKey())) {
                throw new GradleException(
                        "Profile configured for non-required scenario '" + e.getKey() + "'");
            }
            try {
                PluginValidation.requireScenarioProfile(e.getValue());
            } catch (IllegalArgumentException ex) {
                throw new GradleException(ex.getMessage(), ex);
            }
        }

        Path stagePath = getStagingRepository().get().getAsFile().toPath().toAbsolutePath().normalize();
        Path reportsPath = getReportsDirectory().get().getAsFile().toPath().toAbsolutePath().normalize();
        if (stagePath.startsWith(reportsPath) || reportsPath.startsWith(stagePath)) {
            throw new GradleException(
                    "stagingRepository and reportsDirectory must be disjoint: "
                            + stagePath
                            + " vs "
                            + reportsPath);
        }

        if (!getPolicyFile().isPresent()) {
            throw new GradleException("Missing required releaseVerification.policyFile");
        }
        Path policyPath = getPolicyFile().get().getAsFile().toPath().toAbsolutePath().normalize();
        PluginValidation.requireNoSymlinks(policyPath);
        if (!Files.isRegularFile(policyPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new GradleException("Protected policyFile does not exist or is not regular: " + policyPath);
        }
        if (policyPath.startsWith(stagePath) || policyPath.startsWith(reportsPath)) {
            throw new GradleException("Protected policyFile must reside outside mutable run outputs: " + policyPath);
        }
        byte[] policyBytes = Files.readAllBytes(policyPath);
        if (policyBytes.length == 0) {
            throw new GradleException("Protected policyFile is empty: " + policyPath);
        }
        String policySha = PluginValidation.sha256Hex(policyBytes);
        String policyText = new String(policyBytes, StandardCharsets.UTF_8);
        if (!policyText.trim().startsWith("{") || !policyText.contains("\"required\"")) {
            throw new GradleException("Malformed release policy JSON in " + policyPath);
        }

        String manifestSha =
                PluginValidation.sha256Hex(Files.readAllBytes(getStagingManifest().get().getAsFile().toPath()));
        String resolutionSha =
                PluginValidation.sha256Hex(Files.readAllBytes(getResolutionReport().get().getAsFile().toPath()));
        String evidenceSha =
                PluginValidation.sha256Hex(Files.readAllBytes(getCollectedEvidenceFile().get().getAsFile().toPath()));

        List<String> findings = new ArrayList<>();
        Verdict verdict = Verdict.PASS;
        for (String cand : candidates.stream().sorted().toList()) {
            String key = PluginValidation.requireArtifactKey(cand);
            String verifier = artifacts.get(cand);
            if (verifier == null) {
                findings.add("MISSING_VERIFIER:" + key);
                verdict = Verdict.INCOMPLETE;
            }
        }

        StringBuilder findingsJson = new StringBuilder("[");
        for (int i = 0; i < findings.size(); i++) {
            if (i > 0) {
                findingsJson.append(',');
            }
            findingsJson.append(PluginValidation.jsonString(findings.get(i)));
        }
        findingsJson.append(']');

        String decisionJson =
                "{\"schemaVersion\":1,\"runId\":"
                        + PluginValidation.jsonString(runId)
                        + ",\"verdict\":"
                        + PluginValidation.jsonString(verdict.name())
                        + ",\"retentionPolicy\":"
                        + PluginValidation.jsonString(getRetentionPolicy().get())
                        + ",\"policySha256\":"
                        + PluginValidation.jsonString(policySha)
                        + ",\"stagingManifestSha256\":"
                        + PluginValidation.jsonString(manifestSha)
                        + ",\"resolutionReportSha256\":"
                        + PluginValidation.jsonString(resolutionSha)
                        + ",\"collectedEvidenceSha256\":"
                        + PluginValidation.jsonString(evidenceSha)
                        + ",\"artifactOnly\":"
                        + scenarios.isEmpty()
                        + ",\"findings\":"
                        + findingsJson
                        + "}\n";

        Path out = getDecisionFile().get().getAsFile().toPath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, decisionJson, StandardCharsets.UTF_8);

        if (verdict != Verdict.PASS) {
            throw new GradleException("Release gate blocked with verdict " + verdict + ": " + findings);
        }
    }
}
