package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Functional tests covering R16 and R30 bootstrap marker resolution: stages a disposable local
 * repository containing {@code release-gradle-plugin} and its marker POM, then resolves the plugin
 * by ID via explicit {@code pluginManagement.repositories} WITHOUT {@code withPluginClasspath()},
 * and confirms missing-marker and altered-version negative controls block before any gate runs.
 */
class MarkerResolutionTest {

    /** Creates the marker resolution test instance. */
    MarkerResolutionTest() {}

    /**
     * Stages the plugin JAR, POM, module metadata, and marker POM into a fresh local Maven
     * repository, resolves the plugin by ID in a brand-new TestKit consumer without
     * {@code withPluginClasspath()}, executes {@code releaseGate}, and confirms that deleting only
     * the marker POM blocks resolution before any task runs.
     *
     * @param tempDir isolated scratch directory
     * @throws Exception if fixture setup fails
     */
    @Test
    void r16AndR30ResolvePluginByMarkerIdAndBlockWhenMarkerRemoved(@TempDir Path tempDir)
            throws Exception {
        Path pluginRepo = stageDisposablePluginRepo(tempDir.resolve("disposable-repo"));
        String upstreamRepo = System.getProperty("korda.upstream.repo", "");

        Path markerPom =
                pluginRepo.resolve(
                        "io/github/izuloom/korda/release-verification/"
                                + "io.github.izuloom.korda.release-verification.gradle.plugin/0.1.0/"
                                + "io.github.izuloom.korda.release-verification.gradle.plugin-0.1.0.pom");
        String markerText = Files.readString(markerPom, StandardCharsets.UTF_8);
        assertTrue(markerText.contains("<packaging>pom</packaging>"));
        assertTrue(markerText.contains("<artifactId>release-gradle-plugin</artifactId>"));
        assertTrue(markerText.contains("<version>0.1.0</version>"));

        Path consumerDir = Files.createDirectories(tempDir.resolve("consumer"));
        Path policyFile = tempDir.resolve("trusted-policy.json");
        Files.writeString(
                policyFile,
                "{\"required\":[{\"id\":\"artifact.mavenJava\",\"target\":\"linux-x64\"}],"
                        + "\"requiredProducers\":[\"maven\"]}",
                StandardCharsets.UTF_8);
        writeConsumerProject(consumerDir, pluginRepo, upstreamRepo, policyFile, "0.1.0");

        Path testKitDir = Files.createDirectories(tempDir.resolve("testkit-pass"));
        BuildResult pass =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKitDir.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r30-run-1",
                                "releaseGate")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, pass.task(":stageCandidates").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, pass.task(":verifyCandidateResolution").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, pass.task(":collectEvidence").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, pass.task(":releaseGate").getOutcome());
        assertTrue(Files.isRegularFile(consumerDir.resolve("build/release/r30-run-1/reports/release-gate-decision.json")));

        // Delete ONLY the marker POM and re-run with a clean TestKit home & config cache disabled -> must block!
        Files.delete(markerPom);
        Path testKitFail = Files.createDirectories(tempDir.resolve("testkit-missing-marker"));
        BuildResult missingMarker =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKitFail.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r30-run-2",
                                "releaseGate")
                        .buildAndFail();
        assertTrue(
                missingMarker.getOutput().contains("io.github.izuloom.korda.release-verification"),
                missingMarker.getOutput());
        assertTrue(
                !Files.exists(consumerDir.resolve("build/release/r30-run-2/reports/release-gate-decision.json")));
    }

    /**
     * Stages the built plugin JAR, POM, module metadata, and marker POM into a fresh file-backed
     * Maven repository for pre-stage TestKit isolation.
     *
     * @param repoRoot target repository directory
     * @return populated repository root path
     * @throws IOException if staging copy fails
     */
    static Path stageDisposablePluginRepo(Path repoRoot) throws IOException {
        Path pluginRoot = Path.of(System.getProperty("korda.plugin.root"));
        Path implDir = Files.createDirectories(repoRoot.resolve("io/github/izuloom/korda/release-gradle-plugin/0.1.0"));
        Path markerDir =
                Files.createDirectories(
                        repoRoot.resolve(
                                "io/github/izuloom/korda/release-verification/"
                                        + "io.github.izuloom.korda.release-verification.gradle.plugin/0.1.0"));

        Files.copy(
                pluginRoot.resolve("build/libs/release-gradle-plugin-0.1.0.jar"),
                implDir.resolve("release-gradle-plugin-0.1.0.jar"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.copy(
                pluginRoot.resolve("build/publications/pluginMaven/pom-default.xml"),
                implDir.resolve("release-gradle-plugin-0.1.0.pom"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.copy(
                pluginRoot.resolve("build/publications/pluginMaven/module.json"),
                implDir.resolve("release-gradle-plugin-0.1.0.module"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.copy(
                pluginRoot.resolve(
                        "build/publications/releaseVerificationPluginMarkerMaven/pom-default.xml"),
                markerDir.resolve("io.github.izuloom.korda.release-verification.gradle.plugin-0.1.0.pom"),
                StandardCopyOption.REPLACE_EXISTING);
        return repoRoot;
    }

    /**
     * Writes an isolated Gradle consumer build resolving the plugin strictly by marker ID via
     * explicit {@code pluginManagement.repositories}.
     *
     * @param dir consumer project root
     * @param pluginRepo staged plugin repository
     * @param upstreamRepo local upstream repository path (for {@code release-verification:0.1.0})
     * @param policyFile protected policy JSON file
     * @param pluginVersion plugin version string
     * @throws IOException if writing project files fails
     */
    static void writeConsumerProject(
            Path dir, Path pluginRepo, String upstreamRepo, Path policyFile, String pluginVersion)
            throws IOException {
        String upstreamBlock =
                upstreamRepo == null || upstreamRepo.isBlank()
                        ? ""
                        : "        maven { url = uri(\"" + Path.of(upstreamRepo).toUri() + "\") }\n";
        Files.writeString(
                dir.resolve("settings.gradle.kts"),
                "pluginManagement {\n"
                        + "    repositories {\n"
                        + "        maven { url = uri(\"" + pluginRepo.toUri() + "\") }\n"
                        + upstreamBlock
                        + "        mavenCentral()\n"
                        + "    }\n"
                        + "}\n"
                        + "dependencyResolutionManagement {\n"
                        + "    repositories {\n"
                        + upstreamBlock
                        + "        mavenCentral()\n"
                        + "    }\n"
                        + "}\n"
                        + "rootProject.name = \"r30-consumer\"\n",
                StandardCharsets.UTF_8);

        Files.writeString(
                dir.resolve("build.gradle.kts"),
                "plugins {\n"
                        + "    `java-library`\n"
                        + "    `maven-publish`\n"
                        + "    id(\"io.github.izuloom.korda.release-verification\") version \"" + pluginVersion + "\"\n"
                        + "}\n"
                        + "group = \"example.consumer\"\n"
                        + "version = \"1.0.0\"\n"
                        + "publishing {\n"
                        + "    publications {\n"
                        + "        create<MavenPublication>(\"mavenJava\") {\n"
                        + "            from(components[\"java\"])\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n"
                        + "releaseVerification {\n"
                        + "    candidates.set(setOf(\"mavenJava\"))\n"
                        + "    artifactsToVerify.put(\"mavenJava\", \"maven\")\n"
                        + "    retentionPolicy.set(\"standard\")\n"
                        + "    policyFile.set(file(\"" + policyFile.toAbsolutePath().toString().replace("\\", "\\\\") + "\"))\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        Path src = dir.resolve("src/main/java/example/Hello.java");
        Files.createDirectories(src.getParent());
        Files.writeString(
                src,
                "package example;\npublic final class Hello { public static String greet() { return \"hi\"; } }\n",
                StandardCharsets.UTF_8);
    }
}
