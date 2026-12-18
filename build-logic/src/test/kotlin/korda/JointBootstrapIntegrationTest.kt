package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Executes one CI reader in a private temporary tree and reports cleanup failures to Gradle. */
fun main() {
    val candidate = Path.of(requireNotNull(System.getenv("KORDA_BOOTSTRAP_IN"))).toRealPath()
    val digest = requireNotNull(System.getenv("KORDA_BOOTSTRAP_DIGEST"))
    val task = requireNotNull(System.getenv("KORDA_BOOTSTRAP_TASK"))
    val scratch = Files.createTempDirectory(candidate.parent, "e4-")
    try {
        JointBootstrapIntegrationTest().apply { workRoot = scratch }.verifyHost(candidate, digest, task)
    } finally {
        check(scratch.toFile().deleteRecursively()) { "Cannot remove E4 host work directory $scratch" }
    }
    Files.writeString(candidate.resolveSibling("$task.verified"), digest, java.nio.file.StandardOpenOption.CREATE_NEW)
}

/**
 * E4 joint verification suite exercising the real `korda.library` convention plugin in isolated
 * builds outside the repository: E3 contract vectors, stage-once -> parallel sealed readers,
 * Maven/Gradle-module/Gradle-POM Java consumer parity, E9 Native Image (spaces/non-ASCII/moved/negative),
 * EB-10 task-graph guard, disposable GPG signing and readback, multi-hop transitive local upstream
 * fault controls, real `io.github.izuloom.korda:mxc:0.2.0` Central integration, and BOM platform checks.
 */
class JointBootstrapIntegrationTest {
    @TempDir
    lateinit var workRoot: Path

    private val repoRoot: Path by lazy { Path.of("..").toAbsolutePath().normalize() }
    private val sourceCommit: String by lazy { releaseHead(repoRoot) }
    private val wrapperJar: Path by lazy { repoRoot.resolve("gradle/wrapper/gradle-wrapper.jar") }
    private val wrapperProps: Path by lazy { repoRoot.resolve("gradle/wrapper/gradle-wrapper.properties") }
    private val auditFile: Path by lazy { repoRoot.resolve("build-logic/src/audit/java/DocumentedMethods.java") }
    private val catalogFile: Path by lazy { repoRoot.resolve("gradle/korda-library-catalog.json") }
    private val publicInvFile: Path by lazy { repoRoot.resolve("gradle/korda-public-inventory.json") }
    private val rootLicense: Path by lazy { repoRoot.resolve("LICENSE") }

    /**
     * Runs [task] against [candidate] from the same Git revision on a matching host. Only the
     * separately supplied producer [digest] authorizes the bytes. No producer sources are retained.
     */
    internal fun verifyHost(candidate: Path, digest: String, task: String) {
        require(task in setOf("checkConsumers", "checkCompatibility", "checkExamples", "integrationTest", "nativeTest"))
        val (jdk27, graal25) = jdkPaths()
        val sealed = openSealedCandidate(candidate, digest)
            .requireIdentity("io.github.izuloom.korda", "workspace", "0.1.0", "native", sourceCommit)
        val root = createWorkspaceFixtureProject(workRoot.resolve("reader"))
        check(root.resolve("modules/workspace/src/main").toFile().deleteRecursively())
        check(root.resolve("modules/workspace/src/test/java").toFile().deleteRecursively())
        val lane = workRoot.resolve("results")
        runIsolatedGradle(
            root, workRoot.resolve("home"), workRoot.resolve("cache"), jdk27,
            listOf(jdk27, graal25).joinToString(",") { it.absolutePath },
            listOf(
                "--init-script", repoRoot.resolve(".github/ci/library-tasks.init.gradle.kts").toString(),
                ":workspace:$task", ":verifyLibraryTaskExecution",
                "-Pkotlin.compiler.execution.strategy=in-process", "-PreleaseVersion=0.1.0",
                "-PcandidateIn=$candidate", "-PcandidateDigest=$digest", "-PlaneOut=$lane",
            ),
        )
        check(Files.isDirectory(lane)) { "Missing reader output for $task" }
        openSealedCandidate(candidate, digest)
        println("Verified ${sealed.releaseId} $task on ${System.getProperty("os.name")} ${System.getProperty("os.arch")} at $sourceCommit ($digest)")
    }

    /** Locates the required compiler and native runtime, failing before bootstrap if either is missing. */
    private fun jdkPaths(): Pair<File, File> {
        val envPaths = listOfNotNull(
            System.getProperty("org.gradle.java.installations.paths"),
            System.getenv("KORDA_JDK_PATHS"),
            System.getenv("JAVA_HOME"),
            System.getenv("GRAALVM_HOME"),
        ).flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.map(::File).distinct()

        /** Reads the JDK release descriptor, treating an absent directory as an unavailable JDK. */
        fun releaseOf(dir: File): String =
            dir.resolve("release").takeIf { it.isFile }?.readText().orEmpty()

        val jdk27 = envPaths.firstOrNull { "JAVA_VERSION=\"27" in releaseOf(it) }
            ?: error("JDK 27 installation not found in org.gradle.java.installations.paths / env: $envPaths")
        val graal25 = envPaths.firstOrNull {
            File(consumerTool(it, "native-image")).isFile && "JAVA_VERSION=\"25" in releaseOf(it)
        } ?: error("GraalVM 25 installation not found in org.gradle.java.installations.paths / env: $envPaths")
        return jdk27 to graal25
    }

    /** Runs one bounded wrapper invocation with separate task outputs and the specified toolchains. */
    private fun runIsolatedGradle(
        projectDir: Path,
        gradleUserHome: Path,
        projectCacheDir: Path,
        javaHome: File,
        jdkPathList: String,
        args: List<String>,
        expectExit: Int? = 0,
    ): ConsumerProcess {
        Files.createDirectories(gradleUserHome)
        Files.createDirectories(projectCacheDir)
        val parentGradleHome = (System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".gradle"))
        seedGradleWrapperDistribution(parentGradleHome, gradleUserHome)
        val cmd = listOf(
            consumerTool(javaHome, "java"),
            "-cp",
            wrapperJar.toAbsolutePath().toString(),
            "org.gradle.wrapper.GradleWrapperMain",
            "--no-daemon",
            "--no-build-cache",
            "--console=plain",
            "--gradle-user-home",
            gradleUserHome.toAbsolutePath().toString(),
            "--project-cache-dir",
            projectCacheDir.toAbsolutePath().toString(),
            "-Dorg.gradle.java.installations.paths=$jdkPathList",
            "-Dorg.gradle.java.installations.auto-download=false",
            "-PkordaCatalogFile=${catalogFile.toAbsolutePath()}",
            "-PkordaPublicInventoryFile=${publicInvFile.toAbsolutePath()}",
            "-PkordaAuditFile=${auditFile.toAbsolutePath()}",
            "-p",
            projectDir.toAbsolutePath().toString(),
        ) + args
        return consumerProcess(
            projectDir.toFile(),
            cmd,
            environment = mapOf(
                "JAVA_HOME" to javaHome.absolutePath,
                "RELEASE_SOURCE_SHA" to sourceCommit,
                "GRADLE_USER_HOME" to gradleUserHome.toAbsolutePath().toString(),
                "TMPDIR" to Files.createDirectories(projectCacheDir.resolve("tmp")).toString(),
            ),
            // A cold host also compiles the fixture build before the 600-second Native Image step.
            timeout = if (args.any { it.endsWith(":nativeTest") }) 1200 else 480,
            expected = expectExit,
        )
    }

    /** Copies the repository wrapper and license into a consumer or producer fixture in [targetDir]. */
    private fun copyWrapperAndLicense(targetDir: Path) {
        val wDir = Files.createDirectories(targetDir.resolve("gradle/wrapper"))
        Files.copy(wrapperJar, wDir.resolve("gradle-wrapper.jar"), StandardCopyOption.REPLACE_EXISTING)
        Files.copy(wrapperProps, wDir.resolve("gradle-wrapper.properties"), StandardCopyOption.REPLACE_EXISTING)
        Files.copy(rootLicense, targetDir.resolve("LICENSE"), StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * Full E4 end-to-end bootstrap pipeline:
     * 1. Zero-dependency module (`workspace`) with E3 contract vectors -> beforeStage -> stageMaven once
     *    -> parallel sealed readers -> E9 Native Image (spaces/non-ASCII/moved/runtime-config/negative)
     *    -> EB-10 task-graph guard -> disposable GPG signing & clean readback consumers.
     * 2. Transitive local upstream (`workspace` -> `sandbox` -> source-free external consumer) + fault controls.
     * 3. Real public `io.github.izuloom.korda:mxc:0.2.0` Central integration (JVM 25, JDK 27, Native Image).
     * 4. BOM (`bom`) platform packaging (POM + `.module` only, zero JARs).
     */
    @Test
    fun e4FullBootstrapTransitiveMxcAndNativePipeline() {
        val (jdk27, graal25) = jdkPaths()
        val jdkPathList = listOf(jdk27.absolutePath, graal25.absolutePath).joinToString(",")
        val sharedGradleHome = Files.createDirectories(workRoot.resolve("gradle-home-producer"))
        // Only the sequential producer invocations share project state. Readers each start from a fresh checkout.
        val producerCache = workRoot.resolve("cache-ws-producer")

        // ------------------------------------------------------------------
        // Phase 1: Independent E3/E4 fixture module (`workspace`)
        // ------------------------------------------------------------------
        val wsRoot = createWorkspaceFixtureProject(workRoot.resolve("fixture-workspace"))

        // Verify projects, :workspace:tasks --all, and checkAll --dry-run (ENG-01 cold work order).
        val inspect = runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            listOf("projects", ":workspace:tasks", "--all"),
        )
        for (reqTask in listOf(
            "checkBoundaries", "check", "javadoc", "stageMaven",
            "checkConsumers", "checkCompatibility", "checkExamples", "integrationTest", "nativeTest", "checkAll",
        )) {
            assertTrue(reqTask in inspect.output, "Missing registered task $reqTask")
        }
        runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            listOf(":workspace:checkAll", "--dry-run"),
        )

        val module = wsRoot.resolve("modules/workspace")
        for (path in listOf("src/main/kotlin/Bad.kt", "src/test/java/Bad.kt")) {
            val file = module.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, "class Bad\n")
            try {
                val rejected = runIsolatedGradle(
                    wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
                    listOf(":workspace:checkBoundaries"), expectExit = null,
                )
                assertTrue(rejected.exit != 0 && "Java-only" in rejected.output && "Bad.kt" in rejected.output, rejected.output)
            } finally {
                Files.delete(file)
            }
        }
        val lock = module.resolve("gradle.lockfile")
        val pinned = Files.readString(lock)
        try {
            Files.writeString(lock, pinned.replace("org.opentest4j:opentest4j:1.3.0", "org.opentest4j:opentest4j:1.2.0"))
            val rejected = runIsolatedGradle(
                wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
                listOf(":workspace:checkBoundaries"), expectExit = null,
            )
            assertTrue(rejected.exit != 0 && "opentest4j" in rejected.output && "1.2.0" in rejected.output, rejected.output)
        } finally {
            Files.writeString(lock, pinned)
        }

        // beforeStage (3 tasks) in parallel, then stageMaven ONCE to an immutable directory outside the build tree.
        runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            listOf(":workspace:checkBoundaries", ":workspace:check", ":workspace:javadoc", "--parallel"),
        )
        val wsCandidateDir = workRoot.resolve("sealed-workspace-0.1.0")
        runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            listOf(":workspace:stageMaven", "--rerun-tasks", "-PreleaseVersion=0.1.0", "-PcandidateOut=${wsCandidateDir.toAbsolutePath()}"),
        )
        val wsCommitObj = readStrictJsonFile(wsCandidateDir.resolve("commit.json"))
        val wsDigest = wsCommitObj["candidateDigest"] as String
        println("E4 workspace:0.1.0 candidate SHA-256 $wsDigest")
        assertTrue(sha256Pattern.matches(wsDigest))
        val apiPage = module.resolve("build/docs/javadoc/io/github/izuloom/korda/workspace/FixtureWorkspace.html")
        val javadoc = Files.readString(apiPage)
        assertTrue("sha256(java.lang.String)" in javadoc && "readBundledMarker()" in javadoc)
        assertTrue("JAVA_CONSUMER_OK" in javadoc, "Javadoc must embed the runnable Java example")

        // EB-10 live Gradle guard: requesting a producer task (`jar`) together with `-PcandidateIn` MUST fail before execution!
        val eb10Fail = runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            listOf(
                ":workspace:jar", ":workspace:checkCompatibility",
                "-PlaneOut=${workRoot.resolve("eb10-graph")}",
                "-PreleaseVersion=0.1.0",
                "-PcandidateIn=${wsCandidateDir.toAbsolutePath()}",
                "-PcandidateDigest=$wsDigest",
            ),
            expectExit = null,
        )
        assertTrue(eb10Fail.exit != 0 && "must not include producer tasks" in eb10Fail.output, eb10Fail.output)
        val sealedArgs = listOf("-PcandidateIn=$wsCandidateDir", "-PcandidateDigest=$wsDigest")
        val wrongOutput = runIsolatedGradle(
            wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
            sealedArgs + listOf(":workspace:checkCompatibility", "-PreleaseVersion=0.1.0", "-PlaneOut=${module.resolve("build")}"),
            expectExit = null,
        )
        assertTrue(wrongOutput.exit != 0 && "outside the checkout" in wrongOutput.output, wrongOutput.output)
        val integrationSource = module.resolve("src/integrationTest/java/consumer/WorkspaceIntegration.java")
        val valid = Files.readString(integrationSource)
        try {
            Files.writeString(integrationSource, valid.replace("korda-workspace-v1", "invalid-marker"))
            val failedProbe = runIsolatedGradle(
                wsRoot, sharedGradleHome, producerCache, graal25, jdkPathList,
                sealedArgs + listOf(":workspace:integrationTest", "-PreleaseVersion=0.1.0", "-PlaneOut=${workRoot.resolve("bad-probe")}"),
                expectExit = null,
            )
            assertTrue(failedProbe.exit != 0 && "Integration marker mismatch" in failedProbe.output, failedProbe.output)
        } finally {
            Files.writeString(integrationSource, valid)
        }

        // Parallel fan-out of sealed readers with completely separate checkouts, build-logic outputs,
        // Gradle user homes, project caches, and laneOut directories (zero shared writable outputs).
        val pool = Executors.newFixedThreadPool(4)
        try {
            val readerTasks = listOf(
                "consumers" to ":workspace:checkConsumers",
                "compatibility" to ":workspace:checkCompatibility",
                "examples" to ":workspace:checkExamples",
                "integration" to ":workspace:integrationTest",
            )
            val futures = readerTasks.map { (lane, task) ->
                val isolatedWs = createWorkspaceFixtureProject(
                    workRoot.resolve("fixture-workspace-reader-$lane"),
                )
                pool.submit(Callable {
                    runIsolatedGradle(
                        isolatedWs,
                        workRoot.resolve("gradle-home-reader-$lane"),
                        workRoot.resolve("cache-reader-$lane"),
                        graal25,
                        jdkPathList,
                        listOf(
                            task,
                            "--rerun-tasks",
                            "-PreleaseVersion=0.1.0",
                            "-PcandidateIn=${wsCandidateDir.toAbsolutePath()}",
                            "-PcandidateDigest=$wsDigest",
                            "-PlaneOut=${workRoot.resolve("lane-out-$lane").toAbsolutePath()}",
                        ),
                    )
                })
            }
            val outcomes = futures.map { runCatching { it.get() } }
            outcomes.forEach { outcome -> assertEquals(0, outcome.getOrThrow().exit) }
        } finally {
            pool.shutdown()
            pool.awaitTermination(5, java.util.concurrent.TimeUnit.MINUTES)
        }

        // E9 Native Image probe: spaces + non-ASCII path, runtime-only config, moved executable, stripped-resource negative.
        val wsSealed = openSealedCandidate(wsCandidateDir, wsDigest, requireOfficial = true)
        verifyPreviousConsumer(wsRoot, jdk27)
        val wsJar = wsSealed.repositoryRoot.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.jar")
        val e9Dir = Files.createDirectories(workRoot.resolve("e9 käse probe"))
        val nativeConsumerSrc = e9Dir.resolve("NativeProbe.java")
        Files.writeString(
            nativeConsumerSrc,
            """
            import io.github.izuloom.korda.workspace.FixtureWorkspace;
            import java.nio.file.Files;
            import java.nio.file.Path;

            /** Standalone Native Image probe for E9 runtime state and resource checks. */
            public final class NativeProbe {
                /** Entry point verifying library call, runtime config file, and classpath resource. */
                public static void main(String[] args) throws Exception {
                    String digest = FixtureWorkspace.sha256("abc");
                    if (!"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".equals(digest)) {
                        throw new AssertionError("Wrong digest: " + digest);
                    }
                    String trust = Files.readString(Path.of(args[0])).trim();
                    String meta = FixtureWorkspace.readBundledMarker();
                    System.out.println("NATIVE_OK:" + trust + ":" + meta);
                }
            }
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        val trustV1 = Files.writeString(e9Dir.resolve("trust-v1.txt"), "root-alpha\n")
        val trustV2 = Files.writeString(e9Dir.resolve("trust-v2.txt"), "root-beta\n")
        val nativeOut1 = runIsolatedNativeImageConsumer(
            graalHome = graal25,
            compileClasspath = listOf(wsJar),
            javaSources = listOf(nativeConsumerSrc.toFile()),
            mainClass = "NativeProbe",
            floor = 25,
            workRoot = e9Dir,
            runArgs = listOf(trustV1.toAbsolutePath().toString()),
        )
        assertTrue("NATIVE_OK:root-alpha:korda-workspace-v1" in nativeOut1.output, nativeOut1.output)

        // Move the compiled native executable to a second directory with spaces & non-ASCII and verify updated runtime trust!
        val movedDir = Files.createDirectories(workRoot.resolve("moved käse bin"))
        val origExe = e9Dir.resolve("probe")
        val movedExe = movedDir.resolve("probe-moved")
        Files.move(origExe, movedExe)
        val nativeOut2 = executeWithoutAmbientJdk(movedExe, movedDir, listOf(trustV2.toAbsolutePath().toString()))
        assertTrue("NATIVE_OK:root-beta:korda-workspace-v1" in nativeOut2.output, nativeOut2.output)

        // Strip required resource from a separate copy of the JAR -> negative Native Image MUST fail while original digest unchanged!
        val strippedJar = workRoot.resolve("workspace-stripped.jar")
        copyJarOmitting(wsJar, strippedJar, "META-INF/korda-workspace/marker.txt")
        val negDir = Files.createDirectories(workRoot.resolve("e9-negative"))
        val negOut = runIsolatedNativeImageConsumer(
            graalHome = graal25,
            compileClasspath = listOf(strippedJar),
            javaSources = listOf(nativeConsumerSrc.toFile()),
            mainClass = "NativeProbe",
            floor = 25,
            workRoot = negDir,
            runArgs = listOf(trustV1.toAbsolutePath().toString()),
            expectRunFailure = true,
        )
        assertTrue(negOut.exit != 0)
        // Original sealed candidate digest untouched after E9 negative run.
        openSealedCandidate(wsCandidateDir, wsDigest, requireOfficial = true)

        // Disposable GPG signing & readback verification (rehearseLibraryRelease).
        val wsSigned = signAndReadbackCandidate(wsSealed, Files.createDirectories(workRoot.resolve("ws-rehearsal")))
        assertEquals(wsDigest, wsSigned.candidateDigest)
        // Also execute the Gradle rehearseLibraryRelease task directly.
        runIsolatedGradle(
            wsRoot,
            workRoot.resolve("gradle-home-rehearsal"),
            workRoot.resolve("cache-rehearsal"),
            graal25,
            jdkPathList,
            listOf(
                ":workspace:rehearseLibraryRelease",
                "--rerun-tasks",
                "-PreleaseVersion=0.1.0",
                "-PcandidateIn=${wsCandidateDir.toAbsolutePath()}",
                "-PcandidateDigest=$wsDigest",
                "-PlaneOut=${workRoot.resolve("lane-out-rehearsal").toAbsolutePath()}",
            ),
        )

        // ------------------------------------------------------------------
        // Phase 2: Transitive local upstream (`workspace:0.1.0` -> `sandbox:0.1.0` -> source-free external consumer)
        // ------------------------------------------------------------------
        val upstreamInvFile = workRoot.resolve("local-upstream-inventory.json")
        writeSingleArtifactInventory(upstreamInvFile, "workspace", "0.1.0", wsSigned.readbackRepo, wsSealed.entries)

        val sbRoot = createSandboxFixtureProject(workRoot.resolve("fixture-sandbox"), wsSigned.readbackRepo, upstreamInvFile)
        runIsolatedGradle(
            sbRoot,
            sharedGradleHome,
            workRoot.resolve("cache-sb-before"),
            graal25,
            jdkPathList,
            listOf(
                ":sandbox:checkBoundaries", ":sandbox:check", ":sandbox:javadoc",
                "-PlocalUpstreamRepo=${wsSigned.readbackRepo.toAbsolutePath()}",
                "-PlocalUpstreamInventory=${upstreamInvFile.toAbsolutePath()}",
            ),
        )
        val sbCandidateDir = workRoot.resolve("sealed-sandbox-0.1.0")
        runIsolatedGradle(
            sbRoot,
            sharedGradleHome,
            workRoot.resolve("cache-sb-before"),
            graal25,
            jdkPathList,
            listOf(
                ":sandbox:stageMaven", "--rerun-tasks",
                "-PreleaseVersion=0.1.0",
                "-PcandidateOut=${sbCandidateDir.toAbsolutePath()}",
                "-PlocalUpstreamRepo=${wsSigned.readbackRepo.toAbsolutePath()}",
                "-PlocalUpstreamInventory=${upstreamInvFile.toAbsolutePath()}",
            ),
        )
        val sbDigest = (readStrictJsonFile(sbCandidateDir.resolve("commit.json"))["candidateDigest"] as String)
        println("E4 sandbox:0.1.0 candidate SHA-256 $sbDigest")
        val sbSealed = openSealedCandidate(sbCandidateDir, sbDigest, requireOfficial = true)

        // Consume `sandbox:0.1.0` from a source-free external consumer project (cold cache -> transitive `workspace:0.1.0`).
        // Delete `wsRoot` and `sbRoot` source trees first to prove ZERO producer source access!
        wsRoot.toFile().deleteRecursively()
        sbRoot.toFile().deleteRecursively()
        assertFalse(Files.exists(wsRoot))
        assertFalse(Files.exists(sbRoot))

        val extConsumerDir = Files.createDirectories(workRoot.resolve("source-free-consumer"))
        copyWrapperAndLicense(extConsumerDir)
        val extSrc = extConsumerDir.resolve("TransitiveSmoke.java")
        Files.writeString(
            extSrc,
            """
            import io.github.izuloom.korda.sandbox.FixtureSandbox;

            /** Source-free external consumer exercising transitive sandbox -> workspace resolution. */
            public final class TransitiveSmoke {
                /** Verifies transitive computation using workspace via sandbox. */
                public static void main(String[] args) {
                    String out = FixtureSandbox.taggedDigest("abc");
                    if (!"sandbox:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".equals(out)) {
                        throw new AssertionError("Unexpected transitive output: " + out);
                    }
                    System.out.println(out);
                }
            }
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        val upstreamInv = loadArtifactInventory(upstreamInvFile)
        // The public MXC baseline belongs only to the separate integration test below.
        val pubInv = loadArtifactInventory(publicInvFile).copy(artifacts = emptyMap())
        val combined = CombinedInventories(pubInv, upstreamInv, wsSigned.readbackRepo)
        val tempProj = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(extConsumerDir.toFile()).build()
        val homes = mapOf(25 to graal25, 27 to jdk27)
        val coldGradleHome = Files.createDirectories(workRoot.resolve("transitive-gradle-cold-home"))
        val mavenCache = workRoot.resolve("transitive-maven-cache")
        val sdk = workRoot.resolve("lane-out-consumers/maven/maven-dist/maven-distribution/apache-maven-3.10.2")

        /** Resolves the downstream Java application using only an authenticated Maven SDK and [cache]. */
        fun mavenProbe(lane: String, cache: Path, inputs: CombinedInventories = combined): ConsumerResolutionReport =
            runIsolatedMavenConsumer(
                tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
                listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve(lane)),
                inputs, warmReuseM2Cache = cache, verifiedMavenSdk = sdk,
            )

        // Compare both compile and runtime classpaths from three independent cold caches.
        val maven = mavenProbe("trans-maven", mavenCache)
        val gMod = runIsolatedGradleConsumer(
            tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
            listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-gmod")),
            combined, pomOnly = false, warmGradleUserHome = coldGradleHome,
        )
        val gPom = runIsolatedGradleConsumer(
            tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
            listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-gpom")),
            combined, pomOnly = true,
        )
        assertResolverParity(listOf(maven, gMod, gPom))
        assertTrue(gMod.tuples.any { it.artifact == "workspace" && it.origin == "LocalUpstream" })
        assertTrue(gMod.tuples.any { it.artifact == "sandbox" && it.origin == "Candidate" })

        // Fault 1: Delete upstream `workspace` JAR in an isolated copy -> MUST fail before consumer launch!
        val deletedCopy = workRoot.resolve("upstream-deleted")
        copyTree(wsSigned.readbackRepo, deletedCopy)
        Files.delete(deletedCopy.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.jar"))
        val deletedCombined = CombinedInventories(pubInv, upstreamInv, deletedCopy)
        val missing = runCatching { mavenProbe("trans-missing", mavenCache, deletedCombined) }.exceptionOrNull()
        assertTrue(missing?.message.orEmpty().contains("workspace-0.1.0.jar"), missing.toString())
        assertTrue(runCatching { verifyLocalInventoryFiles(deletedCopy, upstreamInv.artifacts.getValue("workspace"), "io.github.izuloom.korda") }.isFailure)
        assertTrue(runCatching {
            runIsolatedGradleConsumer(
                tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
                listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-del")),
                deletedCombined, pomOnly = false,
            )
        }.isFailure)

        // Fault 2: Tamper 1 byte of upstream `workspace` JAR in an isolated copy -> MUST fail!
        val tamperedCopy = workRoot.resolve("upstream-tampered")
        copyTree(wsSigned.readbackRepo, tamperedCopy)
        val tamperedWsJar = tamperedCopy.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.jar")
        val tb = Files.readAllBytes(tamperedWsJar)
        tb[tb.size - 1] = (tb[tb.size - 1].toInt() xor 0xFF).toByte()
        Files.write(tamperedWsJar, tb)
        assertTrue(runCatching { verifyLocalInventoryFiles(tamperedCopy, upstreamInv.artifacts.getValue("workspace"), "io.github.izuloom.korda") }.isFailure)

        // Fault 3: A modified inventory cannot legitimize the original bytes.
        val wrongCacheInv = ArtifactInventory(
            1,
            upstreamInv.source,
            mapOf(
                "workspace" to upstreamInv.artifacts.getValue("workspace").copy(
                    files = upstreamInv.artifacts.getValue("workspace").files.map { f ->
                        if (f.path.endsWith(".jar") && "-sources" !in f.path && "-javadoc" !in f.path) f.copy(sha256 = "f".repeat(64)) else f
                    },
                )
            ),
        )
        val wrongCacheCombined = CombinedInventories(pubInv, wrongCacheInv, wsSigned.readbackRepo)
        assertTrue(runCatching {
            runIsolatedGradleConsumer(
                tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
                listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-wrong-cache")),
                wrongCacheCombined, pomOnly = false,
            )
        }.isFailure)

        // Fault 4: Poison actual warm-cache entries, keeping the approved manifest and upstream unchanged.
        val artifactPath = "io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0"
        for (ext in listOf("jar", "pom")) {
            val cached = mavenCache.resolve("$artifactPath.$ext")
            val original = Files.readAllBytes(cached)
            try {
                Files.write(cached, tb)
                val mismatch = runCatching { mavenProbe("trans-corrupt-$ext", mavenCache) }.exceptionOrNull()
                assertTrue(mismatch?.message.orEmpty().contains("Tampered Maven cache"), mismatch.toString())
            } finally {
                Files.write(cached, original)
            }
        }
        val poisoned = coldGradleHome.resolve(
            "caches/modules-2/files-2.1/io.github.izuloom.korda/workspace/0.1.0/${"f".repeat(40)}/workspace-0.1.0.jar",
        )
        Files.createDirectories(poisoned.parent)
        Files.write(poisoned, tb, java.nio.file.StandardOpenOption.CREATE_NEW)
        try {
            val mismatch = runCatching {
                runIsolatedGradleConsumer(
                    tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
                    listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-poisoned")),
                    combined, pomOnly = false, warmGradleUserHome = coldGradleHome,
                )
            }.exceptionOrNull()
            assertTrue(mismatch?.message.orEmpty().contains("Tampered Gradle cache"), mismatch.toString())
        } finally {
            Files.delete(poisoned)
        }

        // Restore and re-verify with both new and previously populated caches.
        val mavenWarm = mavenProbe("trans-maven-warm", mavenCache)
        val mavenCold = mavenProbe("trans-maven-recovery", workRoot.resolve("recovery-maven-cache"))
        val warmRetry = runIsolatedGradleConsumer(
            tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
            listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-warm")),
            combined, pomOnly = false, warmGradleUserHome = coldGradleHome,
        )
        val coldRetry = runIsolatedGradleConsumer(
            tempProj, sbSealed, "io.github.izuloom.korda", "sandbox", "0.1.0", 25, homes,
            listOf(extSrc.toFile()), "TransitiveSmoke", Files.createDirectories(workRoot.resolve("trans-cold-retry")),
            combined, pomOnly = false,
        )
        assertResolverParity(listOf(gMod, gPom, warmRetry, coldRetry, mavenWarm, mavenCold))
        System.getenv("KORDA_BOOTSTRAP_OUT")?.let { destination ->
            val export = reserveExclusiveDirectory(Path.of(destination))
            copyTree(wsCandidateDir, export)
            openSealedCandidate(export, wsDigest)
                .requireIdentity("io.github.izuloom.korda", "workspace", "0.1.0", "native", sourceCommit)
        }
    }

    /**
     * E10 runs Maven's existing consumer binary separately from a fresh javac invocation. Only
     * the two negative controls put an intentionally changed fixture class ahead of the resolved
     * classpath. [root] supplies the Java fixture source and [jdk] supplies both tools.
     */
    private fun verifyPreviousConsumer(root: Path, jdk: File) {
        val maven = workRoot.resolve("lane-out-consumers/maven/maven-consumer")
        val classes = maven.resolve("target/classes")
        val client = maven.resolve("src/main/java/consumer/WorkspaceConsumer.java")
        val runtime = Files.readString(maven.resolve("runtime-classpath.txt")).trim()
        val original = Files.readString(
            root.resolve("modules/workspace/src/main/java/io/github/izuloom/korda/workspace/FixtureWorkspace.java"),
        )
        val scratch = Files.createDirectory(workRoot.resolve("e10"))
        val java = consumerTool(jdk, "java")
        val javac = listOf(consumerTool(jdk, "javac"), "--release", "25", "-encoding", "UTF-8")
        val compiled = Files.createDirectory(scratch.resolve("recompiled"))
        consumerProcess(scratch.toFile(), javac + listOf("-cp", runtime, "-d", compiled.toString(), client.toString()))
        for (binary in listOf(classes, compiled)) {
            val command = listOf(java, "-cp", consumerClasspath(binary, runtime), "consumer.WorkspaceConsumer")
            assertTrue("JAVA_CONSUMER_OK:" in consumerProcess(scratch.toFile(), command).output)
        }
        for ((failure, changed) in mapOf(
            "NoSuchMethodError" to original.replace("String sha256(", "String renamed("),
            "Hash mismatch" to original.replace("getInstance(\"SHA-256\")", "getInstance(\"SHA-512\")"),
        )) {
            val mutant = Files.createDirectory(scratch.resolve(failure))
            val source = Files.writeString(mutant.resolve("FixtureWorkspace.java"), changed)
            consumerProcess(scratch.toFile(), javac + listOf("-d", mutant.toString(), source.toString()))
            val command = listOf(java, "-cp", consumerClasspath(classes, mutant, runtime), "consumer.WorkspaceConsumer")
            val result = consumerProcess(scratch.toFile(), command, expected = null)
            assertTrue(result.exit != 0 && failure in result.output, result.output)
        }
    }

    /**
     * Phase 3 & 4 of E4 joint verification:
     * - Real public `io.github.izuloom.korda:mxc:0.2.0` Maven Central resolution and execution on
     *   JVM 25, JDK 27, and GraalVM Native Image.
     * - BOM (`platform`) staging check (POM + `.module` only, zero JARs) and sealed alignment check.
     */
    @Test
    fun e4MxcCentralIntegrationAndBomPlatform() {
        val (jdk27, graal25) = jdkPaths()
        val jdkPathList = listOf(jdk27.absolutePath, graal25.absolutePath).joinToString(",")
        val sharedGradleHome = Files.createDirectories(workRoot.resolve("gradle-home-mxc-bom"))

        // ------------------------------------------------------------------
        // Phase 3: Real `io.github.izuloom.korda:mxc:0.2.0` Central integration (JVM 25, JDK 27, Native Image)
        // ------------------------------------------------------------------
        val mxcConsumerRoot = Files.createDirectories(workRoot.resolve("mxc-central-integration"))
        copyWrapperAndLicense(mxcConsumerRoot)
        Files.writeString(
            mxcConsumerRoot.resolve("settings.gradle.kts"),
            """
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { mavenCentral() }
            }
            rootProject.name = "mxc-integration-probe"
            """.trimIndent() + "\n",
        )
        val mxcCpOut = mxcConsumerRoot.resolve("mxc-cp.txt")
        Files.writeString(
            mxcConsumerRoot.resolve("build.gradle.kts"),
            """
            import java.io.File
            import java.security.MessageDigest
            import java.util.HexFormat
            plugins { java }
            dependencies {
                implementation("io.github.izuloom.korda:mxc:0.2.0")
            }
            tasks.withType<JavaCompile>().configureEach {
                options.release.set(25)
                options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
            }
            tasks.register("verifyMxcCentral") {
                dependsOn(tasks.classes)
                doLast {
                    val jars = configurations.runtimeClasspath.get().resolve()
                    val mxcJar = jars.single { it.name == "mxc-0.2.0.jar" }
                    val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mxcJar.readBytes()))
                    check(sha == "f49b639cda41d3bf7cc335a08733bd819bb72e0c8c37274c084b3aec7d34d6e7") { "Unexpected mxc:0.2.0 SHA-256: ${'$'}sha" }
                    file("${mxcCpOut.toAbsolutePath().toString().replace("\\", "\\\\")}").writeText(jars.joinToString(File.pathSeparator) { it.absolutePath })
                }
            }
            """.trimIndent() + "\n",
        )
        val mxcProbeJava = Files.createDirectories(mxcConsumerRoot.resolve("src/main/java/probe")).resolve("MxcCentralProbe.java")
        Files.writeString(
            mxcProbeJava,
            """
            package probe;

            import io.github.izuloom.korda.mxc.Mxc;
            import io.github.izuloom.korda.mxc.config.ContainerRequest;

            /** Verifies real Maven Central resolution and execution of io.github.izuloom.korda:mxc:0.2.0. */
            public final class MxcCentralProbe {
                /** Invokes MXC typed request and runtime API on JVM 25, JDK 27 and Native Image. */
                public static void main(String[] args) {
                    var req = ContainerRequest.builder("/usr/bin/printf mxc").timeoutMillis(0).build();
                    if (!req.toJson().contains("/usr/bin/printf mxc")) {
                        throw new AssertionError("Unexpected MXC request JSON: " + req.toJson());
                    }
                    try (Mxc client = Mxc.create()) {
                        var info = client.runtimeInfo();
                        if (!"0.2.0".equals(info.sdkVersion())) {
                            throw new AssertionError("Expected MXC 0.2.0, saw " + info.sdkVersion());
                        }
                        client.platformSupport();
                        client.availableBackends();
                        System.out.println("MXC_CENTRAL_OK:" + info.sdkVersion() + ":" + info.runtimeId() + ":native=" + info.nativeImage());
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        runIsolatedGradle(
            mxcConsumerRoot,
            workRoot.resolve("gradle-home-mxc"),
            workRoot.resolve("cache-mxc"),
            graal25,
            jdkPathList,
            listOf("verifyMxcCentral"),
        )
        // MXC strictly enforces private cache ancestor permissions (no group-writable non-sticky ancestors).
        val mxcPrivateCache = Files.createDirectories(workRoot.resolve("mxc-private-cache"))
        runCatching {
            Files.setPosixFilePermissions(
                mxcPrivateCache,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
            )
        }
        val mxcEnv = mapOf(
            "XDG_CACHE_HOME" to mxcPrivateCache.toAbsolutePath().toString(),
            "TMPDIR" to mxcPrivateCache.toAbsolutePath().toString(),
        )
        val mxcJars = Files.readString(mxcCpOut, StandardCharsets.UTF_8).split(File.pathSeparator).map(Path::of)
        val mxcRunCp = (listOf(mxcConsumerRoot.resolve("build/classes/java/main")) + mxcJars).joinToString(File.pathSeparator)
        for (jdk in listOf(graal25, jdk27)) {
            val out = consumerProcess(
                mxcConsumerRoot.toFile(),
                listOf(
                    consumerTool(jdk, "java"),
                    "--enable-native-access=ALL-UNNAMED",
                    "-Djava.io.tmpdir=${mxcPrivateCache.toAbsolutePath()}",
                    "-ea",
                    "-cp",
                    mxcRunCp,
                    "probe.MxcCentralProbe",
                ),
                environment = mxcEnv,
            )
            assertTrue("MXC_CENTRAL_OK:0.2.0:" in out.output && ":native=false" in out.output, out.output)
        }
        val mxcNative = runIsolatedNativeImageConsumer(
            graalHome = graal25,
            compileClasspath = mxcJars,
            javaSources = listOf(mxcProbeJava.toFile()),
            mainClass = "probe.MxcCentralProbe",
            floor = 25,
            workRoot = Files.createDirectories(workRoot.resolve("mxc-native-probe")),
            extraEnv = mxcEnv,
            extraBuildArgs = listOf("--enable-native-access=ALL-UNNAMED"),
        )
        assertTrue("MXC_CENTRAL_OK:0.2.0:" in mxcNative.output && ":native=true" in mxcNative.output, mxcNative.output)

        // ------------------------------------------------------------------
        // Phase 4: BOM (`platform`) staging check (POM + .module only, zero JARs)
        // ------------------------------------------------------------------
        val bomRoot = createBomFixtureProject(workRoot.resolve("fixture-bom"))
        val bomCandidateDir = workRoot.resolve("sealed-bom-0.1.0")
        runIsolatedGradle(
            bomRoot,
            sharedGradleHome,
            workRoot.resolve("cache-bom"),
            graal25,
            jdkPathList,
            listOf(":bom:checkBoundaries", ":bom:check", ":bom:javadoc"),
        )
        runIsolatedGradle(
            bomRoot,
            sharedGradleHome,
            workRoot.resolve("cache-bom"),
            graal25,
            jdkPathList,
            listOf(":bom:stageMaven", "--rerun-tasks", "-PreleaseVersion=0.1.0", "-PcandidateOut=${bomCandidateDir.toAbsolutePath()}"),
        )
        val bomDigest = readStrictJsonFile(bomCandidateDir.resolve("commit.json"))["candidateDigest"] as String
        println("E4 bom:0.1.0 candidate SHA-256 $bomDigest")
        val bomSealed = openSealedCandidate(bomCandidateDir, bomDigest, requireOfficial = true)
        assertEquals(2, bomSealed.entries.size)
        assertTrue(bomSealed.entries.none { it.path.endsWith(".jar") })
        runIsolatedGradle(
            bomRoot,
            workRoot.resolve("gradle-home-bom-reader"),
            workRoot.resolve("cache-bom-reader"),
            graal25,
            jdkPathList,
            listOf(
                ":bom:alignmentTest", "--rerun-tasks",
                "-PreleaseVersion=0.1.0",
                "-PcandidateIn=${bomCandidateDir.toAbsolutePath()}",
                "-PcandidateDigest=$bomDigest",
                "-PlaneOut=${workRoot.resolve("lane-bom-alignment")}",
            ),
        )
    }

    /** Creates a private included build so that parallel readers never share project outputs. */
    private fun createIsolatedBuildLogicCopy(root: Path): String {
        val dst = Files.createDirectories(root.resolve("build-logic"))
        Files.copy(repoRoot.resolve("build-logic/build.gradle.kts"), dst.resolve("build.gradle.kts"), StandardCopyOption.REPLACE_EXISTING)
        Files.copy(repoRoot.resolve("build-logic/settings.gradle.kts"), dst.resolve("settings.gradle.kts"), StandardCopyOption.REPLACE_EXISTING)
        copyTree(repoRoot.resolve("build-logic/src/main"), dst.resolve("src/main"))
        copyTree(repoRoot.resolve("build-logic/src/audit"), dst.resolve("src/audit"))
        Files.createDirectories(root.resolve("gradle"))
        Files.copy(repoRoot.resolve("gradle/libs.versions.toml"), root.resolve("gradle/libs.versions.toml"), StandardCopyOption.REPLACE_EXISTING)
        return dst.toAbsolutePath().toString().replace("\\", "\\\\")
    }

    /** Installs reviewed test dependencies and, for the downstream module, locks the readback GAV. */
    private fun copyVerificationInputs(module: Path, downstream: Boolean = false) {
        val fixture = repoRoot.resolve("build-logic/src/test/resources/e4-fixture")
        val pins = Files.readString(fixture.resolve("gradle.lockfile"))
        val locked = if (downstream) {
            pins.replace(
                "empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor",
                "io.github.izuloom.korda:workspace:0.1.0=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath\n" +
                    "empty=annotationProcessor,testAnnotationProcessor",
            )
        } else pins
        Files.writeString(module.resolve("gradle.lockfile"), locked)
        Files.copy(fixture.resolve("dependency-verification.json"), module.resolve("dependency-verification.json"))
    }

    /** Creates a Java-only fixture with separate external Java consumer and integration applications. */
    private fun createWorkspaceFixtureProject(root: Path): Path {
        Files.createDirectories(root.resolve("modules/workspace/src/main/java/io/github/izuloom/korda/workspace"))
        Files.createDirectories(root.resolve("modules/workspace/src/main/resources/META-INF/korda-workspace"))
        Files.createDirectories(root.resolve("modules/workspace/src/main/resources/META-INF/native-image/io.github.izuloom.korda/workspace"))
        Files.createDirectories(root.resolve("modules/workspace/src/test/java/io/github/izuloom/korda/workspace"))
        Files.createDirectories(root.resolve("modules/workspace/src/test/resources/contracts"))
        Files.createDirectories(root.resolve("modules/workspace/src/consumerTest/java/consumer"))
        Files.createDirectories(root.resolve("modules/workspace/src/integrationTest/java/consumer"))
        copyWrapperAndLicense(root)
        copyVerificationInputs(root.resolve("modules/workspace"))

        val buildLogicPath = createIsolatedBuildLogicCopy(root)
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            """
            pluginManagement {
                includeBuild("$buildLogicPath")
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { mavenCentral() }
            }
            rootProject.name = "e4-bootstrap-workspace"
            include(":workspace")
            project(":workspace").projectDir = file("modules/workspace")
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/workspace/build.gradle.kts"),
            """
            plugins {
                id("korda.library")
            }
            kordaLibrary {
                consumerMainClass = "consumer.WorkspaceConsumer"
                integrationMainClass = "consumer.WorkspaceIntegration"
                nativeMainClass = "consumer.WorkspaceConsumer"
            }
            dependencies {
                testImplementation(platform(libs.junit.bom))
                testImplementation(libs.junit.jupiter)
                testRuntimeOnly(libs.junit.launcher)
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/workspace/src/main/resources/META-INF/korda-workspace/marker.txt"),
            "korda-workspace-v1\n",
        )
        Files.writeString(
            root.resolve("modules/workspace/src/main/resources/META-INF/native-image/io.github.izuloom.korda/workspace/reachability-metadata.json"),
            """{"resources":[{"glob":"META-INF/korda-workspace/marker.txt"}]}""" + "\n",
        )
        Files.copy(
            repoRoot.resolve("build-logic/src/test/resources/e4-fixture/contracts/abi-baseline.abi"),
            root.resolve("modules/workspace/src/test/resources/contracts/abi-baseline.abi"),
        )
        Files.copy(
            repoRoot.resolve("build-logic/src/test/resources/e4-fixture/contracts/workspace-vectors.json"),
            root.resolve("modules/workspace/src/test/resources/contracts/workspace-vectors.json"),
            StandardCopyOption.REPLACE_EXISTING,
        )
        Files.writeString(
            root.resolve("modules/workspace/src/main/java/io/github/izuloom/korda/workspace/FixtureWorkspace.java"),
            """
            package io.github.izuloom.korda.workspace;

            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.security.MessageDigest;
            import java.security.NoSuchAlgorithmException;
            import java.util.HexFormat;
            import java.util.Objects;

            /**
             * Controlled bootstrap fixture verifying shared Korda Java 27/25 library conventions.
             * {@snippet file="consumer/WorkspaceConsumer.java"}
             */
            public final class FixtureWorkspace {
                /** Prevents instantiation of this stateless utility class. */
                private FixtureWorkspace() {}

                /**
                 * Computes the lowercase UTF-8 SHA-256 hex digest of the supplied non-empty input.
                 *
                 * @param value non-null, non-empty relative payload without traversal segments
                 * @return lowercase 64-character SHA-256 hex string
                 * @throws NullPointerException if {@code value} is null
                 * @throws IllegalArgumentException if {@code value} is empty or contains {@code ..}
                 */
                public static String sha256(String value) {
                    Objects.requireNonNull(value, "value");
                    if (value.isEmpty() || value.contains("..")) {
                        throw new IllegalArgumentException("Invalid workspace input");
                    }
                    try {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
                    } catch (NoSuchAlgorithmException ex) {
                        throw new IllegalStateException("SHA-256 unavailable", ex);
                    }
                }

                /**
                 * Reads the bundled Native Image reachability marker from this library's classpath.
                 *
                 * @return trimmed marker string
                 * @throws IOException if the marker resource is missing or unreadable
                 */
                public static String readBundledMarker() throws IOException {
                    try (InputStream in = FixtureWorkspace.class.getResourceAsStream("/META-INF/korda-workspace/marker.txt")) {
                        if (in == null) {
                            throw new IOException("Missing bundled resource META-INF/korda-workspace/marker.txt");
                        }
                        return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/workspace/src/test/java/io/github/izuloom/korda/workspace/FixtureWorkspaceContractTest.java"),
            """
            package io.github.izuloom.korda.workspace;

            import static org.junit.jupiter.api.Assertions.assertEquals;
            import static org.junit.jupiter.api.Assertions.assertThrows;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            import java.io.IOException;
            import java.nio.charset.StandardCharsets;
            import org.junit.jupiter.api.Test;

            /** Executes E3 contract vectors against {@link FixtureWorkspace} on both floor and JDK 27. */
            final class FixtureWorkspaceContractTest {
                /** Verifies E3-POS-01, E3-NEG-01, E3-NEG-02, null rejection and resource marker loading. */
                @Test
                void verifiesContractVectors() throws IOException {
                    try (var in = getClass().getResourceAsStream("/contracts/workspace-vectors.json")) {
                        assertTrue(in != null, "Missing E3 contract vectors resource");
                        String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        assertTrue(json.contains("E3-POS-01"));
                    }
                    assertEquals(
                            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                            FixtureWorkspace.sha256("abc"));
                    assertThrows(NullPointerException.class, () -> FixtureWorkspace.sha256(null));
                    assertThrows(IllegalArgumentException.class, () -> FixtureWorkspace.sha256(""));
                    assertThrows(IllegalArgumentException.class, () -> FixtureWorkspace.sha256("../escape"));
                    assertEquals("korda-workspace-v1", FixtureWorkspace.readBundledMarker());
                }
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/workspace/src/consumerTest/java/consumer/WorkspaceConsumer.java"),
            """
            package consumer;

            import io.github.izuloom.korda.workspace.FixtureWorkspace;

            /** Independent Java consumer invoked from Maven, Gradle-module and Gradle-POM builds. */
            public final class WorkspaceConsumer {
                /** Prevents instantiation. */
                private WorkspaceConsumer() {}

                /**
                 * Verifies public API behavior from an isolated consumer classpath.
                 *
                 * @param args unused CLI arguments
                 * @throws Exception if verification fails
                 */
                public static void main(String[] args) throws Exception {
                    String hash = FixtureWorkspace.sha256("abc");
                    if (!"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".equals(hash)) {
                        throw new AssertionError("Hash mismatch: " + hash);
                    }
                    if (!"korda-workspace-v1".equals(FixtureWorkspace.readBundledMarker())) {
                        throw new AssertionError("Marker mismatch");
                    }
                    System.out.println("JAVA_CONSUMER_OK:" + hash);
                }
            }
            """.trimIndent() + "\n",
        )
        val examples = Files.createDirectories(root.resolve("modules/workspace/src/consumerTest/examples/java/consumer"))
        Files.copy(
            root.resolve("modules/workspace/src/consumerTest/java/consumer/WorkspaceConsumer.java"),
            examples.resolve("WorkspaceConsumer.java"),
        )
        Files.writeString(
            root.resolve("modules/workspace/src/integrationTest/java/consumer/WorkspaceIntegration.java"),
            """
            package consumer;

            import io.github.izuloom.korda.workspace.FixtureWorkspace;
            import java.io.IOException;

            /** Exercises packaged resources and API validation from a separate application. */
            public final class WorkspaceIntegration {
                /**
                 * Reads the resource from the resolved JAR and verifies that it survives a rejected call.
                 * @param args unused command-line arguments
                 * @throws IOException if the published resource cannot be read
                 * @throws AssertionError if validation or resource lookup differs from the contract
                 */
                public static void main(String[] args) throws IOException {
                    try {
                        FixtureWorkspace.sha256("../escape");
                        throw new AssertionError("Traversal was accepted");
                    } catch (IllegalArgumentException expected) {
                        if (!"korda-workspace-v1".equals(FixtureWorkspace.readBundledMarker())) {
                            throw new AssertionError("Integration marker mismatch");
                        }
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        return root
    }

    /** Creates a Java downstream module resolving workspace exclusively from the verified readback. */
    private fun createSandboxFixtureProject(root: Path, upstreamRepo: Path, upstreamInv: Path): Path {
        Files.createDirectories(root.resolve("modules/sandbox/src/main/java/io/github/izuloom/korda/sandbox"))
        Files.createDirectories(root.resolve("modules/sandbox/src/test/java/io/github/izuloom/korda/sandbox"))
        copyWrapperAndLicense(root)
        copyVerificationInputs(root.resolve("modules/sandbox"), downstream = true)

        val buildLogicPath = createIsolatedBuildLogicCopy(root)
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            """
            pluginManagement {
                includeBuild("$buildLogicPath")
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    exclusiveContent {
                        forRepository {
                            maven {
                                name = "LocalUpstream"
                                url = uri("${upstreamRepo.toUri()}")
                            }
                        }
                        filter { includeModule("io.github.izuloom.korda", "workspace") }
                    }
                    mavenCentral()
                }
            }
            rootProject.name = "e4-bootstrap-sandbox"
            include(":sandbox")
            project(":sandbox").projectDir = file("modules/sandbox")
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/sandbox/build.gradle.kts"),
            """
            plugins { id("korda.library") }
            dependencies {
                api("io.github.izuloom.korda:workspace:0.1.0")
                testImplementation(platform(libs.junit.bom))
                testImplementation(libs.junit.jupiter)
                testRuntimeOnly(libs.junit.launcher)
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/sandbox/src/main/java/io/github/izuloom/korda/sandbox/FixtureSandbox.java"),
            """
            package io.github.izuloom.korda.sandbox;

            import io.github.izuloom.korda.workspace.FixtureWorkspace;

            /** Downstream fixture depending exclusively on a signed local readback of workspace:0.1.0. */
            public final class FixtureSandbox {
                /** Prevents instantiation. */
                private FixtureSandbox() {}

                /**
                 * Delegates hashing to the published upstream workspace coordinate and tags the result.
                 *
                 * @param value non-null payload string
                 * @return prefixed SHA-256 digest
                 */
                public static String taggedDigest(String value) {
                    return "sandbox:" + FixtureWorkspace.sha256(value);
                }
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/sandbox/src/test/java/io/github/izuloom/korda/sandbox/FixtureSandboxTest.java"),
            """
            package io.github.izuloom.korda.sandbox;

            import static org.junit.jupiter.api.Assertions.assertEquals;
            import org.junit.jupiter.api.Test;

            /** Verifies downstream sandbox behavior against the readback workspace upstream. */
            final class FixtureSandboxTest {
                /** Verifies tagged digest delegates to workspace:0.1.0. */
                @Test
                void computesTaggedDigest() {
                    assertEquals(
                            "sandbox:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                            FixtureSandbox.taggedDigest("abc"));
                }
            }
            """.trimIndent() + "\n",
        )
        // Keep upstreamInv referenced so caller passes verified path.
        assertTrue(Files.isRegularFile(upstreamInv))
        return root
    }

    /** Creates a platform-only fixture whose constraints must not add runtime dependencies. */
    private fun createBomFixtureProject(root: Path): Path {
        Files.createDirectories(root.resolve("modules/bom"))
        copyWrapperAndLicense(root)
        val buildLogicPath = createIsolatedBuildLogicCopy(root)
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            """
            pluginManagement {
                includeBuild("$buildLogicPath")
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { mavenCentral() }
            }
            rootProject.name = "e4-bootstrap-bom"
            include(":bom")
            project(":bom").projectDir = file("modules/bom")
            """.trimIndent() + "\n",
        )
        Files.writeString(
            root.resolve("modules/bom/build.gradle.kts"),
            """
            plugins { id("korda.library") }
            dependencies {
                constraints {
                    api("io.github.izuloom.korda:execution-api:0.1.0")
                    api("io.github.izuloom.korda:workspace:0.1.0")
                }
            }
            """.trimIndent() + "\n",
        )
        return root
    }

    /** Hashes the files in [repoRootDir] into a local inventory for the downstream build. */
    private fun writeSingleArtifactInventory(
        target: Path,
        id: String,
        version: String,
        repoRootDir: Path,
        entries: List<CandidateFileEntry>,
    ) {
        val sortedFiles = entries.sortedWith { a, b -> compareUnsignedUtf8(a.path, b.path) }.map { e ->
            val (sz, sha) = streamHashRegularFile(repoRootDir.resolve(e.path))
            linkedMapOf<String, Any?>("path" to e.path, "bytes" to sz, "sha256" to sha)
        }
        val payload = linkedMapOf<String, Any?>(
            "schema" to 1,
            "source" to sourceCommit,
            "artifacts" to listOf(
                linkedMapOf<String, Any?>(
                    "id" to id,
                    "version" to version,
                    "abiSha256" to "",
                    "files" to sortedFiles,
                )
            ),
        )
        Files.write(target, encodeCanonicalJson(payload, sortMapKeys = false))
    }

    /** Writes a damaged copy of [src] without [omitEntry], leaving the original candidate sealed. */
    private fun copyJarOmitting(src: Path, dst: Path, omitEntry: String) {
        java.util.zip.ZipFile(src.toFile()).use { input ->
            java.util.zip.ZipOutputStream(Files.newOutputStream(dst)).use { output ->
                for (entry in input.entries().toList()) {
                    if (entry.name == omitEntry) continue
                    output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                    if (!entry.isDirectory) input.getInputStream(entry).use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
        }
    }

    /** Copies a test tree into an independent writable location for one reader or negative control. */
    private fun copyTree(src: Path, dst: Path) {
        Files.walk(src).use { stream ->
            stream.forEach { p ->
                val target = dst.resolve(src.relativize(p))
                if (Files.isDirectory(p)) Files.createDirectories(target) else {
                    Files.createDirectories(target.parent)
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
