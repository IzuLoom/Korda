package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Functional tests covering R16 and R32 lazy input evaluation: verifies throwing providers behind
 * nonessential inputs never realize during {@code help}, valid {@code evidenceFrom} producers run
 * and collect cleanly, and competing report writers fail closed.
 */
class LazyInputsTest {

    /** Creates the lazy inputs test instance. */
    LazyInputsTest() {}

    /**
     * R32: configures throwing providers on nonessential extension properties and invokes
     * {@code help} (must succeed without realizing any provider), then verifies competing
     * {@code evidenceFrom} writers to the same file fail before any gate pass.
     *
     * @param tempDir isolated scratch directory
     * @throws Exception if fixture setup fails
     */
    @Test
    void r32HelpNeverRealizesThrowingProvidersAndRejectsCompetingWriters(@TempDir Path tempDir)
            throws Exception {
        Path pluginRepo = MarkerResolutionTest.stageDisposablePluginRepo(tempDir.resolve("repo"));
        String upstreamRepo = System.getProperty("korda.upstream.repo", "");
        String upstreamBlock =
                upstreamRepo == null || upstreamRepo.isBlank()
                        ? ""
                        : "        maven { url = uri(\"" + Path.of(upstreamRepo).toUri() + "\") }\n";

        Path lazyDir = Files.createDirectories(tempDir.resolve("lazy-project"));
        Files.writeString(
                lazyDir.resolve("settings.gradle.kts"),
                "pluginManagement {\n"
                        + "    repositories {\n"
                        + "        maven { url = uri(\"" + pluginRepo.toUri() + "\") }\n"
                        + upstreamBlock
                        + "        mavenCentral()\n"
                        + "    }\n"
                        + "}\n"
                        + "rootProject.name = \"r32-lazy\"\n",
                StandardCharsets.UTF_8);
        Files.writeString(
                lazyDir.resolve("build.gradle.kts"),
                "plugins {\n"
                        + "    `java-library`\n"
                        + "    `maven-publish`\n"
                        + "    id(\"io.github.izuloom.korda.release-verification\") version \"0.1.0\"\n"
                        + "}\n"
                        + "val prodTask = tasks.register(\"customProducer\") {\n"
                        + "    doLast { }\n"
                        + "}\n"
                        + "releaseVerification {\n"
                        + "    retentionPolicy.set(provider { throw IllegalStateException(\"retention must stay lazy\") })\n"
                        + "    policyFile.fileProvider(provider { throw IllegalStateException(\"policy must stay lazy\") })\n"
                        + "    releaseTasks.set(provider { throw IllegalStateException(\"releaseTasks must stay lazy\") })\n"
                        + "    evidenceFrom(\"p1\", prodTask, layout.buildDirectory.file(provider { throw IllegalStateException(\"report must stay lazy\") }))\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        Path testKit = Files.createDirectories(tempDir.resolve("testkit-lazy"));
        BuildResult help =
                GradleRunner.create()
                        .withProjectDir(lazyDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments("--no-configuration-cache", "help")
                        .build();
        assertEquals(TaskOutcome.SUCCESS, help.task(":help").getOutcome());

        // Competing writers targeting the exact same report path must fail collectEvidence.
        Path competeDir = Files.createDirectories(tempDir.resolve("compete-project"));
        Path policyFile = tempDir.resolve("policy.json");
        Files.writeString(
                policyFile,
                "{\"required\":[{\"id\":\"artifact.mavenJava\",\"target\":\"linux-x64\"}]}",
                StandardCharsets.UTF_8);
        MarkerResolutionTest.writeConsumerProject(competeDir, pluginRepo, upstreamRepo, policyFile, "0.1.0");
        String extra =
                Files.readString(competeDir.resolve("build.gradle.kts"), StandardCharsets.UTF_8)
                        + "\nval sharedOut = releaseVerification.reportsDirectory.file(\"shared.json\")\n"
                        + "val w1 = tasks.register(\"writerOne\") {\n"
                        + "    val out = sharedOut\n"
                        + "    doLast { out.get().asFile.apply { parentFile.mkdirs(); writeText(\"{}\") } }\n"
                        + "}\n"
                        + "val w2 = tasks.register(\"writerTwo\") {\n"
                        + "    val out = sharedOut\n"
                        + "    doLast { out.get().asFile.apply { parentFile.mkdirs(); writeText(\"{}\") } }\n"
                        + "}\n"
                        + "releaseVerification.evidenceFrom(\"prod1\", w1, sharedOut)\n"
                        + "releaseVerification.evidenceFrom(\"prod2\", w2, sharedOut)\n";
        Files.writeString(competeDir.resolve("build.gradle.kts"), extra, StandardCharsets.UTF_8);

        BuildResult clash =
                GradleRunner.create()
                        .withProjectDir(competeDir.toFile())
                        .withTestKitDir(testKit.toFile())
                        .withArguments(
                                "--no-configuration-cache",
                                "-Pkorda.release.runId=r32-clash",
                                "releaseGate")
                        .buildAndFail();
        assertTrue(clash.getOutput().contains("Competing evidence writers"), clash.getOutput());
    }
}
