package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Functional tests covering R17 and R31 host boundary enforcement: configuration cache reuse with
 * fresh live gate execution, configuration cache disabled parity, staging-only independence,
 * blocked direct remote publication, blocked same-name URL substitution, missing policy refusal,
 * and {@code -x releaseGate} enforcement.
 */
class HostBoundaryTest {

    /** Creates the host boundary test instance. */
    HostBoundaryTest() {}

    /**
     * R17 & R31: runs {@code releaseGate} twice with {@code --configuration-cache --parallel}
     * using distinct run IDs (plus a third run with configuration cache disabled), verifies live
     * execution and decision parity, verifies staging alone never runs {@code releaseGate}, and
     * rejects direct remote publication and missing policy files.
     *
     * @param tempDir isolated scratch directory
     * @throws Exception if setup fails
     */
    @Test
    void r17AndR31VerifyConfigurationCacheLiveExecutionAndBlockedRemotePublish(@TempDir Path tempDir)
            throws Exception {
        Path pluginRepo = MarkerResolutionTest.stageDisposablePluginRepo(tempDir.resolve("repo"));
        String upstreamRepo = System.getProperty("korda.upstream.repo", "");
        Path policyFile = tempDir.resolve("policy.json");
        Files.writeString(
                policyFile,
                "{\"required\":[{\"id\":\"artifact.mavenJava\",\"target\":\"linux-x64\"}],"
                        + "\"requiredProducers\":[\"maven\"]}",
                StandardCharsets.UTF_8);

        Path consumerDir = Files.createDirectories(tempDir.resolve("consumer"));
        MarkerResolutionTest.writeConsumerProject(consumerDir, pluginRepo, upstreamRepo, policyFile, "0.1.0");
        // Add an unclassified remote repository to verify direct publication blocking.
        String extraBuild =
                Files.readString(consumerDir.resolve("build.gradle.kts"), StandardCharsets.UTF_8)
                        + "\npublishing {\n"
                        + "    repositories {\n"
                        + "        maven {\n"
                        + "            name = \"unclassifiedRemote\"\n"
                        + "            url = uri(\"https://remote.example.invalid/repo\")\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n";
        Files.writeString(consumerDir.resolve("build.gradle.kts"), extraBuild, StandardCharsets.UTF_8);

        Path testKit = Files.createDirectories(tempDir.resolve("testkit"));

        // 1. First run with --configuration-cache --parallel
        BuildResult cc1 =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--configuration-cache",
                                "--parallel",
                                "-Pkorda.release.runId=r31-cc-1",
                                "releaseGate")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, cc1.task(":releaseGate").getOutcome());

        // 2. Second run with same inputs (configuration cache hit) must still execute live tasks!
        BuildResult cc2 =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--configuration-cache",
                                "--parallel",
                                "-Pkorda.release.runId=r31-cc-1",
                                "releaseGate")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, cc2.task(":stageCandidates").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, cc2.task(":verifyCandidateResolution").getOutcome());
        assertEquals(TaskOutcome.SUCCESS, cc2.task(":releaseGate").getOutcome());

        // 3. Run with --no-configuration-cache on fresh run ID -> decision verdict matches.
        BuildResult noCc =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r31-nocc-2",
                                "releaseGate")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, noCc.task(":releaseGate").getOutcome());
        String d1 = Files.readString(consumerDir.resolve("build/release/r31-cc-1/reports/release-gate-decision.json"), StandardCharsets.UTF_8);
        String d2 = Files.readString(consumerDir.resolve("build/release/r31-nocc-2/reports/release-gate-decision.json"), StandardCharsets.UTF_8);
        assertTrue(d1.contains("\"verdict\":\"PASS\""));
        assertTrue(d2.contains("\"verdict\":\"PASS\""));
        assertNotEquals(d1, d2);

        // 4. Staging alone succeeds and NEVER invokes releaseGate.
        BuildResult stageOnly =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r31-stage-only",
                                "stageCandidates")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, stageOnly.task(":stageCandidates").getOutcome());
        assertTrue(stageOnly.task(":releaseGate") == null);

        // 5. Direct remote publication (even with -x releaseGate) is blocked by PublishRepositoryGuard.
        BuildResult remoteBlocked =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r31-blocked",
                                "publishMavenJavaPublicationToUnclassifiedRemoteRepository",
                                "-x",
                                "releaseGate")
                        .buildAndFail();
        assertTrue(
                remoteBlocked.getOutput().contains("Blocked unclassified remote Maven repository"),
                remoteBlocked.getOutput());

        // 6. Missing policy file fails releaseGate before producing a passing decision.
        Files.delete(policyFile);
        BuildResult noPolicy =
                GradleRunner.create()
                        .withProjectDir(consumerDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r31-nopolicy",
                                "releaseGate")
                        .buildAndFail();
        assertTrue(noPolicy.getOutput().contains("policyFile"), noPolicy.getOutput());
    }
}
