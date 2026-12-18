package consumer;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Sealed R18 verification driver for {@code release-gradle-plugin}: exercises the sealed plugin
 * resolved strictly by marker ID (no {@code withPluginClasspath()}) on both Gradle JDK 21 and
 * Gradle JDK 27 hosts, confirms missing-marker resolution failure, and drives a real GraalVM Native
 * Image consumer of {@code release-verification} and {@code release-verification-junit} compiled
 * from the Gradle-resolved classpath and executed without an ambient JDK for both a positive PASS
 * scenario and a deliberately blocked failing native assertion.
 */
public final class ReleaseGradlePluginNativeHost {

    private static final String PLUGIN_ID = "io.github.izuloom.korda.release-verification";

    /** Prevents instantiation of this native host verification driver. */
    private ReleaseGradlePluginNativeHost() {}

    /**
     * Runs the Gradle JDK 21 host check, Gradle JDK 27 host check, missing-marker negative check,
     * and real GraalVM Native Image positive and blocked scenario executions without an ambient JDK.
     *
     * @param args unused command-line arguments
     * @throws Exception if any Gradle host or GraalVM Native Image assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path candidateRepo = Path.of(requireProp("korda.candidate.repo"));
        String candVersion = requireProp("korda.candidate.version");
        Path upstreamRepo = Path.of(requireProp("korda.upstream.repo"));
        String junitVersion = requireProp("korda.junit.version");
        Path wrapperJar = Path.of(requireProp("korda.wrapper.jar"));
        Path gradleUserHome = Path.of(requireProp("korda.gradle.user.home"));
        Path laneDir = Path.of(requireProp("korda.lane.dir"));
        Path jdk21 = Path.of(requireProp("korda.jdk.21"));
        Path jdk27 = Path.of(requireProp("korda.jdk.27"));
        Path graalHome = Path.of(requireProp("korda.graalvm.home"));

        Path workDir = Files.createTempDirectory(laneDir, "rgp-r18-").toRealPath();
        try {
            // 1. Gradle host on JDK 21 resolving sealed plugin by marker ID.
            Path jdk21Proj = Files.createDirectories(workDir.resolve("gradle-jdk21"));
            Path policyFile = workDir.resolve("policy.json");
            Files.writeString(
                    policyFile,
                    "{\"required\":[{\"id\":\"artifact.mavenJava\",\"target\":\"linux-x64\"}],"
                            + "\"requiredProducers\":[\"maven\"]}",
                    StandardCharsets.UTF_8);
            writeHostProject(jdk21Proj, candidateRepo, candVersion, upstreamRepo, junitVersion, policyFile);
            ProcessOutcome run21 =
                    runGradle(
                            jdk21Proj,
                            wrapperJar,
                            gradleUserHome,
                            jdk21,
                            List.of(
                                    "--no-daemon",
                                    "--no-build-cache",
                                    "--no-configuration-cache",
                                    "--max-workers=2",
                                    "--console=plain",
                                    "-Pkorda.release.runId=r18-jdk21",
                                    "releaseGate"));
            if (run21.exitCode != 0) {
                throw new IllegalStateException(
                        "R18 Gradle JDK 21 host failed (exit=" + run21.exitCode + "):\n" + run21.output);
            }
            assertGatePass(jdk21Proj.resolve("build/release/r18-jdk21/reports/release-gate-decision.json"));

            // 2. Gradle host on JDK 27 resolving sealed plugin by marker ID + exporting consumer classpaths.
            Path jdk27Proj = Files.createDirectories(workDir.resolve("gradle-jdk27"));
            writeHostProject(jdk27Proj, candidateRepo, candVersion, upstreamRepo, junitVersion, policyFile);
            ProcessOutcome run27 =
                    runGradle(
                            jdk27Proj,
                            wrapperJar,
                            gradleUserHome,
                            jdk27,
                            List.of(
                                    "--no-daemon",
                                    "--no-build-cache",
                                    "--no-configuration-cache",
                                    "--max-workers=2",
                                    "--console=plain",
                                    "-Pkorda.release.runId=r18-jdk27",
                                    "releaseGate",
                                    "exportNativeConsumerClasspaths"));
            if (run27.exitCode != 0) {
                throw new IllegalStateException(
                        "R18 Gradle JDK 27 host failed (exit=" + run27.exitCode + "):\n" + run27.output);
            }
            assertGatePass(jdk27Proj.resolve("build/release/r18-jdk27/reports/release-gate-decision.json"));

            String compileCp =
                    Files.readString(jdk27Proj.resolve("build/native-compile.cp"), StandardCharsets.UTF_8).trim();
            String runtimeCp =
                    Files.readString(jdk27Proj.resolve("build/native-runtime.cp"), StandardCharsets.UTF_8).trim();
            if (compileCp.isEmpty() || runtimeCp.isEmpty()) {
                throw new IllegalStateException("Gradle failed to resolve native consumer classpaths");
            }

            // 3. Negative missing-marker check on JDK 27.
            Path noMarkerRepo = copyWithoutMarker(candidateRepo, workDir.resolve("no-marker-repo"));
            Path negProj = Files.createDirectories(workDir.resolve("gradle-missing-marker"));
            writeHostProject(negProj, noMarkerRepo, candVersion, upstreamRepo, junitVersion, policyFile);
            ProcessOutcome missing =
                    runGradle(
                            negProj,
                            wrapperJar,
                            gradleUserHome,
                            jdk27,
                            List.of(
                                    "--no-daemon",
                                    "--no-build-cache",
                                    "--no-configuration-cache",
                                    "--max-workers=2",
                                    "--console=plain",
                                    "-Pkorda.release.runId=r18-missing",
                                    "releaseGate"));
            if (missing.exitCode == 0 || !missing.output.contains(PLUGIN_ID)) {
                throw new IllegalStateException(
                        "Expected missing marker POM to fail plugin resolution, exit="
                                + missing.exitCode
                                + "\n"
                                + missing.output);
            }

            // 4. Real GraalVM Native Image consumer (positive PASS + deliberately blocked assertion, no ambient JDK).
            verifyNativeImageConsumer(workDir.resolve("native-app"), graalHome, compileCp, runtimeCp);
        } finally {
            deleteRecursively(workDir);
        }
    }

    /**
     * Compiles a standalone JUnit 6 + {@code release-verification-junit} consumer into a GraalVM
     * Native Image binary using the Gradle-resolved classpaths and executes it without an ambient
     * JDK in both {@code pass} (PASS) and {@code blocked} (deliberate assertion failure) modes.
     *
     * @param appDir scratch directory for native compilation and execution
     * @param graalHome GraalVM JDK installation directory
     * @param compileCp Gradle-resolved compile classpath
     * @param runtimeCp Gradle-resolved runtime classpath
     * @throws Exception if compilation or positive/blocked execution assertions fail
     */
    private static void verifyNativeImageConsumer(
            Path appDir, Path graalHome, String compileCp, String runtimeCp) throws Exception {
        Path srcDir = Files.createDirectories(appDir.resolve("src/r18"));
        Path classesDir = Files.createDirectories(appDir.resolve("classes"));
        Path metaDir = Files.createDirectories(classesDir.resolve("META-INF/native-image/r18-consumer"));

        Path sourceFile = srcDir.resolve("NativeDrivenConsumer.java");
        Files.writeString(sourceFile, nativeConsumerSource(), StandardCharsets.UTF_8);

        Files.writeString(
                metaDir.resolve("reachability-metadata.json"),
                "{\n"
                        + "  \"reflection\": [\n"
                        + "    {\n"
                        + "      \"type\": \"r18.NativeDrivenConsumer$NativeSuite\",\n"
                        + "      \"allPublicConstructors\": true,\n"
                        + "      \"methods\": [\n"
                        + "        {\"name\": \"passingScenario\", \"parameterTypes\": [\"io.github.izuloom.korda.release.ReleaseContext\"]},\n"
                        + "        {\"name\": \"blockedScenario\", \"parameterTypes\": [\"io.github.izuloom.korda.release.ReleaseContext\"]}\n"
                        + "      ]\n"
                        + "    }\n"
                        + "  ]\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        String javacExe = graalHome.resolve(isWindows() ? "bin/javac.exe" : "bin/javac").toAbsolutePath().toString();
        ProcessOutcome javacRes =
                runProcess(
                        appDir,
                        List.of(
                                javacExe,
                                "--release",
                                "21",
                                "-encoding",
                                "UTF-8",
                                "-Xlint:all",
                                "-Werror",
                                "-cp",
                                compileCp,
                                "-d",
                                classesDir.toAbsolutePath().toString(),
                                sourceFile.toAbsolutePath().toString()),
                        null);
        if (javacRes.exitCode != 0) {
            throw new IllegalStateException("javac failed for R18 native consumer:\n" + javacRes.output);
        }

        String nativeImageExe =
                graalHome
                        .resolve(isWindows() ? "bin/native-image.cmd" : "bin/native-image")
                        .toAbsolutePath()
                        .toString();
        Path binary = appDir.resolve(isWindows() ? "r18-native.exe" : "r18-native");
        String imageCp = classesDir.toAbsolutePath() + File.pathSeparator + runtimeCp;
        ProcessOutcome buildRes =
                runProcess(
                        appDir,
                        List.of(
                                nativeImageExe,
                                "--no-fallback",
                                "--exact-reachability-metadata",
                                "-O1",
                                "-march=compatibility",
                                "-J-Xmx2g",
                                "-H:NumberOfThreads=2",
                                "-cp",
                                imageCp,
                                "-o",
                                binary.toAbsolutePath().toString(),
                                "r18.NativeDrivenConsumer"),
                        null);
        if (buildRes.exitCode != 0 || !Files.isRegularFile(binary)) {
            throw new IllegalStateException(
                    "native-image build failed for R18 consumer (exit=" + buildRes.exitCode + "):\n" + buildRes.output);
        }

        // Execute positive PASS mode without ambient JDK.
        Path runDir = Files.createDirectories(appDir.resolve("run-isolated"));
        ProcessOutcome passRes =
                runWithoutAmbientJdk(runDir, List.of(binary.toAbsolutePath().toString(), "pass"));
        if (passRes.exitCode != 0 || !passRes.output.contains("R18_NATIVE_PASS=TRUE")) {
            throw new IllegalStateException(
                    "Expected positive R18 native binary to PASS without ambient JDK (exit="
                            + passRes.exitCode
                            + "):\n"
                            + passRes.output);
        }

        // Execute deliberately blocked failing assertion mode without ambient JDK.
        ProcessOutcome blockedRes =
                runWithoutAmbientJdk(runDir, List.of(binary.toAbsolutePath().toString(), "blocked"));
        if (blockedRes.exitCode == 0 || !blockedRes.output.contains("R18_NATIVE_BLOCKED=TRUE")) {
            throw new IllegalStateException(
                    "Expected deliberately blocked R18 native binary to fail with persisted FAIL verdict (exit="
                            + blockedRes.exitCode
                            + "):\n"
                            + blockedRes.output);
        }
    }

    /**
     * Writes an isolated Gradle project applying the sealed plugin by marker ID and defining a task
     * to export the resolved compile and runtime classpaths for {@code release-verification-junit}.
     *
     * @param dir consumer project root
     * @param pluginRepo sealed plugin candidate repository
     * @param pluginVersion candidate version
     * @param upstreamRepo verified local upstream repository
     * @param junitVersion verified {@code release-verification-junit} version
     * @param policyFile protected policy file
     * @throws IOException if writing project files fails
     */
    private static void writeHostProject(
            Path dir,
            Path pluginRepo,
            String pluginVersion,
            Path upstreamRepo,
            String junitVersion,
            Path policyFile)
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
                        + "rootProject.name = \"r18-host\"\n",
                StandardCharsets.UTF_8);

        Files.writeString(
                dir.resolve("build.gradle.kts"),
                "plugins {\n"
                        + "    `java-library`\n"
                        + "    `maven-publish`\n"
                        + "    id(\"" + PLUGIN_ID + "\") version \"" + pluginVersion + "\"\n"
                        + "}\n"
                        + "group = \"example.r18\"\n"
                        + "version = \"1.0.0\"\n"
                        + "publishing {\n"
                        + "    publications {\n"
                        + "        create<MavenPublication>(\"mavenJava\") {\n"
                        + "            from(components[\"java\"])\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n"
                        + "val nativeConsumer by configurations.creating\n"
                        + "dependencies {\n"
                        + "    add(\"releaseTestImplementation\", \"io.github.izuloom.korda:release-verification-junit:" + junitVersion + "\")\n"
                        + "    add(\"releaseTestRuntimeOnly\", \"org.junit.jupiter:junit-jupiter-engine:6.1.3\")\n"
                        + "    add(\"releaseTestRuntimeOnly\", \"org.junit.platform:junit-platform-launcher:6.1.3\")\n"
                        + "}\n"
                        + "tasks.register(\"exportNativeConsumerClasspaths\") {\n"
                        + "    doLast {\n"
                        + "        val outDir = layout.buildDirectory.get().asFile\n"
                        + "        outDir.mkdirs()\n"
                        + "        val compileCp = configurations.named(\"releaseTestCompileClasspath\").get().asPath\n"
                        + "        val runtimeCp = configurations.named(\"releaseTestRuntimeClasspath\").get().asPath\n"
                        + "        outDir.resolve(\"native-compile.cp\").writeText(compileCp)\n"
                        + "        outDir.resolve(\"native-runtime.cp\").writeText(runtimeCp)\n"
                        + "    }\n"
                        + "}\n"
                        + "releaseVerification {\n"
                        + "    candidates.set(setOf(\"mavenJava\"))\n"
                        + "    artifactsToVerify.put(\"mavenJava\", \"maven\")\n"
                        + "    retentionPolicy.set(\"standard\")\n"
                        + "    policyFile.set(file(\"" + escapeKt(policyFile) + "\"))\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        Path mainSrc = dir.resolve("src/main/java/example/HostSubject.java");
        Files.createDirectories(mainSrc.getParent());
        Files.writeString(
                mainSrc,
                "package example;\n"
                        + "public final class HostSubject {\n"
                        + "    public static int value() { return 42; }\n"
                        + "}\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Verifies that the generated {@code release-gate-decision.json} file exists and records a PASS
     * verdict.
     *
     * @param decisionFile path to the gate decision file
     * @throws IOException if reading the file fails
     */
    private static void assertGatePass(Path decisionFile) throws IOException {
        if (!Files.isRegularFile(decisionFile)) {
            throw new IllegalStateException("Missing release gate decision JSON: " + decisionFile);
        }
        String text = Files.readString(decisionFile, StandardCharsets.UTF_8);
        if (!text.contains("\"verdict\":\"PASS\"")) {
            throw new IllegalStateException("Expected PASS decision JSON, saw: " + text);
        }
    }

    /**
     * Returns the standalone Java source for the GraalVM Native Image consumer exercising both a
     * passing {@code @ReleaseScenario} and a deliberately blocked failing assertion through JUnit 6
     * and {@code ReleaseExtension}.
     *
     * @return Java source code string
     */
    private static String nativeConsumerSource() {
        return """
                package r18;

                import io.github.izuloom.korda.release.CandidateSet;
                import io.github.izuloom.korda.release.FileEntry;
                import io.github.izuloom.korda.release.Identity;
                import io.github.izuloom.korda.release.Level;
                import io.github.izuloom.korda.release.Mode;
                import io.github.izuloom.korda.release.Policy;
                import io.github.izuloom.korda.release.ReleaseContext;
                import io.github.izuloom.korda.release.ReleasePlan;
                import io.github.izuloom.korda.release.ScenarioKey;
                import io.github.izuloom.korda.release.Settings;
                import io.github.izuloom.korda.release.junit.ReleaseScenario;
                import io.github.izuloom.korda.release.junit.ScenarioDiscovery;
                import io.github.izuloom.korda.release.junit.ScenarioManifest;
                import java.io.IOException;
                import java.nio.charset.StandardCharsets;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.security.MessageDigest;
                import java.time.Duration;
                import java.util.ArrayList;
                import java.util.HexFormat;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import java.util.OptionalInt;
                import java.util.OptionalLong;
                import java.util.Set;
                import java.util.concurrent.atomic.AtomicInteger;
                import org.junit.platform.engine.TestExecutionResult;
                import org.junit.platform.engine.discovery.DiscoverySelectors;
                import org.junit.platform.launcher.Launcher;
                import org.junit.platform.launcher.LauncherDiscoveryRequest;
                import org.junit.platform.launcher.TagFilter;
                import org.junit.platform.launcher.TestExecutionListener;
                import org.junit.platform.launcher.TestIdentifier;
                import org.junit.platform.launcher.TestPlan;
                import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
                import org.junit.platform.launcher.core.LauncherFactory;

                public final class NativeDrivenConsumer {
                    private static final String TARGET = "linux-x64";

                    private NativeDrivenConsumer() {}

                    public static void main(String[] args) throws Exception {
                        if (args.length != 1 || (!"pass".equals(args[0]) && !"blocked".equals(args[0]))) {
                            throw new IllegalArgumentException("Expected mode 'pass' or 'blocked'");
                        }
                        if (!"runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
                            throw new IllegalStateException("Must execute inside GraalVM Native Image runtime");
                        }
                        boolean expectPass = "pass".equals(args[0]);
                        String scenarioId = expectPass ? "r18.pass" : "r18.blocked";
                        String methodName = expectPass ? "passingScenario" : "blockedScenario";

                        Path root = Files.createTempDirectory("korda-r18-native-").toRealPath();
                        try {
                            Path payloadRoot = Files.createDirectories(root.resolve("payload"));
                            Path sample = payloadRoot.resolve("x/a/1/a-1.jar");
                            Files.createDirectories(sample.getParent());
                            byte[] bytes = "r18".getBytes(StandardCharsets.UTF_8);
                            Files.write(sample, bytes);
                            CandidateSet cand = CandidateSet.manifest(
                                    "rel-r18",
                                    "d".repeat(40),
                                    payloadRoot,
                                    List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", bytes.length, sha256(bytes))));

                            Path worker = Files.createDirectories(root.resolve("worker"));
                            Path outDir = Files.createDirectories(worker.resolve("out"));
                            Files.createDirectories(outDir.resolve("runner"));
                            Files.createDirectories(worker.resolve("fixtures"));
                            Path planFile = worker.resolve("plan.json");
                            Path idFile = worker.resolve("identity.json");

                            Launcher launcher = LauncherFactory.create();
                            LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                                    .selectors(DiscoverySelectors.selectMethod(
                                            NativeSuite.class, methodName, ReleaseContext.class.getName()))
                                    .filters(TagFilter.includeTags("release"))
                                    .configurationParameter("junit.jupiter.extensions.store.close.autocloseable.enabled", "true")
                                    .configurationParameter("korda.release.plan", planFile.toAbsolutePath().toString())
                                    .configurationParameter("korda.release.identity", idFile.toAbsolutePath().toString())
                                    .configurationParameter("korda.release.output", outDir.toAbsolutePath().toString())
                                    .build();

                            TestPlan testPlan = launcher.discover(req);
                            ScenarioManifest manifest = ScenarioDiscovery.inspect(testPlan, Set.of(scenarioId));

                            ScenarioKey key = new ScenarioKey(scenarioId, TARGET);
                            Settings floor = new Settings(
                                    Mode.COUNT, Level.NORMAL, OptionalLong.of(4L), Optional.empty(), 1,
                                    OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
                            String sJson = "{\\"mode\\":\\"COUNT\\",\\"level\\":\\"NORMAL\\",\\"iterations\\":4,\\"parallelism\\":1,"
                                    + "\\"tolerancePpm\\":0,\\"opTimeout\\":\\"PT30S\\",\\"deadline\\":\\"PT30M\\",\\"seed\\":0,\\"resources\\":[]}";
                            String kJson = "{\\"id\\":\\"" + scenarioId + "\\",\\"target\\":\\"" + TARGET + "\\"}";
                            String policyPayload = "{\\"required\\":[" + kJson + "],\\"floors\\":[{\\"key\\":" + kJson
                                    + ",\\"value\\":" + sJson + "}],\\"requiredProducers\\":[\\"scenario\\"],\\"maxAge\\":\\"PT5M\\",\\"maxWorkers\\":1}";
                            Policy policy = new Policy(
                                    sha256(policyPayload.getBytes(StandardCharsets.UTF_8)),
                                    Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(5), 1);
                            Settings defaults = new Settings(
                                    Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1,
                                    OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
                            ReleasePlan plan = ReleasePlan.resolve(
                                    policy, defaults, Map.of(key, Map.of("iterations", "4")), Map.of(), Map.of());
                            Identity identity = new Identity(
                                    cand.releaseId(), cand.commit(), "v1", "p1", "j1", 1,
                                    cand.digest(), policy.digest(), plan.planDigest());

                            var resolved = plan.scenarios().get(0);
                            StringBuilder origins = new StringBuilder("{");
                            List<String> okeys = resolved.origins().keySet().stream().sorted().toList();
                            for (int i = 0; i < okeys.size(); i++) {
                                if (i > 0) origins.append(',');
                                origins.append('"').append(okeys.get(i)).append("\\":\\"")
                                        .append(resolved.origins().get(okeys.get(i))).append('"');
                            }
                            origins.append('}');
                            String planJson = "{\\"schemaVersion\\":1,\\"policy\\":{\\"digest\\":\\"" + policy.digest() + "\\","
                                    + policyPayload.substring(1)
                                    + ",\\"plan\\":{\\"scenarios\\":[{\\"key\\":" + kJson + ",\\"effective\\":" + sJson
                                    + ",\\"origins\\":" + origins + "}],\\"policyDigest\\":\\"" + plan.policyDigest()
                                    + "\\",\\"planDigest\\":\\"" + plan.planDigest() + "\\"},\\"target\\":\\"" + TARGET
                                    + "\\",\\"manifest\\":{\\"methodsById\\":{\\"" + scenarioId + "\\":\\""
                                    + manifest.methodsById().get(scenarioId) + "\\"},\\"requiredIds\\":[\\"" + scenarioId
                                    + "\\"]},\\"environmentDigest\\":\\"" + "5".repeat(64)
                                    + "\\",\\"toolVersion\\":\\"r18-native-1.0\\"}";
                            String idJson = "{\\"releaseId\\":\\"" + identity.releaseId()
                                    + "\\",\\"commit\\":\\"" + identity.commit()
                                    + "\\",\\"tag\\":\\"" + identity.tag()
                                    + "\\",\\"pipeline\\":\\"" + identity.pipeline()
                                    + "\\",\\"job\\":\\"" + identity.job()
                                    + "\\",\\"attempt\\":" + identity.attempt()
                                    + ",\\"candidateDigest\\":\\"" + identity.candidateDigest()
                                    + "\\",\\"policyDigest\\":\\"" + identity.policyDigest()
                                    + "\\",\\"planDigest\\":\\"" + identity.planDigest() + "\\"}";
                            Files.writeString(planFile, planJson, StandardCharsets.UTF_8);
                            Files.writeString(idFile, idJson, StandardCharsets.UTF_8);

                            List<String> uids = new ArrayList<>();
                            AtomicInteger failed = new AtomicInteger();
                            launcher.execute(testPlan, new TestExecutionListener() {
                                @Override
                                public void executionStarted(TestIdentifier id) {
                                    if (id.isTest()) uids.add(id.getUniqueId());
                                }
                                @Override
                                public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                                    if (id.isTest() && result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
                                        failed.incrementAndGet();
                                    }
                                }
                            });

                            if (uids.size() != 1) {
                                throw new IllegalStateException("Expected 1 executed leaf, saw " + uids.size());
                            }
                            Path ev = outDir.resolve(sha256(uids.get(0).getBytes(StandardCharsets.UTF_8)) + ".json");
                            String text = Files.readString(ev, StandardCharsets.UTF_8);
                            if (expectPass) {
                                if (failed.get() != 0 || !text.contains("\\"verdict\\":\\"PASS\\"")) {
                                    throw new IllegalStateException("Expected PASS native evidence, saw: " + text);
                                }
                                System.out.println("R18_NATIVE_PASS=TRUE");
                            } else {
                                if (failed.get() != 1 || !text.contains("\\"verdict\\":\\"FAIL\\"")) {
                                    throw new IllegalStateException("Expected FAIL native evidence, saw: " + text);
                                }
                                System.out.println("R18_NATIVE_BLOCKED=TRUE");
                                System.exit(2);
                            }
                        } finally {
                            deleteRecursively(root);
                        }
                    }

                    public static final class NativeSuite {
                        public NativeSuite() {}

                        @ReleaseScenario(id = "r18.pass", iterations = 4)
                        public void passingScenario(ReleaseContext ctx) {
                            ctx.verifyEach(op -> {
                                if (op.seed() != Long.parseLong(Long.toString(op.seed()))) {
                                    throw new AssertionError("seed mismatch");
                                }
                            });
                        }

                        @ReleaseScenario(id = "r18.blocked", iterations = 4)
                        public void blockedScenario(ReleaseContext ctx) {
                            ctx.verifyEach(op -> {
                                throw new AssertionError("deliberately blocked native assertion");
                            });
                        }
                    }

                    private static String sha256(byte[] data) throws Exception {
                        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
                    }

                    private static void deleteRecursively(Path root) throws IOException {
                        if (!Files.exists(root)) return;
                        try (var stream = Files.walk(root)) {
                            for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
                                Files.deleteIfExists(p);
                            }
                        }
                    }
                }
                """;
    }

    /**
     * Copies a Maven repository tree omitting the plugin marker POM to verify negative R18
     * resolution failure.
     *
     * @param sourceRepo sealed candidate repository
     * @param destRepo destination directory without marker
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
     * Runs an isolated Gradle invocation via {@code gradle-wrapper.jar} on the target JDK.
     *
     * @param projectDir Gradle project root
     * @param wrapperJar path to {@code gradle-wrapper.jar}
     * @param gradleUserHome cached Gradle user home
     * @param javaHome target JVM installation
     * @param gradleArgs Gradle CLI arguments
     * @return exit code and combined output
     * @throws Exception if execution fails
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

        return runProcess(
                projectDir,
                cmd,
                Map.of(
                        "JAVA_HOME", javaHome.toAbsolutePath().toString(),
                        "GRADLE_USER_HOME", gradleUserHome.toAbsolutePath().toString()));
    }

    /**
     * Executes a native binary in an environment stripped of ambient JDK variables.
     *
     * @param workDir process working directory
     * @param command command and arguments
     * @return exit code and combined output
     * @throws Exception if launching fails
     */
    private static ProcessOutcome runWithoutAmbientJdk(Path workDir, List<String> command)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.remove("JAVA_HOME");
        env.remove("JDK_HOME");
        env.remove("GRAALVM_HOME");
        if (!isWindows()) {
            env.put("PATH", "/usr/bin:/bin");
        }
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        return new ProcessOutcome(code, output);
    }

    /**
     * Executes a subprocess with optional environment overrides and captures combined output.
     *
     * @param workDir process working directory
     * @param command command and arguments
     * @param envOverrides optional environment overrides
     * @return exit code and combined output
     * @throws Exception if launching fails
     */
    private static ProcessOutcome runProcess(
            Path workDir, List<String> command, Map<String, String> envOverrides) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        if (envOverrides != null) {
            pb.environment().putAll(envOverrides);
        }
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        return new ProcessOutcome(code, output);
    }

    /**
     * Reads a required system property supplied by the verified Gradle host runner.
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
     * Escapes a filesystem path for embedding in a Kotlin DSL string literal.
     *
     * @param path filesystem path
     * @return escaped absolute path string
     */
    private static String escapeKt(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Returns whether the current operating system is Windows.
     *
     * @return {@code true} on Windows
     */
    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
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
     * Captures subprocess exit status and combined output.
     *
     * @param exitCode subprocess exit code
     * @param output combined standard output and error text
     */
    private record ProcessOutcome(int exitCode, String output) {}
}
