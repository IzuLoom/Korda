package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseGate;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Sealed external integration consumer for {@code release-gradle-plugin} covering R30 (independent
 * Gradle consumer resolving the sealed plugin marker by ID without {@code withPluginClasspath()}
 * alongside sealed {@code release-verification-junit}) and R38 (independent two-publication
 * artifact-only gate verification over the real sealed plugin JAR and marker POM).
 */
public final class ReleaseGradlePluginIntegration {

    private static final String PLUGIN_ID = "io.github.izuloom.korda.release-verification";
    private static final String TARGET = "linux-x64";

    /** Prevents instantiation of this integration entry point. */
    private ReleaseGradlePluginIntegration() {}

    /**
     * Executes sealed R30 and R38 verification checks against the staged {@code release-gradle-plugin}
     * candidate and verified local upstream repository.
     *
     * @param args unused command-line arguments
     * @throws Exception if any external Gradle build or gate assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path candidateRepo = Path.of(requireProp("korda.candidate.repo"));
        String candVersion = requireProp("korda.candidate.version");
        Path upstreamRepo = Path.of(requireProp("korda.upstream.repo"));
        Path wrapperJar = Path.of(requireProp("korda.wrapper.jar"));
        Path gradleUserHome = Path.of(requireProp("korda.gradle.user.home"));
        Path laneDir = Path.of(requireProp("korda.lane.dir"));
        String junitVersion = requireProp("korda.junit.version");
        Path currentJavaHome = Path.of(System.getProperty("java.home"));

        Path workDir = Files.createTempDirectory(laneDir, "rgp-integration-").toRealPath();
        try {
            verifySealedR30MarkerAndJunitScenarios(
                    workDir,
                    candidateRepo,
                    candVersion,
                    upstreamRepo,
                    junitVersion,
                    wrapperJar,
                    gradleUserHome,
                    currentJavaHome);
            verifySealedR38TwoPublicationGate(workDir, candidateRepo, candVersion);
        } finally {
            deleteRecursively(workDir);
        }
    }

    /**
     * Verifies R30 in an isolated Gradle project: resolves {@code io.github.izuloom.korda.release-verification}
     * strictly by marker ID from {@code candidateRepo}, executes {@code releaseScenarios} backed by
     * sealed {@code release-verification-junit}, verifies {@code releaseGate} passes, and confirms
     * removing the marker POM blocks plugin resolution before any task runs.
     *
     * @param workDir isolated scratch root
     * @param candidateRepo sealed plugin candidate repository
     * @param candVersion candidate version
     * @param upstreamRepo verified local upstream repository
     * @param junitVersion verified {@code release-verification-junit} version
     * @param wrapperJar path to {@code gradle-wrapper.jar}
     * @param gradleUserHome cached Gradle user home
     * @param javaHome JVM installation running the Gradle host
     * @throws Exception if any positive or negative assertion fails
     */
    private static void verifySealedR30MarkerAndJunitScenarios(
            Path workDir,
            Path candidateRepo,
            String candVersion,
            Path upstreamRepo,
            String junitVersion,
            Path wrapperJar,
            Path gradleUserHome,
            Path javaHome)
            throws Exception {
        Path projectDir = Files.createDirectories(workDir.resolve("r30-project"));
        Path hostRoot = Files.createDirectories(workDir.resolve("r30-host"));
        Path outputDir = Files.createDirectories(hostRoot.resolve("out"));
        Files.createDirectories(outputDir.resolve("runner"));
        Files.createDirectories(hostRoot.resolve("fixtures"));
        Path planFile = hostRoot.resolve("plan.json");
        Path idFile = hostRoot.resolve("identity.json");
        Path policyFile = hostRoot.resolve("policy.json");

        String scenarioId = "integration.roundtrip";
        String methodDesc =
                "example.SampleReleaseTest#roundtrip(Lio/github/izuloom/korda/release/ReleaseContext;)V";
        writeScenarioLaunchFiles(planFile, idFile, policyFile, scenarioId, methodDesc);

        writeR30ConsumerProject(
                projectDir,
                candidateRepo,
                candVersion,
                upstreamRepo,
                junitVersion,
                policyFile,
                planFile,
                idFile,
                outputDir,
                scenarioId);

        ProcessOutcome pass =
                runGradle(
                        projectDir,
                        wrapperJar,
                        gradleUserHome,
                        javaHome,
                        List.of(
                                "--no-daemon",
                                "--no-build-cache",
                                "--no-configuration-cache",
                                "--max-workers=2",
                                "--console=plain",
                                "-Pkorda.release.runId=r30-sealed-pass",
                                "releaseGate"));
        if (pass.exitCode != 0) {
            throw new IllegalStateException(
                    "Expected sealed R30 Gradle build to pass, exit="
                            + pass.exitCode
                            + "\n"
                            + pass.output);
        }
        Path decisionFile = projectDir.resolve("build/release/r30-sealed-pass/reports/release-gate-decision.json");
        if (!Files.isRegularFile(decisionFile)
                || !Files.readString(decisionFile, StandardCharsets.UTF_8).contains("\"verdict\":\"PASS\"")) {
            throw new IllegalStateException("Missing PASS decision JSON at " + decisionFile);
        }
        long evidenceFiles;
        try (var stream = Files.list(outputDir)) {
            evidenceFiles =
                    stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                            .count();
        }
        if (evidenceFiles < 1) {
            throw new IllegalStateException(
                    "Expected releaseScenarios JUnit worker to emit sealed JSON evidence in " + outputDir);
        }

        // Negative R30 control: copy candidateRepo without the marker POM -> resolution MUST fail.
        Path noMarkerRepo = copyWithoutMarker(candidateRepo, workDir.resolve("no-marker-repo"));
        Path negProjectDir = Files.createDirectories(workDir.resolve("r30-neg-project"));
        writeR30ConsumerProject(
                negProjectDir,
                noMarkerRepo,
                candVersion,
                upstreamRepo,
                junitVersion,
                policyFile,
                planFile,
                idFile,
                outputDir,
                scenarioId);
        ProcessOutcome missing =
                runGradle(
                        negProjectDir,
                        wrapperJar,
                        gradleUserHome,
                        javaHome,
                        List.of(
                                "--no-daemon",
                                "--no-build-cache",
                                "--no-configuration-cache",
                                "--max-workers=2",
                                "--console=plain",
                                "-Pkorda.release.runId=r30-sealed-missing",
                                "releaseGate"));
        if (missing.exitCode == 0 || !missing.output.contains(PLUGIN_ID)) {
            throw new IllegalStateException(
                    "Expected missing marker POM to block plugin resolution, exit="
                            + missing.exitCode
                            + "\n"
                            + missing.output);
        }
    }

    /**
     * Verifies R38 against the real sealed {@code release-gradle-plugin} implementation JAR and
     * marker POM: confirms independent evaluation of {@code artifact.pluginMaven} and
     * {@code artifact.releaseVerificationPluginMarkerMaven}, and verifies omitted marker, failed
     * observation, and mutated marker bytes all block promotion.
     *
     * @param workDir isolated scratch root
     * @param candidateRepo sealed candidate repository
     * @param candVersion candidate version
     * @throws Exception if gate verification fails
     */
    private static void verifySealedR38TwoPublicationGate(
            Path workDir, Path candidateRepo, String candVersion) throws Exception {
        String implRel =
                "io/github/izuloom/korda/release-gradle-plugin/"
                        + candVersion
                        + "/release-gradle-plugin-"
                        + candVersion
                        + ".jar";
        String markerRel =
                "io/github/izuloom/korda/release-verification/"
                        + "io.github.izuloom.korda.release-verification.gradle.plugin/"
                        + candVersion
                        + "/io.github.izuloom.korda.release-verification.gradle.plugin-"
                        + candVersion
                        + ".pom";

        Path implPath = candidateRepo.resolve(implRel);
        Path markerPath = candidateRepo.resolve(markerRel);
        if (!Files.isRegularFile(implPath) || !Files.isRegularFile(markerPath)) {
            throw new IllegalStateException("Missing sealed plugin JAR or marker POM in " + candidateRepo);
        }
        String markerXml = Files.readString(markerPath, StandardCharsets.UTF_8);
        if (!markerXml.contains("<packaging>pom</packaging>")
                || !markerXml.contains("<artifactId>release-gradle-plugin</artifactId>")
                || !markerXml.contains("<version>" + candVersion + "</version>")) {
            throw new IllegalStateException("Sealed marker POM lacks expected implementation binding");
        }

        // Enumerate all 6 sealed payloads in candidateRepo for strict CandidateSet.manifest binding.
        List<FileEntry> allEntries = collectRepositoryEntries(candidateRepo, candVersion);
        if (allEntries.size() != 6) {
            throw new IllegalStateException("Expected 6 sealed plugin payloads, found " + allEntries.size());
        }

        CandidateSet candidate =
                CandidateSet.manifest(
                        "release-gradle-plugin-" + candVersion,
                        "a".repeat(40),
                        candidateRepo,
                        allEntries);

        ScenarioKey implKey = new ScenarioKey("artifact.pluginMaven", TARGET);
        ScenarioKey markerKey = new ScenarioKey("artifact.releaseVerificationPluginMarkerMaven", TARGET);
        Settings once =
                new Settings(
                        Mode.ONCE,
                        Level.NORMAL,
                        OptionalLong.of(1L),
                        Optional.empty(),
                        1,
                        OptionalInt.empty(),
                        0,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(5),
                        0L,
                        Set.of());
        Map<ScenarioKey, Settings> floors = new LinkedHashMap<>();
        floors.put(implKey, once);
        floors.put(markerKey, once);
        String policyPayload = buildOncePolicyPayload(List.of(implKey, markerKey));
        Policy policy =
                new Policy(
                        sha256(policyPayload.getBytes(StandardCharsets.UTF_8)),
                        Set.of(implKey, markerKey),
                        floors,
                        Set.of("maven"),
                        Duration.ofMinutes(5),
                        1);
        ReleasePlan plan = ReleasePlan.resolve(policy, once, Map.of(), Map.of(), Map.of());

        Identity implJob =
                new Identity(
                        candidate.releaseId(),
                        candidate.commit(),
                        "v" + candVersion,
                        "pipe-r38",
                        "job-impl",
                        1,
                        candidate.digest(),
                        policy.digest(),
                        plan.planDigest());
        Identity markerJob =
                new Identity(
                        candidate.releaseId(),
                        candidate.commit(),
                        "v" + candVersion,
                        "pipe-r38",
                        "job-marker",
                        1,
                        candidate.digest(),
                        policy.digest(),
                        plan.planDigest());

        Instant now = Instant.parse("2026-12-18T12:00:00Z");
        Evidence implPass = artifactPassEvidence(implJob, implKey, now);
        Evidence markerPass = artifactPassEvidence(markerJob, markerKey, now);

        Decision ok =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass, markerPass), now);
        if (ok.verdict() != Verdict.PASS) {
            throw new IllegalStateException("Expected PASS for R38 sealed gate, got " + ok);
        }

        Decision omitted =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass), now);
        if (omitted.verdict() != Verdict.INCOMPLETE) {
            throw new IllegalStateException("Expected INCOMPLETE when marker omitted, got " + omitted);
        }

        Evidence markerFail =
                new Evidence(
                        markerJob,
                        markerKey,
                        "maven",
                        "verifier-1.0",
                        now.minusSeconds(10),
                        now.minusSeconds(1),
                        1,
                        Verdict.FAIL,
                        new Counts(1, 1, 0, 1, 0, 0, 0, 0, 1_000_000L, List.of()),
                        sha256("marker-failed".getBytes(StandardCharsets.UTF_8)),
                        "1".repeat(64),
                        "2".repeat(64),
                        List.of(new Finding("ASSERTION", "PASS", "FAIL", OptionalLong.empty())));
        Decision failed =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass, markerFail), now);
        if (failed.verdict() != Verdict.FAIL) {
            throw new IllegalStateException("Expected FAIL when marker observation failed, got " + failed);
        }

        // Mutated marker copy must change candidate digest and cause FAIL against original evidence.
        Path mutatedRepo = Files.createDirectories(workDir.resolve("r38-mutated"));
        try (var stream = Files.walk(candidateRepo)) {
            for (Path src : stream.toList()) {
                Path rel = candidateRepo.relativize(src);
                Path dst = mutatedRepo.resolve(rel);
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        Path mutatedMarker = mutatedRepo.resolve(markerRel);
        byte[] tamperedMarkerBytes = (markerXml + "\n<!-- tampered -->\n").getBytes(StandardCharsets.UTF_8);
        Files.write(mutatedMarker, tamperedMarkerBytes);

        CandidateSet mutatedCandidate =
                CandidateSet.manifest(
                        candidate.releaseId(),
                        candidate.commit(),
                        mutatedRepo,
                        collectRepositoryEntries(mutatedRepo, candVersion));
        Decision mutated =
                ReleaseGate.evaluate(
                        policy,
                        plan,
                        mutatedCandidate,
                        Set.of(implJob, markerJob),
                        List.of(implPass, markerPass),
                        now);
        if (mutated.verdict() != Verdict.FAIL) {
            throw new IllegalStateException("Expected FAIL for mutated marker bytes, got " + mutated);
        }
    }

    /**
     * Walks a staged plugin repository and builds sorted {@link FileEntry} records covering all
     * implementation and marker payloads.
     *
     * @param repoRoot staged repository root
     * @param version candidate version
     * @return sorted list of file entries
     * @throws Exception if reading or hashing files fails
     */
    private static List<FileEntry> collectRepositoryEntries(Path repoRoot, String version)
            throws Exception {
        List<FileEntry> entries = new ArrayList<>();
        try (var stream = Files.walk(repoRoot)) {
            List<Path> files = stream.filter(Files::isRegularFile).sorted().toList();
            for (Path f : files) {
                String rel = repoRoot.relativize(f).toString().replace('\\', '/');
                byte[] bytes = Files.readAllBytes(f);
                String gav =
                        rel.contains("release-verification.gradle.plugin")
                                ? PLUGIN_ID + ":" + PLUGIN_ID + ".gradle.plugin:" + version
                                : "io.github.izuloom.korda:release-gradle-plugin:" + version;
                String classifier = "";
                if (rel.endsWith("-sources.jar")) {
                    classifier = "sources";
                } else if (rel.endsWith("-javadoc.jar")) {
                    classifier = "javadoc";
                }
                entries.add(new FileEntry(rel, gav, classifier, bytes.length, sha256(bytes)));
            }
        }
        return entries;
    }

    /**
     * Writes an isolated Gradle consumer project applying the sealed plugin by ID and executing a
     * {@code @ReleaseScenario} test via {@code release-verification-junit}.
     *
     * @param dir consumer project root
     * @param pluginRepo repository supplying the plugin and marker
     * @param pluginVersion candidate plugin version
     * @param upstreamRepo repository supplying {@code release-verification} and {@code release-verification-junit}
     * @param junitVersion verified {@code release-verification-junit} version
     * @param policyFile protected policy file
     * @param planFile execution plan JSON file for {@code ReleaseExtension}
     * @param idFile execution identity JSON file for {@code ReleaseExtension}
     * @param outputDir evidence output directory
     * @param scenarioId scenario identifier
     * @throws IOException if writing project files fails
     */
    private static void writeR30ConsumerProject(
            Path dir,
            Path pluginRepo,
            String pluginVersion,
            Path upstreamRepo,
            String junitVersion,
            Path policyFile,
            Path planFile,
            Path idFile,
            Path outputDir,
            String scenarioId)
            throws IOException {
        Files.writeString(
                dir.resolve("settings.gradle.kts"),
                "pluginManagement {\n"
                        + "    repositories {\n"
                        + "        exclusiveContent {\n"
                        + "            forRepository { maven { url = uri(\"" + pluginRepo.toUri() + "\") } }\n"
                        + "            filter {\n"
                        + "                includeGroup(\"io.github.izuloom.korda.release-verification\")\n"
                        + "                includeModule(\"io.github.izuloom.korda\", \"release-gradle-plugin\")\n"
                        + "            }\n"
                        + "        }\n"
                        + "        exclusiveContent {\n"
                        + "            forRepository { maven { url = uri(\"" + upstreamRepo.toUri() + "\") } }\n"
                        + "            filter {\n"
                        + "                includeModule(\"io.github.izuloom.korda\", \"release-verification\")\n"
                        + "                includeModule(\"io.github.izuloom.korda\", \"release-verification-junit\")\n"
                        + "            }\n"
                        + "        }\n"
                        + "        mavenCentral()\n"
                        + "    }\n"
                        + "}\n"
                        + "dependencyResolutionManagement {\n"
                        + "    repositories {\n"
                        + "        exclusiveContent {\n"
                        + "            forRepository { maven { url = uri(\"" + upstreamRepo.toUri() + "\") } }\n"
                        + "            filter {\n"
                        + "                includeModule(\"io.github.izuloom.korda\", \"release-verification\")\n"
                        + "                includeModule(\"io.github.izuloom.korda\", \"release-verification-junit\")\n"
                        + "            }\n"
                        + "        }\n"
                        + "        mavenCentral()\n"
                        + "    }\n"
                        + "}\n"
                        + "rootProject.name = \"sealed-r30-consumer\"\n",
                StandardCharsets.UTF_8);

        Files.writeString(
                dir.resolve("build.gradle.kts"),
                "plugins {\n"
                        + "    `java-library`\n"
                        + "    `maven-publish`\n"
                        + "    id(\"" + PLUGIN_ID + "\") version \"" + pluginVersion + "\"\n"
                        + "}\n"
                        + "group = \"example.sealed\"\n"
                        + "version = \"1.0.0\"\n"
                        + "publishing {\n"
                        + "    publications {\n"
                        + "        create<MavenPublication>(\"mavenJava\") {\n"
                        + "            from(components[\"java\"])\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n"
                        + "dependencies {\n"
                        + "    add(\"releaseTestImplementation\", \"io.github.izuloom.korda:release-verification-junit:" + junitVersion + "\")\n"
                        + "    add(\"releaseTestRuntimeOnly\", \"org.junit.jupiter:junit-jupiter-engine:6.1.3\")\n"
                        + "    add(\"releaseTestRuntimeOnly\", \"org.junit.platform:junit-platform-launcher:6.1.3\")\n"
                        + "}\n"
                        + "tasks.named<Test>(\"releaseScenarios\") {\n"
                        + "    systemProperty(\"junit.jupiter.extensions.store.close.autocloseable.enabled\", \"true\")\n"
                        + "    systemProperty(\"korda.release.plan\", \"" + escapeKt(planFile) + "\")\n"
                        + "    systemProperty(\"korda.release.identity\", \"" + escapeKt(idFile) + "\")\n"
                        + "    systemProperty(\"korda.release.output\", \"" + escapeKt(outputDir) + "\")\n"
                        + "}\n"
                        + "releaseVerification {\n"
                        + "    candidates.set(setOf(\"mavenJava\"))\n"
                        + "    requiredScenarios.set(setOf(\"" + scenarioId + "\"))\n"
                        + "    artifactsToVerify.put(\"mavenJava\", \"maven\")\n"
                        + "    retentionPolicy.set(\"standard\")\n"
                        + "    policyFile.set(file(\"" + escapeKt(policyFile) + "\"))\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        Path mainSrc = dir.resolve("src/main/java/example/Subject.java");
        Files.createDirectories(mainSrc.getParent());
        Files.writeString(
                mainSrc,
                "package example;\n"
                        + "public final class Subject {\n"
                        + "    public static String greet() { return \"sealed\"; }\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        Path relTest = dir.resolve("src/releaseTest/java/example/SampleReleaseTest.java");
        Files.createDirectories(relTest.getParent());
        Files.writeString(
                relTest,
                "package example;\n"
                        + "import io.github.izuloom.korda.release.ReleaseContext;\n"
                        + "import io.github.izuloom.korda.release.junit.ReleaseScenario;\n"
                        + "public class SampleReleaseTest {\n"
                        + "    @ReleaseScenario(id = \"" + scenarioId + "\", iterations = 4)\n"
                        + "    public void roundtrip(ReleaseContext ctx) {\n"
                        + "        ctx.verifyEach(op -> {\n"
                        + "            if (op.seed() != Long.parseLong(Long.toString(op.seed()))) {\n"
                        + "                throw new AssertionError(\"seed mismatch\");\n"
                        + "            }\n"
                        + "        });\n"
                        + "    }\n"
                        + "}\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Generates valid plan, identity, and policy JSON files for the {@code releaseScenarios} JUnit
     * worker.
     *
     * @param planFile execution plan output path
     * @param idFile execution identity output path
     * @param policyFile protected policy output path
     * @param scenarioId scenario identifier
     * @param methodDesc expected method descriptor in manifest
     * @throws Exception if policy or plan resolution fails
     */
    private static void writeScenarioLaunchFiles(
            Path planFile, Path idFile, Path policyFile, String scenarioId, String methodDesc)
            throws Exception {
        ScenarioKey key = new ScenarioKey(scenarioId, TARGET);
        Settings floor =
                new Settings(
                        Mode.COUNT,
                        Level.NORMAL,
                        OptionalLong.of(4L),
                        Optional.empty(),
                        1,
                        OptionalInt.empty(),
                        0,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(30),
                        0L,
                        Set.of());
        String settingsJson =
                "{\"mode\":\"COUNT\",\"level\":\"NORMAL\",\"iterations\":4,\"parallelism\":1,"
                        + "\"tolerancePpm\":0,\"opTimeout\":\"PT30S\",\"deadline\":\"PT30M\",\"seed\":0,\"resources\":[]}";
        String keyJson = "{\"id\":\"" + scenarioId + "\",\"target\":\"" + TARGET + "\"}";
        String policyPayload =
                "{\"required\":["
                        + keyJson
                        + "],\"floors\":[{\"key\":"
                        + keyJson
                        + ",\"value\":"
                        + settingsJson
                        + "}],\"requiredProducers\":[\"scenario\"],\"maxAge\":\"PT5M\",\"maxWorkers\":1}";
        Policy policy =
                new Policy(
                        sha256(policyPayload.getBytes(StandardCharsets.UTF_8)),
                        Set.of(key),
                        Map.of(key, floor),
                        Set.of("scenario"),
                        Duration.ofMinutes(5),
                        1);
        Settings defaults =
                new Settings(
                        Mode.COUNT,
                        Level.NORMAL,
                        OptionalLong.empty(),
                        Optional.empty(),
                        1,
                        OptionalInt.empty(),
                        0,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(30),
                        0L,
                        Set.of());
        ReleasePlan plan =
                ReleasePlan.resolve(
                        policy, defaults, Map.of(key, Map.of("iterations", "4")), Map.of(), Map.of());
        Identity identity =
                new Identity(
                        "rel-r30",
                        "b".repeat(40),
                        "v1.0.0",
                        "pipe-r30",
                        "job-r30",
                        1,
                        "c".repeat(64),
                        policy.digest(),
                        plan.planDigest());

        var r = plan.scenarios().get(0);
        StringBuilder origins = new StringBuilder("{");
        List<String> okeys = r.origins().keySet().stream().sorted().toList();
        for (int i = 0; i < okeys.size(); i++) {
            if (i > 0) {
                origins.append(',');
            }
            origins.append('"').append(okeys.get(i)).append("\":\"").append(r.origins().get(okeys.get(i))).append('"');
        }
        origins.append('}');

        String planJson =
                "{\"schemaVersion\":1,\"policy\":{\"digest\":\""
                        + policy.digest()
                        + "\","
                        + policyPayload.substring(1)
                        + ",\"plan\":{\"scenarios\":[{\"key\":"
                        + keyJson
                        + ",\"effective\":"
                        + settingsJson
                        + ",\"origins\":"
                        + origins
                        + "}],\"policyDigest\":\""
                        + plan.policyDigest()
                        + "\",\"planDigest\":\""
                        + plan.planDigest()
                        + "\"},\"target\":\""
                        + TARGET
                        + "\",\"manifest\":{\"methodsById\":{\""
                        + scenarioId
                        + "\":\""
                        + methodDesc
                        + "\"},\"requiredIds\":[\""
                        + scenarioId
                        + "\"]},\"environmentDigest\":\""
                        + "4".repeat(64)
                        + "\",\"toolVersion\":\"r30-integration-1.0\"}";

        String idJson =
                "{\"releaseId\":\""
                        + identity.releaseId()
                        + "\",\"commit\":\""
                        + identity.commit()
                        + "\",\"tag\":\""
                        + identity.tag()
                        + "\",\"pipeline\":\""
                        + identity.pipeline()
                        + "\",\"job\":\""
                        + identity.job()
                        + "\",\"attempt\":"
                        + identity.attempt()
                        + ",\"candidateDigest\":\""
                        + identity.candidateDigest()
                        + "\",\"policyDigest\":\""
                        + identity.policyDigest()
                        + "\",\"planDigest\":\""
                        + identity.planDigest()
                        + "\"}";

        Files.writeString(policyFile, policyPayload, StandardCharsets.UTF_8);
        Files.writeString(planFile, planJson, StandardCharsets.UTF_8);
        Files.writeString(idFile, idJson, StandardCharsets.UTF_8);
    }

    /**
     * Copies a Maven repository tree while omitting the plugin marker POM to verify negative R30
     * resolution blocking.
     *
     * @param sourceRepo sealed candidate repository
     * @param destRepo destination directory for copy without marker
     * @return destination directory path
     * @throws IOException if copying fails
     */
    private static Path copyWithoutMarker(Path sourceRepo, Path destRepo) throws IOException {
        Files.createDirectories(destRepo);
        try (var stream = Files.walk(sourceRepo)) {
            for (Path src : stream.toList()) {
                Path rel = sourceRepo.relativize(src);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.contains("release-verification.gradle.plugin")) {
                    continue;
                }
                Path dst = destRepo.resolve(rel);
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return destRepo;
    }

    /**
     * Runs an isolated Gradle invocation via {@code gradle-wrapper.jar} using the specified JDK.
     *
     * @param projectDir Gradle project root
     * @param wrapperJar path to {@code gradle-wrapper.jar}
     * @param gradleUserHome cached Gradle user home
     * @param javaHome target JVM installation
     * @param gradleArgs Gradle CLI arguments
     * @return exit code and combined stdout/stderr output
     * @throws Exception if launching the process fails
     */
    private static ProcessOutcome runGradle(
            Path projectDir,
            Path wrapperJar,
            Path gradleUserHome,
            Path javaHome,
            List<String> gradleArgs)
            throws Exception {
        String javaExe =
                javaHome.resolve(isWindows() ? "bin/java.exe" : "bin/java").toAbsolutePath().toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Xmx512m");
        cmd.add("-Dorg.gradle.appname=gradlew");
        cmd.add("-cp");
        cmd.add(wrapperJar.toAbsolutePath().toString());
        cmd.add("org.gradle.wrapper.GradleWrapperMain");
        cmd.add("-p");
        cmd.add(projectDir.toAbsolutePath().toString());
        cmd.add("-Dorg.gradle.jvmargs=-Xmx768m -XX:MaxMetaspaceSize=384m -XX:ActiveProcessorCount=2");
        cmd.add("-Dorg.gradle.welcome=never");
        cmd.addAll(gradleArgs);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("JAVA_HOME", javaHome.toAbsolutePath().toString());
        env.put("GRADLE_USER_HOME", gradleUserHome.toAbsolutePath().toString());
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        return new ProcessOutcome(code, output);
    }

    /**
     * Builds a passing artifact-only {@link Evidence} record.
     *
     * @param id job identity
     * @param key artifact scenario key
     * @param now evaluation timestamp
     * @return passing evidence record
     * @throws Exception if hashing fails
     */
    private static Evidence artifactPassEvidence(Identity id, ScenarioKey key, Instant now)
            throws Exception {
        return new Evidence(
                id,
                key,
                "maven",
                "verifier-1.0",
                now.minusSeconds(10),
                now.minusSeconds(1),
                0,
                Verdict.PASS,
                new Counts(1, 1, 1, 0, 0, 0, 0, 0, 1_000_000L, List.of()),
                sha256((key.id() + ":" + id.job()).getBytes(StandardCharsets.UTF_8)),
                "1".repeat(64),
                "2".repeat(64),
                List.of());
    }

    /**
     * Serializes the canonical five-field policy JSON for ONCE artifact obligations.
     *
     * @param keys sorted scenario keys
     * @return canonical policy payload JSON
     */
    private static String buildOncePolicyPayload(List<ScenarioKey> keys) {
        String settings =
                "{\"mode\":\"ONCE\",\"level\":\"NORMAL\",\"iterations\":1,\"parallelism\":1,"
                        + "\"tolerancePpm\":0,\"opTimeout\":\"PT30S\",\"deadline\":\"PT5M\",\"seed\":0,\"resources\":[]}";
        StringBuilder req = new StringBuilder("[");
        StringBuilder fl = new StringBuilder("[");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                req.append(',');
                fl.append(',');
            }
            String k = "{\"id\":\"" + keys.get(i).id() + "\",\"target\":\"" + keys.get(i).target() + "\"}";
            req.append(k);
            fl.append("{\"key\":").append(k).append(",\"value\":").append(settings).append('}');
        }
        req.append(']');
        fl.append(']');
        return "{\"required\":"
                + req
                + ",\"floors\":"
                + fl
                + ",\"requiredProducers\":[\"maven\"],\"maxAge\":\"PT5M\",\"maxWorkers\":1}";
    }

    /**
     * Reads a mandatory system property supplied by the verified Gradle host runner.
     *
     * @param name property name
     * @return non-blank property value
     */
    private static String requireProp(String name) {
        String val = System.getProperty(name);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + name);
        }
        return val;
    }

    /**
     * Escapes a path for embedding inside a Kotlin DSL double-quoted string literal.
     *
     * @param path filesystem path
     * @return escaped absolute path string
     */
    private static String escapeKt(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Returns whether the current host OS is Windows.
     *
     * @return {@code true} on Windows hosts
     */
    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /**
     * Computes lowercase SHA-256 hex for raw bytes.
     *
     * @param bytes raw input bytes
     * @return lowercase 64-character hex digest
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Recursively deletes a temporary scratch directory.
     *
     * @param root directory to remove
     * @throws IOException if deletion fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * Captures the exit code and combined output of a subprocess execution.
     *
     * @param exitCode process exit code
     * @param output combined standard output and error text
     */
    private record ProcessOutcome(int exitCode, String output) {}
}
