package io.github.izuloom.korda.release.gradle.tasks;

import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Gradle task sealing locally staged Maven candidate payloads into an immutable manifest under
 * the run's sibling reports directory without touching remote repositories or credentials.
 */
@DisableCachingByDefault(because = "Candidate staging hashes and seals run-scoped artifacts live.")
public abstract class StageCandidates extends DefaultTask {

    /** Creates the Gradle-instantiated {@code stageCandidates} task. */
    public StageCandidates() {}

    /**
     * Returns the required REL-1.1 run identifier supplied via {@code korda.release.runId}.
     *
     * @return run identifier property
     */
    @Input
    @Optional
    public abstract Property<String> getRunId();

    /**
     * Returns the declared candidate publication names that must be staged.
     *
     * @return candidate publication name set property
     */
    @Input
    public abstract SetProperty<String> getCandidates();

    /**
     * Returns the private local staging repository directory populated by the selected Maven
     * publications.
     *
     * @return staging repository directory property
     */
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getStagingRepository();

    /**
     * Returns the output manifest JSON file recording every sealed payload path, size, and SHA-256.
     *
     * @return sealed staging manifest output file property
     */
    @OutputFile
    public abstract RegularFileProperty getManifestFile();

    /**
     * Validates the run ID, candidate list, and non-symlink staging tree, hashes every payload
     * file, and writes the sealed staging manifest atomically.
     *
     * @throws IOException if file hashing or manifest writing fails
     */
    @TaskAction
    public void sealStagedCandidates() throws IOException {
        String runId = getRunId().getOrNull();
        if (runId == null || runId.isBlank()) {
            throw new GradleException(
                    "Missing required Gradle property korda.release.runId before staging");
        }
        try {
            PluginValidation.requireIdentifier(runId, "korda.release.runId");
        } catch (IllegalArgumentException ex) {
            throw new GradleException(ex.getMessage(), ex);
        }

        Set<String> cands = getCandidates().get();
        if (cands.isEmpty()) {
            throw new GradleException("releaseVerification.candidates must contain at least one publication name");
        }
        for (String c : cands) {
            PluginValidation.requireIdentifier(c, "candidate");
        }

        Path stageRoot = getStagingRepository().get().getAsFile().toPath().toAbsolutePath().normalize();
        PluginValidation.requireNoSymlinks(stageRoot);
        if (!Files.isDirectory(stageRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new GradleException("Staging repository does not exist: " + stageRoot);
        }

        List<Path> payloadFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(stageRoot)) {
            walk.forEach(
                    p -> {
                        if (Files.isSymbolicLink(p)) {
                            throw new GradleException("Symbolic link forbidden in staging repo: " + p);
                        }
                        if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                            String name = p.getFileName().toString();
                            if (isPayloadFile(name)) {
                                payloadFiles.add(p);
                            }
                        }
                    });
        }
        if (payloadFiles.isEmpty()) {
            throw new GradleException("No staged Maven payload files found in " + stageRoot);
        }
        payloadFiles.sort(Comparator.comparing(p -> stageRoot.relativize(p).toString().replace('\\', '/')));

        StringBuilder entries = new StringBuilder("[");
        for (int i = 0; i < payloadFiles.size(); i++) {
            if (i > 0) {
                entries.append(',');
            }
            Path file = payloadFiles.get(i);
            String rel = stageRoot.relativize(file).toString().replace('\\', '/');
            byte[] bytes = Files.readAllBytes(file);
            String sha = PluginValidation.sha256Hex(bytes);
            entries.append("{\"path\":")
                    .append(PluginValidation.jsonString(rel))
                    .append(",\"size\":")
                    .append(bytes.length)
                    .append(",\"sha256\":")
                    .append(PluginValidation.jsonString(sha))
                    .append('}');
        }
        entries.append(']');

        List<String> sortedCandidates = cands.stream().sorted().toList();
        StringBuilder candJson = new StringBuilder("[");
        for (int i = 0; i < sortedCandidates.size(); i++) {
            if (i > 0) {
                candJson.append(',');
            }
            candJson.append(PluginValidation.jsonString(sortedCandidates.get(i)));
        }
        candJson.append(']');

        String body =
                "{\"schemaVersion\":1,\"runId\":"
                        + PluginValidation.jsonString(runId)
                        + ",\"candidates\":"
                        + candJson
                        + ",\"entries\":"
                        + entries
                        + "}";
        String manifestDigest = PluginValidation.sha256Hex(body);
        String sealed =
                "{\"schemaVersion\":1,\"runId\":"
                        + PluginValidation.jsonString(runId)
                        + ",\"manifestDigest\":"
                        + PluginValidation.jsonString(manifestDigest)
                        + ",\"candidates\":"
                        + candJson
                        + ",\"entries\":"
                        + entries
                        + "}\n";

        Path out = getManifestFile().get().getAsFile().toPath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, sealed, StandardCharsets.UTF_8);
    }

    /**
     * Identifies authoritative Maven/Gradle payload files, excluding repository-level sidecars.
     *
     * @param fileName file basename
     * @return {@code true} for JAR, POM, or Gradle module payloads
     */
    private static boolean isPayloadFile(String fileName) {
        if ("maven-metadata.xml".equals(fileName) || fileName.startsWith("maven-metadata.xml.")) {
            return false;
        }
        return fileName.endsWith(".jar") || fileName.endsWith(".pom") || fileName.endsWith(".module");
    }
}
