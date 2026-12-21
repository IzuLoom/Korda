package lab.packagecheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import lab.stage.PublicationStageVerifier;
import lab.stage.StageManifest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Full SR-PACKAGE / SR-G01 qualification reader suite executed by {@code :signalr-lab:packageTest -PsrRun=<run.json>}.
 * Audits the sealed stage candidate, executes cold and strictly offline independent Maven 3.10.2,
 * Gradle 9.8.1, and external Kotlin 2.5.0 / JVM 27 consumers against the sealed repository via a run-private
 * loopback Central mirror, executes all eight disposable tamper/descriptor mutation controls, records
 * {@code package-evidence.json}, and emits a fail-closed schema-1 {@code receipt.json} strictly when all
 * five mandatory tests pass with zero failures.
 */
@Tag("packageTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class PackageQualificationTest {
    /** Exact number of ordered qualification tests required to pass before writing a PASS receipt. */
    private static final int EXPECTED_TESTS = 5;
    /** Passed test counter updated by {@link #OUTCOME_WATCHER}. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    /** Failure latch preventing PASS receipt emission on any failed or aborted test. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();
    /** Structured evidence written to {@code package-evidence.json} in {@code @AfterAll}. */
    private static final Map<String, Object> EVIDENCE = new LinkedHashMap<>();
    /** Lowercase hexadecimal encoder for recalculating disposable sidecars. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Clean Korda repository root. */
    private static Path kordaRoot;
    /** Path to the untouched sealed {@code run.json}. */
    private static Path manifestPath;
    /** Exclusive run root containing {@code repo/} and {@code results/}. */
    private static Path runDir;
    /** Private writable attempt directory under {@code results/packageTest/<attemptId>/}. */
    private static Path attemptDir;
    /** Verified immutable run manifest. */
    private static RunManifest manifest;
    /** Expected sealed {@code signalr} JAR SHA-256 from {@code run.json}. */
    private static String expectedCoreSha256;
    /** Expected sealed {@code signalr-spring} JAR SHA-256 from {@code run.json}. */
    private static String expectedSpringSha256;
    /** Run-private loopback Central mirror denying {@code io.github.izuloom.korda}. */
    private static PackageCentralMirror mirror;
    /** Lazily provisioned verified Apache Maven 3.10.2 installation under {@code attemptDir/tools/}. */
    private static ConsumerTooling.MavenInstall maven;
    /** Lazily provisioned verified Kotlin 2.5.0 compiler/stdlib JARs under {@code attemptDir/tools/}. */
    private static ConsumerTooling.KotlinInstall kotlin;
    /** Populated Gradle user home from Order 3 whose {@code wrapper/dists} speeds up Order 5 tamper checks. */
    private static Path populatedGradleHome;

    /** JUnit watcher enforcing fail-closed PASS receipt accounting. */
    @RegisterExtension
    static final TestWatcher OUTCOME_WATCHER = new TestWatcher() {
        /**
         * Records a passing qualification test.
         *
         * @param context JUnit extension context
         */
        @Override
        public void testSuccessful(ExtensionContext context) {
            PASSED_COUNT.incrementAndGet();
        }

        /**
         * Latches failure so no PASS receipt can be written.
         *
         * @param context JUnit extension context
         * @param cause failure throwable
         */
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }

        /**
         * Latches failure on an aborted test so no PASS receipt can be written.
         *
         * @param context JUnit extension context
         * @param cause abort throwable
         */
        @Override
        public void testAborted(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }
    };

    /** Creates the tagged SR-PACKAGE qualification reader suite. */
    public PackageQualificationTest() {}

    /**
     * Validates the sealed manifest, initializes the attempt directory and loopback Central mirror,
     * and records baseline candidate provenance before test execution begins.
     *
     * @throws Exception if manifest verification or mirror startup fails
     */
    @BeforeAll
    static void setUpPackageQualification() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        EVIDENCE.clear();

        kordaRoot = ConsumerLayoutSelfCheckTest.locateKordaRoot();
        String srRun = System.getProperty("sr.run");
        if (srRun == null || srRun.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.run property for :signalr-lab:packageTest");
        }
        String selector = System.getProperty("sr.selector", "packageTest");
        String attemptId = System.getProperty("sr.attemptId");
        if (attemptId == null || attemptId.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.attemptId property");
        }

        manifestPath = Path.of(srRun).toAbsolutePath().normalize();
        runDir = manifestPath.getParent();
        attemptDir = runDir.resolve("results").resolve(selector).resolve(attemptId);
        if (!Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing allocated attempt directory: " + attemptDir);
        }

        manifest = StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        verifyOriginalInputs();
        expectedCoreSha256 = StageManifest.lookupArtifact(manifest, "signalr", ".jar").sha256();
        expectedSpringSha256 = StageManifest.lookupArtifact(manifest, "signalr-spring", ".jar").sha256();
        mirror = new PackageCentralMirror(attemptDir.resolve("mirror-cache"));

        EVIDENCE.put("schema", 1L);
        EVIDENCE.put("runId", manifest.runId());
        EVIDENCE.put("korda", manifest.korda());
        EVIDENCE.put("version", manifest.version());
        EVIDENCE.put("toolsJava", manifest.tools().java());
    }

    /**
     * Closes the loopback mirror, re-verifies the untouched sealed candidate, writes {@code package-evidence.json},
     * and writes schema-1 {@code receipt.json} strictly when all five tests pass with zero failures.
     *
     * @throws IOException if re-verification or evidence/receipt writing fails
     */
    @AfterAll
    static void tearDownAndWriteEvidenceAndReceipt() throws IOException {
        try {
            if (mirror != null) {
                EVIDENCE.put("mirrorForwardedRequests", (long) mirror.forwardedRequestCount());
                EVIDENCE.put("mirrorKordaLoopbackDeniedRequests", (long) mirror.kordaExternalRequestCount());
                EVIDENCE.put("mirrorKordaUpstreamForwardedRequests", (long) mirror.kordaUpstreamForwardedCount());
                mirror.close();
            }
        } finally {
            if (manifestPath != null && kordaRoot != null) {
                StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
            }
        }

        boolean passedAll = !ANY_FAILURE.get() && PASSED_COUNT.get() == EXPECTED_TESTS;
        EVIDENCE.put("passedTests", (long) PASSED_COUNT.get());
        EVIDENCE.put("expectedTests", (long) EXPECTED_TESTS);
        EVIDENCE.put("status", passedAll ? "PASS" : "FAIL");
        if (attemptDir != null && Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            Files.writeString(
                attemptDir.resolve("package-evidence.json"),
                JsonStrict.stringify(EVIDENCE) + "\n",
                StandardCharsets.UTF_8);
        }

        if (!passedAll) {
            return;
        }
        String selector = System.getProperty("sr.selector", "packageTest");
        String attemptId = System.getProperty("sr.attemptId");
        String manifestSha = System.getProperty("sr.manifestSha256");
        if (attemptId == null || attemptId.isBlank() || manifestSha == null || manifestSha.isBlank()) {
            throw new IllegalStateException("Missing sr.attemptId or sr.manifestSha256");
        }
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema", 1L);
        receipt.put("selector", selector);
        receipt.put("runId", manifest.runId());
        receipt.put("attemptId", attemptId);
        receipt.put("korda", manifest.korda());
        receipt.put("version", manifest.version());
        receipt.put("toolsJava", manifest.tools().java());
        receipt.put("fixtures", manifest.fixtures());
        receipt.put("locks", manifest.locks());
        receipt.put("manifestSha256", manifestSha);
        receipt.put("status", "PASS");

        Files.writeString(
            attemptDir.resolve("receipt.json"),
            JsonStrict.stringify(receipt) + "\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW);
    }

    /**
     * Audits the sealed candidate manifest, repository integrity, two-family layout, checksum sidecars,
     * POM and Gradle module descriptors, 71.0 bytecode, public generic ABI, source parity, and Javadoc hygiene.
     *
     * @throws Exception if candidate verification fails
     */
    @Test
    @Order(1)
    void verifySealedStageManifestDescriptorsAbiAndJavadoc() throws Exception {
        RunManifest verified = StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        PublicationStageVerifier.VerificationReport report =
            PublicationStageVerifier.verify(runDir, verified.version(), kordaRoot);
        assertEquals(verified.version(), report.version());
        assertEquals(60, report.totalStagedFiles());
        assertTrue(report.coreClassCount() >= 40, "Expected >= 40 classes in signalr.jar");
        assertTrue(report.springClassCount() >= 4, "Expected >= 4 classes in signalr-spring.jar");

        Map<String, Object> stagedDigests = new LinkedHashMap<>();
        for (String artifact : List.of("signalr", "signalr-spring")) {
            for (String suffix : List.of(".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module")) {
                stagedDigests.put(artifact + suffix,
                    StageManifest.lookupArtifact(verified, artifact, suffix).sha256());
            }
        }
        EVIDENCE.put("stageVerification", Map.of(
            "coreClassCount", (long) report.coreClassCount(),
            "springClassCount", (long) report.springClassCount(),
            "totalStagedFiles", (long) report.totalStagedFiles(),
            "digests", stagedDigests
        ));
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
    }

    /**
     * Runs independent Maven 3.10.2 {@code core-maven} and transitive {@code adapter-maven} consumers cold
     * from empty private local repositories, inspects resolved dependencies, effective POM, and 71.0 bytecode,
     * then wipes {@code target/} and replays strictly offline ({@code -o}) asserting zero new mirror requests.
     *
     * @throws Exception if Maven provisioning, cold execution, or offline replay fails
     */
    @Test
    @Order(2)
    void verifyMavenCoreAndTransitiveAdapterConsumersColdAndOffline() throws Exception {
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        ConsumerTooling.MavenInstall mvn = ensureMaven();
        URI sealedRepoUri = runDir.resolve(manifest.repository()).toUri();

        // 1. core-maven cold
        Path coreRoot = attemptDir.resolve("consumers/core-maven");
        Path coreProject = coreRoot.resolve("project");
        Path coreM2 = coreRoot.resolve("m2");
        Path coreSettings = coreRoot.resolve("settings.xml");
        ConsumerTooling.prepareMavenConsumerCopy(kordaRoot, "core-maven", coreProject);
        ConsumerTooling.writeMavenSettings(coreSettings, coreM2, sealedRepoUri, mirror.baseUri());

        Map<String, String> coreProps = new LinkedHashMap<>();
        coreProps.put("sr.version", manifest.version());
        coreProps.put("sr.expectedCoreSha256", expectedCoreSha256);
        coreProps.put("sr.expectedJava", manifest.tools().java());
        coreProps.put("sr.localRepo", coreM2.toAbsolutePath().normalize().toString());

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult coreCold = ConsumerTooling.runMaven(
            mvn, coreProject, coreSettings, coreM2, false, coreProps, List.of("verify"), coreRoot.resolve("logs-cold"));
        verifyOriginalInputs();
        assertZeroExit("core-maven cold", coreCold);
        recordConsumer("core-maven", coreProject, false);

        String coreDeps = Files.readString(coreProject.resolve("target/resolved-dependencies.txt"), StandardCharsets.UTF_8);
        assertTrue(coreDeps.contains("io.github.izuloom.korda:signalr:jar:" + manifest.version()),
            "core-maven resolved-dependencies.txt missing sealed signalr:\n" + coreDeps);
        assertTrue(coreDeps.contains("tools.jackson.core:jackson-core:jar:3.1.8"),
            "core-maven missing jackson-core 3.1.8:\n" + coreDeps);
        assertTrue(coreDeps.contains("org.msgpack:msgpack-core:jar:0.9.12"),
            "core-maven missing msgpack-core 0.9.12:\n" + coreDeps);
        assertFalse(coreDeps.contains("signalr-spring"), "core-maven must not pull signalr-spring");
        int coreClasses = ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("target/classes"))
            + ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("target/test-classes"));

        // 2. adapter-maven cold
        Path adapterRoot = attemptDir.resolve("consumers/adapter-maven");
        Path adapterProject = adapterRoot.resolve("project");
        Path adapterM2 = adapterRoot.resolve("m2");
        Path adapterSettings = adapterRoot.resolve("settings.xml");
        ConsumerTooling.prepareMavenConsumerCopy(kordaRoot, "adapter-maven", adapterProject);
        ConsumerTooling.writeMavenSettings(adapterSettings, adapterM2, sealedRepoUri, mirror.baseUri());

        Map<String, String> adapterProps = new LinkedHashMap<>();
        adapterProps.put("sr.version", manifest.version());
        adapterProps.put("sr.expectedCoreSha256", expectedCoreSha256);
        adapterProps.put("sr.expectedSpringSha256", expectedSpringSha256);
        adapterProps.put("sr.expectedJava", manifest.tools().java());
        adapterProps.put("sr.localRepo", adapterM2.toAbsolutePath().normalize().toString());

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult adapterCold = ConsumerTooling.runMaven(
            mvn, adapterProject, adapterSettings, adapterM2, false, adapterProps, List.of("verify"),
            adapterRoot.resolve("logs-cold"));
        verifyOriginalInputs();
        assertZeroExit("adapter-maven cold", adapterCold);
        recordConsumer("adapter-maven", adapterProject, false);

        String adapterDeps = Files.readString(
            adapterProject.resolve("target/resolved-dependencies.txt"), StandardCharsets.UTF_8);
        assertTrue(adapterDeps.contains("io.github.izuloom.korda:signalr-spring:jar:" + manifest.version()),
            "adapter-maven missing sealed signalr-spring:\n" + adapterDeps);
        assertTrue(adapterDeps.contains("io.github.izuloom.korda:signalr:jar:" + manifest.version()),
            "adapter-maven missing transitive sealed signalr:\n" + adapterDeps);

        String effectivePom = Files.readString(
            adapterProject.resolve("target/effective-pom.xml"), StandardCharsets.UTF_8);
        assertTrue(effectivePom.contains("<artifactId>signalr-spring</artifactId>"),
            "adapter-maven effective-pom.xml missing signalr-spring");
        assertFalse(effectivePom.contains("<artifactId>signalr</artifactId>"),
            "adapter-maven effective-pom.xml must NOT declare direct signalr");
        int adapterClasses = ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("target/classes"))
            + ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("target/test-classes"));
        assertEquals(0, mirror.kordaExternalRequestCount(),
            "Zero io.github.izuloom.korda requests may hit the Central mirror during Maven cold runs");

        // 3. Offline replay (-o) after wiping target/
        int forwardedBeforeOffline = mirror.forwardedRequestCount();
        ConsumerTooling.deleteRecursively(coreProject.resolve("target"));
        ConsumerTooling.deleteRecursively(adapterProject.resolve("target"));

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult coreOffline = ConsumerTooling.runMaven(
            mvn, coreProject, coreSettings, coreM2, true, coreProps, List.of("verify"), coreRoot.resolve("logs-offline"));
        verifyOriginalInputs();
        assertZeroExit("core-maven offline", coreOffline);
        recordConsumer("core-maven", coreProject, true);
        ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("target/classes"));
        ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("target/test-classes"));

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult adapterOffline = ConsumerTooling.runMaven(
            mvn, adapterProject, adapterSettings, adapterM2, true, adapterProps, List.of("verify"),
            adapterRoot.resolve("logs-offline"));
        verifyOriginalInputs();
        assertZeroExit("adapter-maven offline", adapterOffline);
        recordConsumer("adapter-maven", adapterProject, true);
        ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("target/classes"));
        ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("target/test-classes"));

        assertEquals(forwardedBeforeOffline, mirror.forwardedRequestCount(),
            "Maven -o offline replay must trigger zero mirror requests");
        assertEquals(0, mirror.kordaExternalRequestCount());

        EVIDENCE.put("mavenConsumers", Map.of(
            "mavenVersion", ConsumerTooling.MAVEN_VERSION,
            "coreClassesVerified71", (long) coreClasses,
            "adapterClassesVerified71", (long) adapterClasses,
            "offlineMirrorDelta", (long) (mirror.forwardedRequestCount() - forwardedBeforeOffline)
        ));
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
    }

    /**
     * Runs independent Gradle 9.8.1 {@code core-gradle} and Spring Boot {@code adapter-gradle} consumers cold
     * from empty private Gradle user homes with strict {@code metadataSources { gradleMetadata() }}, verifies
     * {@code build/resolved-korda.properties} and 71.0 bytecode, then replays strictly {@code --offline}.
     *
     * @throws Exception if Gradle execution or verification fails
     */
    @Test
    @Order(3)
    void verifyGradleCoreAndBootAdapterConsumersColdAndOffline() throws Exception {
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        URI sealedRepoUri = runDir.resolve(manifest.repository()).toUri();

        // 1. core-gradle cold
        Path coreRoot = attemptDir.resolve("consumers/core-gradle");
        Path coreProject = coreRoot.resolve("project");
        Path coreGradleHome = coreRoot.resolve("gradle-home");
        ConsumerTooling.prepareGradleConsumerCopy(kordaRoot, "core-gradle", coreProject, manifest, null);

        Map<String, String> coreProps = new LinkedHashMap<>();
        coreProps.put("srRepo", sealedRepoUri.toString());
        coreProps.put("srVersion", manifest.version());
        coreProps.put("srCentralMirror", mirror.baseUri().toString());
        coreProps.put("srExpectedJava", manifest.tools().java());
        coreProps.put("srExpectedCoreSha256", expectedCoreSha256);
        coreProps.put("srGradleHome", coreGradleHome.toAbsolutePath().normalize().toString());

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult coreCold = ConsumerTooling.runGradle(
            coreProject, coreGradleHome, coreProps, false, List.of("check"), coreRoot.resolve("logs-cold"));
        verifyOriginalInputs();
        assertZeroExit("core-gradle cold", coreCold);
        recordConsumer("core-gradle", coreProject, false);
        populatedGradleHome = coreGradleHome;

        Properties coreResolved = loadProperties(coreProject.resolve("build/resolved-korda.properties"));
        assertEquals(expectedCoreSha256, coreResolved.getProperty("signalr.sha256"),
            "core-gradle resolved signalr SHA-256 mismatch");
        int coreClasses = ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("build/classes"));

        // 2. adapter-gradle cold
        Path adapterRoot = attemptDir.resolve("consumers/adapter-gradle");
        Path adapterProject = adapterRoot.resolve("project");
        Path adapterGradleHome = adapterRoot.resolve("gradle-home");
        ConsumerTooling.prepareGradleConsumerCopy(kordaRoot, "adapter-gradle", adapterProject, manifest, null);

        Map<String, String> adapterProps = new LinkedHashMap<>();
        adapterProps.put("srRepo", sealedRepoUri.toString());
        adapterProps.put("srVersion", manifest.version());
        adapterProps.put("srCentralMirror", mirror.baseUri().toString());
        adapterProps.put("srExpectedJava", manifest.tools().java());
        adapterProps.put("srExpectedCoreSha256", expectedCoreSha256);
        adapterProps.put("srExpectedSpringSha256", expectedSpringSha256);
        adapterProps.put("srGradleHome", adapterGradleHome.toAbsolutePath().normalize().toString());

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult adapterCold = ConsumerTooling.runGradle(
            adapterProject, adapterGradleHome, adapterProps, false, List.of("check"), adapterRoot.resolve("logs-cold"));
        verifyOriginalInputs();
        assertZeroExit("adapter-gradle cold", adapterCold);
        recordConsumer("adapter-gradle", adapterProject, false);

        Properties adapterResolved = loadProperties(adapterProject.resolve("build/resolved-korda.properties"));
        assertEquals(expectedCoreSha256, adapterResolved.getProperty("signalr.sha256"),
            "adapter-gradle resolved signalr SHA-256 mismatch");
        assertEquals(expectedSpringSha256, adapterResolved.getProperty("signalr-spring.sha256"),
            "adapter-gradle resolved signalr-spring SHA-256 mismatch");
        int adapterClasses = ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("build/classes"));
        assertEquals(0, mirror.kordaExternalRequestCount(),
            "Zero io.github.izuloom.korda requests may hit the Central mirror during Gradle cold runs");

        // Force fresh reports and classes even when an offline task is accidentally disabled.
        ConsumerTooling.deleteRecursively(coreProject.resolve("build"));
        ConsumerTooling.deleteRecursively(adapterProject.resolve("build"));
        int forwardedBeforeOffline = mirror.forwardedRequestCount();
        verifyOriginalInputs();
        ConsumerTooling.ProcessResult coreOffline = ConsumerTooling.runGradle(
            coreProject, coreGradleHome, coreProps, true, List.of("check"), coreRoot.resolve("logs-offline"));
        verifyOriginalInputs();
        assertZeroExit("core-gradle offline", coreOffline);
        recordConsumer("core-gradle", coreProject, true);
        ConsumerTooling.verifyDirectoryClassesVersion71(coreProject.resolve("build/classes"));

        verifyOriginalInputs();
        ConsumerTooling.ProcessResult adapterOffline = ConsumerTooling.runGradle(
            adapterProject, adapterGradleHome, adapterProps, true, List.of("check"), adapterRoot.resolve("logs-offline"));
        verifyOriginalInputs();
        assertZeroExit("adapter-gradle offline", adapterOffline);
        recordConsumer("adapter-gradle", adapterProject, true);
        ConsumerTooling.verifyDirectoryClassesVersion71(adapterProject.resolve("build/classes"));

        assertEquals(forwardedBeforeOffline, mirror.forwardedRequestCount(),
            "Gradle --offline replay must trigger zero mirror requests");
        assertEquals(0, mirror.kordaExternalRequestCount());

        EVIDENCE.put("gradleConsumers", Map.of(
            "coreClassesVerified71", (long) coreClasses,
            "adapterClassesVerified71", (long) adapterClasses,
            "offlineMirrorDelta", (long) (mirror.forwardedRequestCount() - forwardedBeforeOffline)
        ));
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
    }

    /**
     * Resolves {@code signalr} via Maven into a private local repository, compiles {@code Example.kt} and
     * {@code KotlinConsumerProbe.kt} with pinned Kotlin 2.5.0 {@code K2JVMCompiler -jvm-target 27 -Werror},
     * verifies a negative Kotlin type-mismatch source fails compilation, audits 71.0 bytecode headers,
     * executes {@code KotlinConsumerProbeKt}, and replays the full pipeline strictly offline.
     *
     * @throws Exception if Kotlin consumer resolution, compilation, or execution fails
     */
    @Test
    @Order(4)
    void verifyExternalKotlin25Jvm27ConsumerColdAndOffline() throws Exception {
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        ConsumerTooling.MavenInstall mvn = ensureMaven();
        ConsumerTooling.KotlinInstall kt = ensureKotlin();
        URI sealedRepoUri = runDir.resolve(manifest.repository()).toUri();

        Path kotlinRoot = attemptDir.resolve("consumers/kotlin");
        Path kotlinProject = kotlinRoot.resolve("project");
        Path kotlinM2 = kotlinRoot.resolve("m2");
        Path kotlinSettings = kotlinRoot.resolve("settings.xml");
        ConsumerTooling.prepareMavenConsumerCopy(kordaRoot, "kotlin", kotlinProject);
        ConsumerTooling.writeMavenSettings(kotlinSettings, kotlinM2, sealedRepoUri, mirror.baseUri());

        Map<String, String> mvnProps = Map.of("sr.version", manifest.version());
        List<String> resolveGoals = List.of(
            "dependency:build-classpath",
            "-Dmdep.outputFile=target/runtime.classpath",
            "dependency:list",
            "-DoutputFile=target/resolved-dependencies.txt"
        );
        ConsumerTooling.ProcessResult resolveCold = ConsumerTooling.runMaven(
            mvn, kotlinProject, kotlinSettings, kotlinM2, false, mvnProps, resolveGoals, kotlinRoot.resolve("logs-mvn-cold"));
        assertZeroExit("kotlin maven resolution cold", resolveCold);

        String runtimeClasspath = Files.readString(kotlinProject.resolve("target/runtime.classpath"), StandardCharsets.UTF_8).trim();
        String depList = Files.readString(kotlinProject.resolve("target/resolved-dependencies.txt"), StandardCharsets.UTF_8);
        assertFalse(depList.contains("signalr-spring"), "Kotlin core consumer must not resolve signalr-spring");

        Path resolvedCoreJar = findResolvedJar(runtimeClasspath, "signalr-" + manifest.version() + ".jar");
        assertTrue(resolvedCoreJar.toRealPath().startsWith(kotlinM2.toRealPath()),
            "Resolved signalr JAR must come from private m2: " + resolvedCoreJar);
        assertEquals(expectedCoreSha256, DigestSets.sha256Hex(resolvedCoreJar));
        assertEquals(0, mirror.kordaExternalRequestCount());

        Path exampleKt = kotlinProject.resolve("src/main/kotlin/Example.kt");
        Path probeKt = kotlinProject.resolve("src/main/kotlin/KotlinConsumerProbe.kt");
        Path classesCold = kotlinProject.resolve("target/classes");
        Files.createDirectories(classesCold);

        String compileCp = resolvedCoreJar + ":" + kt.stdlibJar();
        ConsumerTooling.ProcessResult ktCompileCold = compileKotlin27(
            kt, kotlinProject, compileCp, classesCold, List.of(exampleKt, probeKt), kotlinRoot.resolve("logs-ktc-cold"));
        assertZeroExit("K2JVMCompiler cold", ktCompileCold);
        int kotlinClasses = ConsumerTooling.verifyDirectoryClassesVersion71(classesCold);

        // Negative Kotlin generic type-mismatch control must fail compilation.
        Path badKt = kotlinRoot.resolve("BadGenericConsumer.kt");
        Files.writeString(badKt, """
                import io.github.izuloom.korda.signalr.HubAccess
                import io.github.izuloom.korda.signalr.HubCodecs
                import io.github.izuloom.korda.signalr.HubEndpoint
                import java.util.concurrent.CompletableFuture

                fun broken(access: HubAccess): HubEndpoint =
                    HubEndpoint.builder("/bad", access)
                        .method("Echo", { a -> a.next(HubCodecs.text()) }, HubCodecs.text()) { _, _ ->
                            CompletableFuture.completedFuture(42)
                        }
                        .build()
                """, StandardCharsets.UTF_8);
        Path badOut = kotlinRoot.resolve("bad-classes");
        Files.createDirectories(badOut);
        ConsumerTooling.ProcessResult ktCompileBad = compileKotlin27(
            kt, kotlinProject, compileCp, badOut, List.of(badKt), kotlinRoot.resolve("logs-ktc-negative"));
        requireFailure("Kotlin handler mismatch", ktCompileBad, List.of(
            "BadGenericConsumer.kt:", "error: return type mismatch: expected 'CompletionStage<String!>!', actual 'CompletableFuture<Int!>!'"));

        Path sealedCoreJar = runDir.resolve(StageManifest.lookupArtifact(manifest, "signalr", ".jar").path());
        Path sealedSpringJar = runDir.resolve(StageManifest.lookupArtifact(manifest, "signalr-spring", ".jar").path());

        ConsumerTooling.ProcessResult probeCold = runKotlinProbe(
            classesCold, runtimeClasspath, kt.stdlibJar(), kotlinM2, sealedCoreJar, sealedSpringJar,
            kotlinRoot.resolve("logs-probe-cold"));
        assertZeroExit("KotlinConsumerProbe cold", probeCold);
        assertTrue(probeCold.stdout().contains("KOTLIN_CONSUMER_OK"),
            "Expected KOTLIN_CONSUMER_OK from cold Kotlin probe:\n" + probeCold.stdout());

        verifyOriginalInputs();

        // Resolve again into a clean target and use the offline result for compilation and execution.
        int forwardedBeforeOffline = mirror.forwardedRequestCount();
        ConsumerTooling.deleteRecursively(kotlinProject.resolve("target"));
        ConsumerTooling.ProcessResult resolveOffline = ConsumerTooling.runMaven(
            mvn, kotlinProject, kotlinSettings, kotlinM2, true, mvnProps, resolveGoals, kotlinRoot.resolve("logs-mvn-offline"));
        assertZeroExit("kotlin maven resolution offline", resolveOffline);

        String offlineCp = Files.readString(kotlinProject.resolve("target/runtime.classpath"), StandardCharsets.UTF_8).trim();
        assertEquals(runtimeClasspath, offlineCp, "Offline Kotlin classpath drift");
        Path offlineCore = findResolvedJar(offlineCp, "signalr-" + manifest.version() + ".jar");
        assertEquals(expectedCoreSha256, DigestSets.sha256Hex(offlineCore));
        Path classesOffline = kotlinProject.resolve("target/classes-offline");
        Files.createDirectories(classesOffline);
        ConsumerTooling.ProcessResult ktCompileOffline = compileKotlin27(
            kt, kotlinProject, offlineCore + ":" + kt.stdlibJar(), classesOffline, List.of(exampleKt, probeKt), kotlinRoot.resolve("logs-ktc-offline"));
        assertZeroExit("K2JVMCompiler offline", ktCompileOffline);
        ConsumerTooling.verifyDirectoryClassesVersion71(classesOffline);

        ConsumerTooling.ProcessResult probeOffline = runKotlinProbe(
            classesOffline, offlineCp, kt.stdlibJar(), kotlinM2, sealedCoreJar, sealedSpringJar,
            kotlinRoot.resolve("logs-probe-offline"));
        assertZeroExit("KotlinConsumerProbe offline", probeOffline);
        assertTrue(probeOffline.stdout().contains("KOTLIN_CONSUMER_OK"),
            "Expected KOTLIN_CONSUMER_OK from offline Kotlin probe:\n" + probeOffline.stdout());
        verifyOriginalInputs();

        assertEquals(forwardedBeforeOffline, mirror.forwardedRequestCount(),
            "Kotlin consumer offline replay must trigger zero mirror requests");
        assertEquals(0, mirror.kordaExternalRequestCount());

        EVIDENCE.put("kotlinConsumer", Map.of(
            "kotlinVersion", ConsumerTooling.KOTLIN_VERSION,
            "classesVerified71", (long) kotlinClasses,
            "negativeTypeMismatchRejected", true,
            "offlineMirrorDelta", (long) (mirror.forwardedRequestCount() - forwardedBeforeOffline)
        ));
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
    }

    /**
     * Executes all eight disposable-copy tamper and descriptor-mutation negative controls without ever
     * modifying the sealed candidate under {@code <runDir>/repo}: 1-byte JAR mutation, 1-byte POM mutation,
     * missing core JAR, POM/module dependency removals, and synthetic copy integrity rejection.
     *
     * @throws Exception if preparing disposable copies fails
     */
    @Test
    @Order(5)
    void verifyDisposableTamperAndDescriptorMutationRejections() throws Exception {
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
        ConsumerTooling.MavenInstall mvn = ensureMaven();
        Path tamperRoot = attemptDir.resolve("tamper");
        String version = manifest.version();
        String coreDirRel = "repo/io/github/izuloom/korda/signalr/" + version;
        String springDirRel = "repo/io/github/izuloom/korda/signalr-spring/" + version;

        assertEquals(0, mirror.kordaExternalRequestCount(),
            "All positive consumer runs must satisfy Korda artifacts from sealed repo with zero mirror hits");
        assertEquals(0, mirror.kordaUpstreamForwardedCount(),
            "Zero Korda requests may ever be forwarded to an external server");

        // Control 1: 1-byte JAR mutation -> RunManifest, PublicationStageVerifier, Maven, and Gradle all fail
        Path c1 = copyRunRepo(tamperRoot.resolve("c1-jar-1byte"));
        Path c1Jar = c1.resolve(coreDirRel + "/signalr-" + version + ".jar");
        // Toggle the first local header's DOS time. Class files and the ZIP directory stay readable.
        byte[] jarBytes = Files.readAllBytes(c1Jar);
        jarBytes[10] ^= 1;
        Files.write(c1Jar, jarBytes);
        assertThrows(IllegalStateException.class, () -> RunManifest.verifyRepositoryIntegrity(c1, manifest));
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c1, version, null));
        assertMavenFails(mvn, c1.resolve("repo").toUri(), "core-maven", c1.resolve("mvn-check"), false,
            List.of("Could not transfer artifact io.github.izuloom.korda:signalr:jar:" + version + " from/to sealed",
                "Checksum validation failed, expected"));
        assertGradleFails(c1.resolve("repo").toUri(), "core-gradle", c1.resolve("gradle-check"), false,
            null, List.of("Dependency verification failed for configuration",
                "One artifact failed verification: signalr-" + version + ".jar (io.github.izuloom.korda:signalr:" + version + ")"));

        // Control 2: 1-byte POM mutation -> PublicationStageVerifier and Maven fail
        Path c2 = copyRunRepo(tamperRoot.resolve("c2-pom-1byte"));
        Path c2Pom = c2.resolve(coreDirRel + "/signalr-" + version + ".pom");
        changeTrailingWhitespace(c2Pom);
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c2, version, null));
        assertMavenFails(mvn, c2.resolve("repo").toUri(), "core-maven", c2.resolve("mvn-check"), false,
            List.of("Could not transfer artifact io.github.izuloom.korda:signalr:pom:" + version + " from/to sealed",
                "Checksum validation failed, expected"));

        // Control 3: missing signalr JAR -> adapter-maven and adapter-gradle fail with 0 Korda requests forwarded externally
        int deniedBeforeMissingControl = mirror.kordaExternalRequestCount();
        assertEquals(0, mirror.kordaUpstreamForwardedCount(),
            "Zero Korda requests may ever reach an external server");
        Path c3 = copyRunRepo(tamperRoot.resolve("c3-missing-core-jar"));
        Files.delete(c3.resolve(coreDirRel + "/signalr-" + version + ".jar"));
        assertMavenFails(mvn, c3.resolve("repo").toUri(), "adapter-maven", c3.resolve("mvn-check"), true,
            List.of("Could not find artifact io.github.izuloom.korda:signalr:jar:" + version + " in sealed"));
        assertEquals(0, mirror.kordaUpstreamForwardedCount(),
            "Missing signalr JAR in Maven must never reach any external Central server");
        int deniedAfterMavenMissing = mirror.kordaExternalRequestCount();
        assertTrue(deniedAfterMavenMissing > deniedBeforeMissingControl,
            "Expected loopback Central mirror to intercept and deny Maven fallback for missing Korda JAR");
        assertGradleFails(c3.resolve("repo").toUri(), "adapter-gradle", c3.resolve("gradle-check"), true,
            null, List.of("Could not find signalr-" + version + ".jar (io.github.izuloom.korda:signalr:" + version + ")"));
        assertEquals(deniedAfterMavenMissing, mirror.kordaExternalRequestCount(),
            "Gradle exclusiveContent must send zero Korda requests even to the loopback mirror");
        assertEquals(0, mirror.kordaUpstreamForwardedCount(),
            "Missing signalr JAR in Gradle must never reach any external Central server");

        // Control 4: remove msgpack-core from signalr .pom + recalc .pom sidecars -> verifier & core-maven fail
        Path c4 = copyRunRepo(tamperRoot.resolve("c4-pom-no-msgpack"));
        Path c4Pom = c4.resolve(coreDirRel + "/signalr-" + version + ".pom");
        String c4Text = Files.readString(c4Pom, StandardCharsets.UTF_8);
        String c4Mutated = removeXmlDependency(c4Text, "msgpack-core");
        assertNotEquals(c4Text, c4Mutated, "Expected msgpack-core dependency block in staged signalr.pom");
        writeWithRecalculatedSidecars(c4Pom, c4Mutated);
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c4, version, null));
        assertMavenFails(mvn, c4.resolve("repo").toUri(), "core-maven", c4.resolve("mvn-check"), false,
            List.of("Missing msgpack-core 0.9.12 runtime dependency"));

        // Control 5: remove msgpack-core from signalr .module + recalc .module sidecars -> verifier & core-gradle fail
        Path c5 = copyRunRepo(tamperRoot.resolve("c5-module-no-msgpack"));
        Path c5Mod = c5.resolve(coreDirRel + "/signalr-" + version + ".module");
        String c5Text = Files.readString(c5Mod, StandardCharsets.UTF_8);
        String c5Mutated = removeModuleDependency(c5Text, "org.msgpack", "msgpack-core");
        assertNotEquals(c5Text, c5Mutated, "Expected msgpack-core dependency in staged signalr.module");
        writeWithRecalculatedSidecars(c5Mod, c5Mutated);
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c5, version, null));
        assertGradleFails(c5.resolve("repo").toUri(), "core-gradle", c5.resolve("gradle-check"), false,
            c5Mod, List.of("Did not resolve 'org.msgpack:msgpack-core:0.9.12' which is part of the dependency lock state"));

        // Control 6: remove signalr from signalr-spring .pom ONLY + recalc .pom sidecars -> verifier & adapter-maven fail
        Path c6 = copyRunRepo(tamperRoot.resolve("c6-spring-pom-no-core"));
        Path c6Pom = c6.resolve(springDirRel + "/signalr-spring-" + version + ".pom");
        String c6Text = Files.readString(c6Pom, StandardCharsets.UTF_8);
        String c6Mutated = removeXmlDependency(c6Text, "signalr");
        assertNotEquals(c6Text, c6Mutated, "Expected signalr dependency block in staged signalr-spring.pom");
        writeWithRecalculatedSidecars(c6Pom, c6Mutated);
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c6, version, null));
        assertMavenFails(mvn, c6.resolve("repo").toUri(), "adapter-maven", c6.resolve("mvn-check"), true,
            List.of("package io.github.izuloom.korda.signalr does not exist"));

        // Control 7: remove signalr from signalr-spring .module ONLY + recalc .module sidecars -> verifier & adapter-gradle fail
        Path c7 = copyRunRepo(tamperRoot.resolve("c7-spring-module-no-core"));
        Path c7Mod = c7.resolve(springDirRel + "/signalr-spring-" + version + ".module");
        String c7Text = Files.readString(c7Mod, StandardCharsets.UTF_8);
        String c7Mutated = removeModuleDependency(c7Text, "io.github.izuloom.korda", "signalr");
        assertNotEquals(c7Text, c7Mutated, "Expected signalr dependency in staged signalr-spring.module");
        writeWithRecalculatedSidecars(c7Mod, c7Mutated);
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(c7, version, null));
        assertGradleFails(c7.resolve("repo").toUri(), "adapter-gradle", c7.resolve("gradle-check"), true,
            c7Mod, List.of("Expected compileClasspath to resolve both signalr-" + version
                + ".jar and signalr-spring-" + version + ".jar"));

        // Control 8: RunManifest.verifyRepositoryIntegrity rejects synthetic mutated copies against real manifest
        assertThrows(IllegalStateException.class, () -> RunManifest.verifyRepositoryIntegrity(c4, manifest));
        assertThrows(IllegalStateException.class, () -> RunManifest.verifyRepositoryIntegrity(c5, manifest));
        assertThrows(IllegalStateException.class, () -> RunManifest.verifyRepositoryIntegrity(c6, manifest));
        assertThrows(IllegalStateException.class, () -> RunManifest.verifyRepositoryIntegrity(c7, manifest));
        assertEquals(0, mirror.kordaUpstreamForwardedCount(),
            "All tamper controls must produce zero Korda requests forwarded to external servers");

        EVIDENCE.put("tamperControls", Map.of(
            "controlsExecuted", 8L,
            "allRejected", true,
            "kordaDeniedAtLoopbackMirror", (long) mirror.kordaExternalRequestCount(),
            "kordaForwardedUpstream", (long) mirror.kordaUpstreamForwardedCount()
        ));
        StageManifest.verifySealedCandidate(manifestPath, kordaRoot);
    }

    /**
     * Checks the original input bytes on both sides of each consumer invocation.
     *
     * @throws IOException if the manifest or a staged file cannot be read
     * @throws IllegalStateException if the repository differs from the original inventory
     */
    private static void verifyOriginalInputs() throws IOException {
        assertEquals(System.getProperty("sr.manifestSha256"), DigestSets.sha256Hex(manifestPath),
            "Manifest changed during package qualification");
        RunManifest.verifyRepositoryIntegrity(runDir, manifest);
    }

    /**
     * Records the exact passed methods and checks that the offline resolver selected the cold dependencies.
     *
     * @param name registered consumer directory
     * @param project disposable project with fresh test reports
     * @param offline whether to compare against the earlier cold run
     * @throws IOException if the test inventory or dependency report is missing or invalid
     */
    private static void recordConsumer(String name, Path project, boolean offline) throws IOException {
        List<String> tests = ConsumerReports.verify(project, name);
        Path resolution = project.resolve(name.endsWith("-maven")
            ? "target/resolved-dependencies.txt" : "build/resolved-korda.properties");
        String key = name + "ResolutionSha256";
        String digest = DigestSets.sha256Hex(resolution);
        if (offline) {
            assertEquals(EVIDENCE.get(key), digest, name + " offline resolution drift");
        } else {
            EVIDENCE.put(key, digest);
        }
        EVIDENCE.put(name + (offline ? "Offline" : "Cold"), tests);
    }

    /**
     * Accepts a negative control only when the tool failed for the designated reason.
     *
     * @param label consumer or compiler under test
     * @param result captured tool output and exit status
     * @param diagnostics required evidence for this specific mutation
     * @throws AssertionError if the process succeeded or its diagnostics do not establish the cause
     */
    static void requireFailure(String label, ConsumerTooling.ProcessResult result, List<String> diagnostics) {
        String output = result.stdout() + "\n" + result.stderr();
        assertNotEquals(0, result.exitCode(), () -> label + " unexpectedly succeeded:\n" + output);
        assertTrue(!diagnostics.isEmpty() && diagnostics.stream().allMatch(output::contains),
            () -> label + " expected " + diagnostics + ", got:\n" + output);
    }

    /**
     * Provisions or returns the verified Apache Maven 3.10.2 installation for this attempt.
     *
     * @return verified Maven installation
     * @throws IOException if provisioning fails
     */
    private static ConsumerTooling.MavenInstall ensureMaven() throws IOException {
        if (maven == null) {
            maven = ConsumerTooling.prepareMaven(
                kordaRoot, mirror.baseUri(), attemptDir.resolve("tools"), manifest.tools().java());
        }
        return maven;
    }

    /**
     * Provisions or returns the verified Kotlin 2.5.0 compiler/stdlib JAR set for this attempt.
     *
     * @return verified Kotlin installation
     * @throws IOException if provisioning fails
     */
    private static ConsumerTooling.KotlinInstall ensureKotlin() throws IOException {
        if (kotlin == null) {
            kotlin = ConsumerTooling.prepareKotlin(mirror.baseUri(), attemptDir.resolve("tools"));
        }
        return kotlin;
    }

    /**
     * Invokes {@code K2JVMCompiler} targeting JVM 27 with {@code -no-stdlib -no-reflect -Werror}.
     *
     * @param kt verified Kotlin 2.5.0 installation
     * @param workDir working directory
     * @param classpath compiler classpath containing resolved core JAR and stdlib JAR
     * @param outputDir destination directory for compiled {@code .class} files
     * @param sources Kotlin source files to compile
     * @param logDir directory for stdout/stderr logs
     * @return compiler process result
     * @throws IOException if process launch fails
     */
    private static ConsumerTooling.ProcessResult compileKotlin27(
            ConsumerTooling.KotlinInstall kt,
            Path workDir,
            String classpath,
            Path outputDir,
            List<Path> sources,
            Path logDir) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ConsumerTooling.javaExecutable().toString());
        cmd.add("-cp");
        cmd.add(kt.compilerClasspath());
        cmd.add("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        cmd.add("-jdk-home");
        cmd.add(System.getProperty("java.home"));
        cmd.add("-jvm-target");
        cmd.add("27");
        cmd.add("-no-stdlib");
        cmd.add("-no-reflect");
        cmd.add("-Werror");
        cmd.add("-classpath");
        cmd.add(classpath);
        cmd.add("-d");
        cmd.add(outputDir.toAbsolutePath().normalize().toString());
        for (Path src : sources) {
            cmd.add(src.toAbsolutePath().normalize().toString());
        }
        return ConsumerTooling.runProcess(
            cmd, workDir, ConsumerTooling.cleanEnv(logDir.resolve("home"), logDir), logDir, Duration.ofMinutes(3));
    }

    /**
     * Runs {@code KotlinConsumerProbeKt} on GA JDK 27 with the exact 6 provenance and runtime arguments.
     *
     * @param classesDir compiled Kotlin classes directory
     * @param runtimeClasspath Maven-resolved runtime classpath
     * @param stdlibJar verified {@code kotlin-stdlib-2.5.0.jar}
     * @param localRepoDir private Maven repository directory
     * @param sealedCoreJar sealed {@code signalr.jar} path
     * @param sealedSpringJar sealed {@code signalr-spring.jar} path
     * @param logDir log directory
     * @return process execution outcome
     * @throws IOException if process launch fails
     */
    private static ConsumerTooling.ProcessResult runKotlinProbe(
            Path classesDir,
            String runtimeClasspath,
            Path stdlibJar,
            Path localRepoDir,
            Path sealedCoreJar,
            Path sealedSpringJar,
            Path logDir) throws IOException {
        String cp = classesDir.toAbsolutePath().normalize() + ":" + runtimeClasspath + ":" + stdlibJar;
        List<String> cmd = List.of(
            ConsumerTooling.javaExecutable().toString(),
            "-cp", cp,
            "KotlinConsumerProbeKt",
            manifest.version(),
            expectedCoreSha256,
            manifest.tools().java(),
            localRepoDir.toAbsolutePath().normalize().toString(),
            sealedCoreJar.toAbsolutePath().normalize().toString(),
            sealedSpringJar.toAbsolutePath().normalize().toString()
        );
        return ConsumerTooling.runProcess(
            cmd, classesDir, ConsumerTooling.cleanEnv(logDir.resolve("home"), logDir), logDir, Duration.ofMinutes(2));
    }

    /**
     * Copies the untouched {@code <runDir>/repo} into a disposable tamper test root.
     *
     * @param destRunDir disposable run root directory
     * @return disposable run root containing {@code repo/}
     * @throws IOException if copying fails
     */
    private static Path copyRunRepo(Path destRunDir) throws IOException {
        ConsumerTooling.copyDirectory(runDir.resolve(manifest.repository()), destRunDir.resolve("repo"));
        return destRunDir;
    }

    /**
     * Runs a Maven consumer against a mutated disposable repository and asserts non-zero exit code
     * accompanied by the expected cause for this mutation.
     *
     * @param mvn verified Maven 3.10.2 install
     * @param mutatedRepoUri disposable mutated {@code file://.../repo} URI
     * @param consumerName {@code core-maven} or {@code adapter-maven}
     * @param workRoot disposable working root
     * @param adapter whether to pass {@code sr.expectedSpringSha256}
     * @param expectedFragments diagnostics that must all appear in the process output
     * @throws IOException if copying or running Maven fails
     */
    private static void assertMavenFails(
            ConsumerTooling.MavenInstall mvn,
            URI mutatedRepoUri,
            String consumerName,
            Path workRoot,
            boolean adapter,
            List<String> expectedFragments) throws IOException {
        Path projectDir = workRoot.resolve("project");
        Path m2Dir = workRoot.resolve("m2");
        Path settingsFile = workRoot.resolve("settings.xml");
        ConsumerTooling.prepareMavenConsumerCopy(kordaRoot, consumerName, projectDir);
        ConsumerTooling.writeMavenSettings(settingsFile, m2Dir, mutatedRepoUri, mirror.baseUri());

        Map<String, String> props = new LinkedHashMap<>();
        props.put("sr.version", manifest.version());
        props.put("sr.expectedCoreSha256", expectedCoreSha256);
        if (adapter) {
            props.put("sr.expectedSpringSha256", expectedSpringSha256);
        }
        props.put("sr.expectedJava", manifest.tools().java());
        props.put("sr.localRepo", m2Dir.toAbsolutePath().normalize().toString());

        ConsumerTooling.ProcessResult res = ConsumerTooling.runMaven(
            mvn, projectDir, settingsFile, m2Dir, false, props, List.of("verify"), workRoot.resolve("logs"));
        requireFailure(consumerName, res, expectedFragments);
    }

    /**
     * Runs a Gradle consumer against a mutated disposable repository with an empty dependency cache
     * (reusing only the Gradle wrapper distribution if already downloaded) and asserts non-zero exit code
     * accompanied by the expected cause for this mutation.
     *
     * @param mutatedRepoUri disposable mutated {@code file://.../repo} URI
     * @param consumerName {@code core-gradle} or {@code adapter-gradle}
     * @param workRoot disposable working root
     * @param adapter whether to pass {@code srExpectedSpringSha256}
     * @param alteredModule rewritten descriptor for a dependency-removal control, otherwise null
     * @param expectedFragments diagnostics that must all appear in the process output
     * @throws IOException if copying or running Gradle fails
     */
    private static void assertGradleFails(
            URI mutatedRepoUri,
            String consumerName,
            Path workRoot,
            boolean adapter,
            Path alteredModule,
            List<String> expectedFragments) throws IOException {
        Path projectDir = workRoot.resolve("project");
        Path gradleHome = workRoot.resolve("gradle-home");
        ConsumerTooling.prepareGradleConsumerCopy(kordaRoot, consumerName, projectDir, manifest, alteredModule);
        seedWrapperDistsOnly(gradleHome);

        Map<String, String> props = new LinkedHashMap<>();
        props.put("srRepo", mutatedRepoUri.toString());
        props.put("srVersion", manifest.version());
        props.put("srCentralMirror", mirror.baseUri().toString());
        props.put("srExpectedJava", manifest.tools().java());
        props.put("srExpectedCoreSha256", expectedCoreSha256);
        if (adapter) {
            props.put("srExpectedSpringSha256", expectedSpringSha256);
        }
        props.put("srGradleHome", gradleHome.toAbsolutePath().normalize().toString());

        ConsumerTooling.ProcessResult res = ConsumerTooling.runGradle(
            projectDir, gradleHome, props, false, List.of("check"), workRoot.resolve("logs"));
        requireFailure(consumerName, res, expectedFragments);
    }

    /**
     * Copies only {@code wrapper/dists} (never dependency caches) into a tamper-control Gradle home
     * so negative controls do not redownload the Gradle 9.8.1 distribution while keeping dependency resolution cold.
     *
     * @param targetGradleHome destination empty Gradle user home
     * @throws IOException if copying wrapper distributions fails
     */
    private static void seedWrapperDistsOnly(Path targetGradleHome) throws IOException {
        if (populatedGradleHome != null) {
            Path srcDists = populatedGradleHome.resolve("wrapper/dists");
            if (Files.isDirectory(srcDists)) {
                ConsumerTooling.copyDirectory(srcDists, targetGradleHome.resolve("wrapper/dists"));
            }
        }
    }

    /**
     * Changes the final line break of the disposable POM to a space, preserving a valid XML document.
     *
     * @param targetFile disposable file to mutate
     * @throws IOException if reading or writing fails
     */
    private static void changeTrailingWhitespace(Path targetFile) throws IOException {
        byte[] bytes = Files.readAllBytes(targetFile);
        assertEquals((byte) '\n', bytes[bytes.length - 1]);
        bytes[bytes.length - 1] = ' ';
        Files.write(targetFile, bytes);
    }

    /**
     * Removes the {@code <dependency>...</dependency>} block for {@code artifactId} from a disposable POM XML.
     *
     * @param pomXml original POM XML text
     * @param artifactId dependency {@code artifactId} to strip
     * @return mutated POM XML text
     */
    private static String removeXmlDependency(String pomXml, String artifactId) {
        return pomXml.replaceAll(
            "(?s)<dependency>\\s*<groupId>[^<]+</groupId>\\s*<artifactId>" + java.util.regex.Pattern.quote(artifactId)
                + "</artifactId>.*?</dependency>",
            "");
    }

    /**
     * Removes a single dependency entry matching {@code group} and {@code module} from all variants of a
     * disposable Gradle {@code .module} JSON document.
     *
     * @param moduleJson original {@code .module} JSON text
     * @param group dependency group ID
     * @param module dependency module ID
     * @return mutated JSON text
     */
    @SuppressWarnings("unchecked")
    private static String removeModuleDependency(String moduleJson, String group, String module) {
        Map<String, Object> root = new LinkedHashMap<>(JsonStrict.parseObject(moduleJson));
        List<Object> oldVariants = (List<Object>) root.get("variants");
        List<Object> newVariants = new ArrayList<>(oldVariants.size());
        for (Object item : oldVariants) {
            Map<String, Object> variant = new LinkedHashMap<>((Map<String, Object>) item);
            if (variant.get("dependencies") instanceof List<?> deps) {
                List<Object> kept = new ArrayList<>();
                for (Object depObj : deps) {
                    Map<String, Object> dep = (Map<String, Object>) depObj;
                    if (!(group.equals(dep.get("group")) && module.equals(dep.get("module")))) {
                        kept.add(dep);
                    }
                }
                variant.put("dependencies", kept);
            }
            newVariants.add(variant);
        }
        root.put("variants", newVariants);
        return JsonStrict.stringify(root) + "\n";
    }

    /**
     * Writes {@code content} to {@code file} and recalculates its {@code .md5}, {@code .sha1}, {@code .sha256},
     * and {@code .sha512} sidecars in place so checksum checks pass while descriptor-content checks trigger.
     *
     * @param file disposable descriptor file
     * @param content mutated UTF-8 text
     * @throws IOException if writing fails
     */
    private static void writeWithRecalculatedSidecars(Path file, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        Files.writeString(file.resolveSibling(file.getFileName() + ".md5"), digestHex(bytes, "MD5"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha1"), digestHex(bytes, "SHA-1"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"), digestHex(bytes, "SHA-256"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha512"), digestHex(bytes, "SHA-512"), StandardCharsets.UTF_8);
    }

    /**
     * Computes a lowercase hexadecimal digest of {@code bytes} using the specified JCA algorithm.
     *
     * @param bytes input bytes
     * @param algorithm digest algorithm name
     * @return lowercase hex string
     */
    private static String digestHex(byte[] bytes, String algorithm) {
        try {
            return LOWER_HEX.formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Missing digest algorithm: " + algorithm, ex);
        }
    }

    /**
     * Locates the exact resolved JAR path matching {@code expectedFileName} inside a colon-separated classpath.
     *
     * @param classpath colon-separated classpath string
     * @param expectedFileName exact JAR file name
     * @return resolved JAR path
     */
    private static Path findResolvedJar(String classpath, String expectedFileName) {
        for (String entry : classpath.split(":")) {
            if (entry.isBlank()) {
                continue;
            }
            Path p = Path.of(entry);
            if (expectedFileName.equals(p.getFileName().toString())) {
                return p;
            }
        }
        throw new IllegalStateException("Expected " + expectedFileName + " in classpath: " + classpath);
    }

    /**
     * Loads a UTF-8 {@link Properties} file produced by a Gradle consumer verification task.
     *
     * @param propsFile path to {@code resolved-korda.properties}
     * @return loaded properties
     * @throws IOException if reading fails
     */
    private static Properties loadProperties(Path propsFile) throws IOException {
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(propsFile, StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        return props;
    }

    /**
     * Asserts that a child process exited with status 0, printing captured stdout and stderr on failure.
     *
     * @param label step label for failure message
     * @param result captured process outcome
     */
    private static void assertZeroExit(String label, ConsumerTooling.ProcessResult result) {
        assertEquals(0, result.exitCode(),
            label + " failed with exit code " + result.exitCode()
                + "\nSTDOUT:\n" + result.stdout() + "\nSTDERR:\n" + result.stderr());
    }
}
