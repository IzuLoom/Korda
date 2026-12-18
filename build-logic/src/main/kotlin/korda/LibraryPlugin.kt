package korda

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.dsl.LockMode
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.JavaPlatformExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.tasks.testing.Test
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Optional module-local configuration for Korda library consumer and compatibility fixtures. */
open class KordaLibraryExtension {
    /** Fully qualified main class compiled and executed in standalone Maven/Gradle consumers. */
    var consumerMainClass: String? = null

    /** Java application under src/integrationTest/java exercising the complete acceptance closure. */
    var integrationMainClass: String? = null

    /** Fully qualified main class compiled and executed in GraalVM Native Image consumers. */
    var nativeMainClass: String? = null

    /** Optional disabled-profile main class for spring-native AOT Native Image verification (DEV-NATIVE). */
    var nativeDisabledMainClass: String? = null

    /** Optional negative Native Image main class for junit-native missing-method verification (R15). */
    var nativeNegativeMainClass: String? = null

    /** Optional exported package allowlist for ABI and leakage checks. */
    var exportedPackages: Set<String>? = null
}

/**
 * Shared Gradle convention plugin (`korda.library`) for all H1 headless Java libraries, Gradle
 * plugins and BOM platforms. Enforces ENG-01 boundaries, JDK 27 compilation with catalog release
 * floor, strict dependency locking, reproducible archives, Javadoc auditing, stage-once sealing,
 * and isolated reader task graphs.
 */
class LibraryPlugin : Plugin<Project> {
    /** Applies the shared headless library conventions to [project] without altering MXC. */
    override fun apply(project: Project) {
        enforceJavaOnly(project)
        val ext = project.extensions.create("kordaLibrary", KordaLibraryExtension::class.java)
        val catalogPath = project.providers.gradleProperty("kordaCatalogFile").orNull?.let(Path::of)
            ?: project.rootProject.file("gradle/korda-library-catalog.json").toPath()
        val publicInvPath = project.providers.gradleProperty("kordaPublicInventoryFile").orNull?.let(Path::of)
            ?: project.rootProject.file("gradle/korda-public-inventory.json").toPath()
        val catalog = loadLibraryCatalog(catalogPath)
        val spec = catalog.artifacts[project.name]
            ?: throw IllegalArgumentException("Project :${project.name} is not registered in ${catalogPath}")

        project.group = catalog.group
        val releaseVersionProp = project.providers.gradleProperty("releaseVersion").orNull
        val sealedMode = project.providers.gradleProperty("candidateIn").isPresent
        val officialStage = project.providers.gradleProperty("candidateOut").isPresent
        require(!sealedMode || !officialStage) { "A sealed reader cannot stage a second candidate" }
        if (sealedMode || officialStage || releaseVersionProp != null) {
            require(releaseVersionProp != null && semverPattern.matches(releaseVersionProp)) {
                "A sealed reader or producer requires immutable -PreleaseVersion=MAJOR.MINOR.PATCH"
            }
        }
        // Resolve the disposable version before Gradle derives POM, module and archive names.
        project.version = releaseVersionProp ?: "0.1.0"

        // Strict dependency locking for all library configurations; MXC is untouched.
        project.dependencyLocking {
            lockAllConfigurations()
            lockMode.set(LockMode.STRICT)
        }

        val isPlatform = spec.profile == "platform"
        val isGradlePlugin = spec.profile == "gradle-host"
        val isAiJvm = spec.profile == "ai-jvm"
        val floor = spec.release

        installReaderTaskGraphGuard(project)
        configureSealedOutput(project, sealedMode)

        if (isPlatform) {
            configurePlatformModule(project, catalog, spec, publicInvPath, sealedMode)
        } else {
            configureJavaModule(project, ext, catalog, spec, requireNotNull(floor), isGradlePlugin, isAiJvm, publicInvPath, sealedMode)
        }
    }

    /** Registers Java producer tasks for [spec] and external readers using only sealed publications. */
    private fun configureJavaModule(
        project: Project,
        ext: KordaLibraryExtension,
        catalog: LibraryCatalog,
        spec: LibraryArtifactSpec,
        floor: Int,
        isGradlePlugin: Boolean,
        isAiJvm: Boolean,
        publicInvPath: Path,
        sealedMode: Boolean,
    ) {
        project.plugins.apply("idea")
        project.plugins.apply(if (isGradlePlugin) "java-gradle-plugin" else "java-library")
        project.plugins.apply("maven-publish")

        val javaExt = project.extensions.getByType<JavaPluginExtension>()
        val toolchains = project.extensions.getByType<JavaToolchainService>()
        javaExt.toolchain.languageVersion.set(JavaLanguageVersion.of(27))
        javaExt.withSourcesJar()
        javaExt.withJavadocJar()

        project.tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.release.set(floor)
            options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Werror"))
        }

        // Reproducible archive order, normalized timestamps, and root LICENSE in every JAR.
        val rootLicense = project.rootProject.file("LICENSE")
        project.tasks.withType<AbstractArchiveTask>().configureEach {
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        project.tasks.named<Jar>("jar") {
            if (rootLicense.isFile) {
                from(rootLicense) { into("META-INF") }
            }
        }

        // Javadoc audit over all handwritten Java methods and constructors (including tests).
        val auditFile = project.providers.gradleProperty("kordaAuditFile").orNull?.let(::File)
            ?: project.rootProject.file("build-logic/src/audit/java/DocumentedMethods.java")
        val checkMethodDocs = project.tasks.register("checkMethodDocs", Exec::class.java) {
            group = "verification"
            description = "Audit every handwritten Java method and constructor for meaningful Javadoc."
            val srcDir = project.file("src")
            val launcher = toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(27)) }
            inputs.file(auditFile)
            inputs.files(project.fileTree(srcDir) { include("**/*.java") })
            doFirst {
                commandLine(launcher.get().executablePath.asFile.absolutePath, auditFile.absolutePath, srcDir.absolutePath)
            }
        }

        project.tasks.named<Javadoc>("javadoc") {
            dependsOn(checkMethodDocs)
            exclude("**/internal/**")
            // Package guides embed the same standalone Java sources exercised by checkExamples.
            val examples = project.file("src/consumerTest/examples/java")
            inputs.files(project.fileTree(examples) { include("**/*.java") })
                .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
            javadocTool.set(toolchains.javadocToolFor { languageVersion.set(JavaLanguageVersion.of(27)) })
            (options as StandardJavadocDocletOptions).apply {
                encoding = "UTF-8"
                charSet = "UTF-8"
                noTimestamp(true)
                addStringOption("-release", floor.toString())
                addStringOption("-snippet-path", examples.absolutePath)
                addBooleanOption("Xdoclint:all", true)
                addBooleanOption("Werror", true)
            }
        }

        // Test execution on JDK 27 plus dedicated floor JVM execution when floor < 27.
        project.tasks.named<Test>("test") {
            useJUnitPlatform()
            javaLauncher.set(toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(27)) })
            systemProperty("file.encoding", "UTF-8")
        }
        val testFloor = project.tasks.register("testFloor", Test::class.java) {
            group = "verification"
            description = "Run unit and contract tests on the catalog minimum Java release floor ($floor)."
            val testSet = javaExt.sourceSets.getByName("test")
            testClassesDirs = testSet.output.classesDirs
            classpath = testSet.runtimeClasspath
            useJUnitPlatform()
            javaLauncher.set(toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(floor)) })
            systemProperty("file.encoding", "UTF-8")
        }

        // Maven publication with Gradle Module Metadata ENABLED (5 payloads, or 6 with marker).
        if (!isGradlePlugin) {
            project.extensions.configure<PublishingExtension> {
                publications {
                    create("mavenJava", MavenPublication::class.java) {
                        from(project.components.getByName("java"))
                        configureKordaPom(project.name)
                    }
                }
            }
        } else {
            project.extensions.configure<PublishingExtension> {
                publications.withType(MavenPublication::class.java).configureEach {
                    configureKordaPom(project.name)
                }
            }
        }
        project.tasks.withType<GenerateModuleMetadata>().configureEach { enabled = true }

        val checkBoundaries = project.tasks.register("checkBoundaries") {
            group = "verification"
            description = "Enforce ENG-01 declaration, source-root, repository, closure, lock and floor boundaries."
            doLast {
                validateDeclaredBoundaries(project, catalog, spec.id, isPlatform = false)
                val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                val allowedKorda = verifyClosureAvailability(catalog, spec.id, inventories, includeAcceptanceRoots = false)
                val configs = listOfNotNull(
                    project.configurations.findByName("compileClasspath"),
                    project.configurations.findByName("runtimeClasspath"),
                    project.configurations.findByName("testCompileClasspath"),
                    project.configurations.findByName("testRuntimeClasspath"),
                    project.configurations.findByName("functionalTestCompileClasspath"),
                    project.configurations.findByName("functionalTestRuntimeClasspath"),
                )
                val verificationFile = project.file("dependency-verification.json").toPath()
                verifyResolvedConfigurations(spec.id, catalog, configs, allowedKorda, verificationFile, floor)
            }
        }
        project.tasks.named("compileJava") { dependsOn(checkBoundaries) }
        project.tasks.named("check") {
            dependsOn(checkBoundaries, checkMethodDocs, testFloor)
            if (isGradlePlugin) {
                dependsOn(project.tasks.matching { it.name == "validatePlugins" || it.name == "functionalTest" })
            }
        }

        // Single-stage REL-1 candidate materialization task.
        val pubName = if (isGradlePlugin) "pluginMaven" else "mavenJava"
        val stageMaven = project.tasks.register("stageMaven") {
            group = "publishing"
            description = "Stage the exact immutable Maven and Gradle module payloads once and seal REL-1 manifest."
            dependsOn("jar", "sourcesJar", "javadocJar", "generatePomFileFor${pubName.replaceFirstChar(Char::uppercase)}Publication",
                "generateMetadataFileFor${pubName.replaceFirstChar(Char::uppercase)}Publication")
            if (isGradlePlugin) {
                dependsOn(project.tasks.matching { it.name == "generatePomFileForReleaseVerificationPluginMarkerMavenPublication" })
            }
            outputs.upToDateWhen { false }
            doLast {
                val effectiveVersion = project.version.toString()
                val candidateOutProp = project.providers.gradleProperty("candidateOut").orNull
                val official = candidateOutProp != null
                val rawStage = Files.createTempDirectory(
                    project.layout.buildDirectory.dir("tmp/stage-raw").get().asFile.toPath().also { Files.createDirectories(it) },
                    "raw-",
                )
                try {
                    val groupPath = catalog.group.replace('.', '/')
                    val coordDir = Files.createDirectories(rawStage.resolve("$groupPath/${spec.id}/$effectiveVersion"))
                    val jarFile = project.tasks.named<Jar>("jar").get().archiveFile.get().asFile.toPath()
                    val sourcesFile = project.tasks.named<Jar>("sourcesJar").get().archiveFile.get().asFile.toPath()
                    val javadocFile = project.tasks.named<Jar>("javadocJar").get().archiveFile.get().asFile.toPath()
                    val pomTask = project.tasks.named<GenerateMavenPom>("generatePomFileFor${pubName.replaceFirstChar(Char::uppercase)}Publication").get()
                    val modTask = project.tasks.named<GenerateModuleMetadata>("generateMetadataFileFor${pubName.replaceFirstChar(Char::uppercase)}Publication").get()

                    // Verify bytecode floor on the staged main JAR before sealing.
                    inspectJarFloor(jarFile, floor)
                    inspectJarFloor(jarFile, 27)

                    Files.copy(jarFile, coordDir.resolve("${spec.id}-$effectiveVersion.jar"))
                    Files.copy(sourcesFile, coordDir.resolve("${spec.id}-$effectiveVersion-sources.jar"))
                    Files.copy(javadocFile, coordDir.resolve("${spec.id}-$effectiveVersion-javadoc.jar"))
                    Files.copy(pomTask.destination.toPath(), coordDir.resolve("${spec.id}-$effectiveVersion.pom"))
                    Files.copy(modTask.outputFile.get().asFile.toPath(), coordDir.resolve("${spec.id}-$effectiveVersion.module"))

                    if (isGradlePlugin) {
                        val markerTask = project.tasks.named<GenerateMavenPom>(
                            "generatePomFileForReleaseVerificationPluginMarkerMavenPublication"
                        ).get()
                        val markerDir = Files.createDirectories(
                            rawStage.resolve("io/github/izuloom/korda/release-verification/io.github.izuloom.korda.release-verification.gradle.plugin/$effectiveVersion")
                        )
                        Files.copy(
                            markerTask.destination.toPath(),
                            markerDir.resolve("io.github.izuloom.korda.release-verification.gradle.plugin-$effectiveVersion.pom"),
                        )
                    }

                    val targetOut = if (candidateOutProp != null) {
                        Path.of(candidateOutProp)
                    } else {
                        project.layout.buildDirectory.dir("disposable-stage/${spec.id}-${System.nanoTime()}").get().asFile.toPath().toAbsolutePath()
                    }
                    val commit = resolveGitCommit(project.rootDir.toPath())
                    val licenseBytes = if (rootLicense.isFile) rootLicense.readBytes() else "MIT".toByteArray(StandardCharsets.UTF_8)
                    val sealed = sealCandidate(
                        stagingRepo = rawStage,
                        candidateOut = targetOut,
                        group = catalog.group,
                        artifactId = spec.id,
                        version = effectiveVersion,
                        profile = spec.profile,
                        commit = commit,
                        expectedLicenseBytes = licenseBytes,
                        forbiddenMachinePaths = listOf(project.rootDir.absolutePath),
                        official = official,
                    )
                    if (!official) {
                        val pointer = project.layout.buildDirectory.file("disposable-stage/latest.txt").get().asFile.toPath()
                        Files.createDirectories(pointer.parent)
                        Files.writeString(pointer, "${sealed.root}\n${sealed.digest}\n$effectiveVersion\n", StandardCharsets.UTF_8)
                    }
                    project.logger.lifecycle("Sealed candidate ${sealed.releaseId} at ${sealed.root} digest=${sealed.digest}")
                } finally {
                    rawStage.toFile().deleteRecursively()
                }
            }
        }

        /** Restricts each external application to exactly the catalog closure it is verifying. */
        fun scopedInputs(acceptance: Boolean = false): CombinedInventories {
            val all = loadCombinedInventories(project, catalog.group, publicInvPath)
            val allowed = verifyClosureAvailability(catalog, spec.id, all, acceptance).keys
            return all.copy(
                publicInventory = all.publicInventory.copy(artifacts = all.publicInventory.artifacts.filterKeys { it in allowed }),
                localUpstreamInventory = all.localUpstreamInventory?.let { inventory ->
                    inventory.copy(artifacts = inventory.artifacts.filterKeys { it in allowed })
                },
            )
        }

        val extraRuntimeDeps = if (spec.profile == "junit-native") {
            listOf("org.junit.jupiter:junit-jupiter-engine:6.1.3")
        } else {
            emptyList()
        }

        /** Builds verified host system properties for gradle-host external integration and nativeTest drivers. */
        fun gradleHostProbeProps(
            candidate: SealedCandidate,
            inventories: CombinedInventories,
            laneDir: Path,
            candVer: String,
            homes: Map<Int, File>,
            graalHome: File?,
        ): Map<String, String> = buildMap {
            put("korda.candidate.repo", candidate.repositoryRoot.toAbsolutePath().toString())
            put("korda.candidate.dir", candidate.root.toAbsolutePath().toString())
            put("korda.candidate.digest", candidate.digest)
            put("korda.candidate.version", candVer)
            inventories.localUpstreamRepo?.let { put("korda.upstream.repo", it.toAbsolutePath().toString()) }
            project.providers.gradleProperty("localUpstreamInventory").orNull?.let { put("korda.upstream.inventory", it) }
            put("korda.wrapper.jar", project.rootProject.file("gradle/wrapper/gradle-wrapper.jar").absolutePath)
            put("korda.wrapper.properties", project.rootProject.file("gradle/wrapper/gradle-wrapper.properties").absolutePath)
            put("korda.gradle.user.home", project.gradle.gradleUserHomeDir.absolutePath)
            put("korda.lane.dir", laneDir.toAbsolutePath().toString())
            homes[21]?.let { put("korda.jdk.21", it.absolutePath) }
            homes[27]?.let { put("korda.jdk.27", it.absolutePath) }
            graalHome?.let { put("korda.graalvm.home", it.absolutePath) }
            inventories.lookup("release-verification")?.first?.version?.let { put("korda.release.version", it) }
            inventories.lookup("release-verification-junit")?.first?.version?.let { put("korda.junit.version", it) }
        }

        /** Compiles and runs the same Java application against three independent resolution modes. */
        fun runConsumers(candidate: SealedCandidate, laneDir: Path, version: String) {
            val inventories = scopedInputs()
            val sources = consumerSources(project, "src/consumerTest/java")
            val main = requireEntryPoint(ext.consumerMainClass, "consumerMainClass")
            val homes = discoverJdkHomes(project, floor)
            val maven = runIsolatedMavenConsumer(
                project, candidate, catalog.group, spec.id, version, floor, homes, sources, main,
                Files.createDirectories(laneDir.resolve("maven")), inventories,
                extraRuntimeDeps = extraRuntimeDeps,
            )
            val gradle = listOf(false, true).map { pomOnly ->
                runIsolatedGradleConsumer(
                    project, candidate, catalog.group, spec.id, version, floor, homes, sources, main,
                    Files.createDirectories(laneDir.resolve(if (pomOnly) "gradle-pom" else "gradle-mod")), inventories, pomOnly,
                    extraRuntimeDeps = extraRuntimeDeps,
                )
            }
            assertResolverParity(listOf(maven) + gradle)
        }

        val checkConsumers = project.tasks.register("checkConsumers") {
            group = "verification"
            description = "Compile and run external Java consumers using Maven and both Gradle metadata modes."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast { withVerifiedCandidate(project, catalog, spec, "consumers", ::runConsumers) }
        }

        val checkCompatibility = project.tasks.register("checkCompatibility") {
            group = "verification"
            description = "Verify staged JAR ABI, zero internal leakage, bytecode floor and compatibility fixtures."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate(project, catalog, spec, "compatibility") { candidate, laneDir, candVer ->
                    val mainJar = candidate.repositoryRoot.resolve(
                        "${catalog.group.replace('.', '/')}/${spec.id}/$candVer/${spec.id}-$candVer.jar"
                    )
                    inspectJarFloor(mainJar, floor)
                    inspectJarFloor(mainJar, 27)
                    val jdk27 = discoverJdkHomes(project, floor)[27] ?: error("JDK 27 toolchain is required for ABI checks")
                    val javap = File(consumerTool(jdk27, "javap"))
                    val snapshot = extractJarAbi(mainJar, javap, laneDir, ext.exportedPackages)
                    for (member in snapshot.members) {
                        require(".internal." !in member.declaration && "/internal/" !in member.descriptor) {
                            "Internal type leaked into public ABI: ${member.owner}.${member.member}"
                        }
                    }
                    val baselineFile = project.file("src/test/resources/contracts/abi-baseline.abi").toPath()
                    require(Files.isRegularFile(baselineFile)) { "Missing reviewed ABI baseline: $baselineFile" }
                    val expectedLines = Files.readAllLines(baselineFile, StandardCharsets.UTF_8)
                        .map { it.trim() }.filter { it.isNotEmpty() }
                    val parsed = parseNormalizedJavap(expectedLines)
                    val expectedNorm = expectedLines.joinToString("\n", postfix = "\n")
                    val expectedSnap = AbiSnapshot(
                        expectedNorm,
                        librarySha256(expectedNorm.toByteArray(StandardCharsets.UTF_8)),
                        parsed.second.size,
                        parsed.first,
                        parsed.second,
                    )
                    verifyAbiCompatibility(snapshot, expectedSnap)
                    Files.writeString(laneDir.resolve("measured.abi"), snapshot.normalizedText, StandardCharsets.UTF_8)
                }
            }
        }

        val checkExamples = project.tasks.register("checkExamples") {
            group = "verification"
            description = "Compile and execute standalone external examples against the sealed candidate."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate(project, catalog, spec, "examples") { candidate, laneDir, candVer ->
                    val sources = consumerSources(project, "src/consumerTest/examples/java", "src/consumerTest/java")
                    runIsolatedGradleConsumer(
                        project, candidate, catalog.group, spec.id, candVer, floor, discoverJdkHomes(project, floor),
                        sources, requireEntryPoint(ext.consumerMainClass, "consumerMainClass"),
                        Files.createDirectories(laneDir.resolve("examples-gradle")), scopedInputs(), pomOnly = false,
                        extraRuntimeDeps = extraRuntimeDeps,
                    )
                }
            }
        }

        val integrationTest = project.tasks.register("integrationTest") {
            group = "verification"
            description = "Run external integration checks against the sealed candidate."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate(project, catalog, spec, "integration") { candidate, laneDir, candVer ->
                    val inventories = scopedInputs(acceptance = true)
                    val sources = consumerSources(project, "src/integrationTest/java")
                    val roots = spec.acceptAlso.associateWith { id -> requireNotNull(inventories.lookup(id)).first.version }
                    val runtimeFloor = spec.acceptAlso.mapNotNull { catalog.artifacts[it]?.release }.plus(floor).max()
                    val homes = discoverJdkHomes(project, runtimeFloor)
                    val hostProps = if (isGradlePlugin) {
                        gradleHostProbeProps(candidate, inventories, laneDir, candVer, homes, graalHome = null)
                    } else {
                        emptyMap()
                    }
                    runIsolatedGradleConsumer(
                        project, candidate, catalog.group, spec.id, candVer, runtimeFloor, homes,
                        sources, requireEntryPoint(ext.integrationMainClass, "integrationMainClass"),
                        Files.createDirectories(laneDir.resolve("integration-gradle")), inventories, pomOnly = false,
                        acceptanceRoots = roots,
                        extraRuntimeDeps = extraRuntimeDeps,
                        probeSystemProperties = hostProps,
                    )
                }
            }
        }

        val profileTaskName = if (isAiJvm) "aiJvmTest" else "nativeTest"
        val profileTask = project.tasks.register(profileTaskName) {
            group = "verification"
            description = if (isAiJvm) "Run JVM-only AI runtime consumer verification." else "Compile and execute standalone GraalVM Native Image consumer."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate(project, catalog, spec, profileTaskName) { candidate, laneDir, candVer ->
                    when {
                        isAiJvm -> {
                            val sources = consumerSources(project, "src/consumerTest/java")
                            val main = requireEntryPoint(ext.consumerMainClass, "consumerMainClass")
                            runIsolatedGradleConsumer(
                                project, candidate, catalog.group, spec.id, candVer, floor, discoverJdkHomes(project, floor),
                                sources, main, Files.createDirectories(laneDir.resolve("resolve-profile")), scopedInputs(), pomOnly = false,
                            )
                        }
                        isGradlePlugin -> {
                            val inventories = scopedInputs(acceptance = true)
                            val sources = consumerSources(project, "src/consumerTest/native", "src/integrationTest/java")
                            val main = requireEntryPoint(
                                ext.nativeMainClass ?: ext.integrationMainClass,
                                "nativeMainClass or integrationMainClass",
                            )
                            val roots = spec.acceptAlso.associateWith { id -> requireNotNull(inventories.lookup(id)).first.version }
                            val runtimeFloor = spec.acceptAlso.mapNotNull { catalog.artifacts[it]?.release }.plus(floor).max()
                            val homes = discoverJdkHomes(project, runtimeFloor)
                            val graalHome = project.consumerJavaHome()
                            val hostProps = gradleHostProbeProps(candidate, inventories, laneDir, candVer, homes, graalHome)
                            runIsolatedGradleConsumer(
                                project, candidate, catalog.group, spec.id, candVer, runtimeFloor, homes,
                                sources, main, Files.createDirectories(laneDir.resolve("resolve-profile")), inventories, pomOnly = false,
                                acceptanceRoots = roots,
                                extraRuntimeDeps = listOf("org.junit.jupiter:junit-jupiter-engine:6.1.3"),
                                probeSystemProperties = hostProps,
                                probeJvmVersions = setOf(27),
                            )
                        }
                        spec.profile == "spring-native" -> {
                            val sources = consumerSources(project, "src/consumerTest/native", "src/consumerTest/java")
                            val enabledMain = requireEntryPoint(
                                ext.nativeMainClass ?: ext.consumerMainClass,
                                "nativeMainClass or consumerMainClass",
                            )
                            val disabledMain = ext.nativeDisabledMainClass ?: enabledMain
                            val resourceDirs = listOf(project.file("src/consumerTest/native/resources"))
                                .filter { it.isDirectory }
                                .map { it.toPath() }
                            val resolved = runIsolatedGradleConsumer(
                                project, candidate, catalog.group, spec.id, candVer, floor, discoverJdkHomes(project, floor),
                                sources, enabledMain, Files.createDirectories(laneDir.resolve("resolve-profile")), scopedInputs(), pomOnly = false,
                            )
                            val graalHome = project.consumerJavaHome()
                            val enabledArgs = if (ext.nativeDisabledMainClass == null) {
                                listOf("--korda.device.gateway.enabled=true")
                            } else {
                                emptyList()
                            }
                            val disabledArgs = if (ext.nativeDisabledMainClass == null) {
                                listOf("--korda.device.gateway.enabled=false")
                            } else {
                                emptyList()
                            }
                            runIsolatedSpringAotNativeImageConsumer(
                                graalHome, resolved.compileClasspath, sources, enabledMain, floor,
                                catalog.group, "${spec.id}-enabled",
                                Files.createDirectories(laneDir.resolve("native-enabled")),
                                aotArgs = enabledArgs,
                                runArgs = enabledArgs,
                                extraResourceDirs = resourceDirs,
                                runtimeClasspath = resolved.runtimeClasspath,
                            )
                            runIsolatedSpringAotNativeImageConsumer(
                                graalHome, resolved.compileClasspath, sources, disabledMain, floor,
                                catalog.group, "${spec.id}-disabled",
                                Files.createDirectories(laneDir.resolve("native-disabled")),
                                aotArgs = disabledArgs,
                                runArgs = disabledArgs,
                                extraResourceDirs = resourceDirs,
                                runtimeClasspath = resolved.runtimeClasspath,
                            )
                        }
                        else -> {
                            val sources = consumerSources(project, "src/consumerTest/native", "src/consumerTest/java")
                            val main = requireEntryPoint(
                                ext.nativeMainClass ?: ext.consumerMainClass,
                                "nativeMainClass or consumerMainClass",
                            )
                            val resourceDirs = listOf(project.file("src/consumerTest/native/resources"))
                                .filter { it.isDirectory }
                                .map { it.toPath() }
                            val resolved = runIsolatedGradleConsumer(
                                project, candidate, catalog.group, spec.id, candVer, floor, discoverJdkHomes(project, floor),
                                sources, main, Files.createDirectories(laneDir.resolve("resolve-profile")), scopedInputs(), pomOnly = false,
                                extraRuntimeDeps = extraRuntimeDeps,
                            )
                            runIsolatedNativeImageConsumer(
                                project.consumerJavaHome(), resolved.compileClasspath, sources, main, floor,
                                Files.createDirectories(laneDir.resolve("native-work")),
                                extraResourceDirs = resourceDirs,
                                runtimeClasspath = resolved.runtimeClasspath,
                            )
                            if (spec.profile == "junit-native") {
                                val negDir = project.file("src/consumerTest/nativeNegative")
                                val negMain = ext.nativeNegativeMainClass
                                if (negDir.isDirectory && !negMain.isNullOrBlank()) {
                                    val negSources = consumerSources(project, "src/consumerTest/nativeNegative")
                                    val negResources = listOf(project.file("src/consumerTest/nativeNegative/resources"))
                                        .filter { it.isDirectory }
                                        .map { it.toPath() }
                                    runIsolatedNativeImageConsumer(
                                        project.consumerJavaHome(), resolved.compileClasspath, negSources, negMain, floor,
                                        Files.createDirectories(laneDir.resolve("native-negative")),
                                        expectRunFailure = true,
                                        extraResourceDirs = negResources,
                                        runtimeClasspath = resolved.runtimeClasspath,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (spec.id == "harness-adk") {
            project.tasks.register("cloudSmoke") {
                group = "verification"
                description = "Protected cloud-provider smoke lane (requires explicit authorized credentials, never run in PRs)."
                doLast {
                    error("Protected :harness-adk:cloudSmoke requires an explicitly authorized promotion environment")
                }
            }
        }

        project.tasks.register("rehearseLibraryRelease") {
            group = "verification"
            description = "Sign the sealed candidate with a disposable key, verify signatures and run clean Maven/Gradle readback consumers."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate(project, catalog, spec, "rehearsal") { candidate, laneDir, candVer ->
                    val signed = signAndReadbackCandidate(candidate, laneDir)
                    runConsumers(candidate.copy(repositoryRoot = signed.readbackRepo), laneDir, candVer)
                }
            }
        }

        project.tasks.register("checkAll") {
            group = "verification"
            description = "Run all local pre-stage and disposable consumer checks for :${spec.id}."
            dependsOn(checkBoundaries, "check", "javadoc", stageMaven, checkConsumers, checkCompatibility, checkExamples, integrationTest, profileTask)
        }
    }

    /** Registers platform checks without applying a Java compiler or creating any code artifact. */
    private fun configurePlatformModule(
        project: Project,
        catalog: LibraryCatalog,
        spec: LibraryArtifactSpec,
        publicInvPath: Path,
        sealedMode: Boolean,
    ) {
        project.plugins.apply("java-platform")
        project.plugins.apply("jvm-toolchains")
        project.plugins.apply("maven-publish")
        project.extensions.getByType<JavaPlatformExtension>()

        project.extensions.configure<PublishingExtension> {
            publications {
                create("platform", MavenPublication::class.java) {
                    from(project.components.getByName("javaPlatform"))
                    configureKordaPom(project.name)
                }
            }
        }
        project.tasks.withType<GenerateModuleMetadata>().configureEach { enabled = true }

        val checkBoundaries = project.tasks.register("checkBoundaries") {
            group = "verification"
            description = "Verify BOM allowlist, sorted Korda-only constraints and absence of forced overrides."
            doLast { validateDeclaredBoundaries(project, catalog, spec.id, isPlatform = true) }
        }
        val checkTask = project.tasks.named("check") {
            dependsOn(checkBoundaries)
        }
        val javadocTask = project.tasks.register("javadoc") {
            group = "verification"
            description = "Verify BOM coordinate documentation against declared constraints."
            dependsOn("generatePomFileForPlatformPublication")
            doLast {
                val pom = project.tasks.named<GenerateMavenPom>("generatePomFileForPlatformPublication").get().destination.toPath()
                val text = Files.readString(pom, StandardCharsets.UTF_8)
                require("<packaging>pom</packaging>" in text && "<dependencyManagement>" in text) {
                    "Platform POM must declare pom packaging and dependencyManagement constraints"
                }
            }
        }
        val stageMaven = project.tasks.register("stageMaven") {
            group = "publishing"
            description = "Stage platform POM and Gradle module metadata only (zero JARs)."
            dependsOn("generatePomFileForPlatformPublication", "generateMetadataFileForPlatformPublication")
            outputs.upToDateWhen { false }
            doLast {
                val effectiveVersion = project.version.toString()
                val candidateOutProp = project.providers.gradleProperty("candidateOut").orNull
                val official = candidateOutProp != null
                val rawStage = Files.createTempDirectory(
                    project.layout.buildDirectory.dir("tmp/bom-stage").get().asFile.toPath().also { Files.createDirectories(it) },
                    "bom-",
                )
                try {
                    val coordDir = Files.createDirectories(rawStage.resolve("${catalog.group.replace('.', '/')}/${spec.id}/$effectiveVersion"))
                    Files.copy(
                        project.tasks.named<GenerateMavenPom>("generatePomFileForPlatformPublication").get().destination.toPath(),
                        coordDir.resolve("${spec.id}-$effectiveVersion.pom"),
                    )
                    Files.copy(
                        project.tasks.named<GenerateModuleMetadata>("generateMetadataFileForPlatformPublication").get().outputFile.get().asFile.toPath(),
                        coordDir.resolve("${spec.id}-$effectiveVersion.module"),
                    )
                    val targetOut = candidateOutProp?.let(Path::of)
                        ?: project.layout.buildDirectory.dir("disposable-stage/${spec.id}-${System.nanoTime()}").get().asFile.toPath().toAbsolutePath()
                    val commit = resolveGitCommit(project.rootDir.toPath())
                    val sealed = sealCandidate(
                        rawStage, targetOut, catalog.group, spec.id, effectiveVersion, "platform", commit,
                        "MIT".toByteArray(StandardCharsets.UTF_8), listOf(project.rootDir.absolutePath), official,
                    )
                    if (!official) {
                        val ptr = project.layout.buildDirectory.file("disposable-stage/latest.txt").get().asFile.toPath()
                        Files.createDirectories(ptr.parent)
                        Files.writeString(ptr, "${sealed.root}\n${sealed.digest}\n$effectiveVersion\n", StandardCharsets.UTF_8)
                    }
                } finally {
                    rawStage.toFile().deleteRecursively()
                }
            }
        }
        val readerTasks = listOf("checkConsumers", "checkCompatibility", "checkExamples", "integrationTest", "alignmentTest")
        for (name in readerTasks + "rehearseLibraryRelease") {
            project.tasks.register(name) {
                group = "verification"
                description = "Verify platform constraints and independent bare imports for $name."
                if (!sealedMode) dependsOn(stageMaven)
                outputs.upToDateWhen { false }
                doLast {
                    withVerifiedCandidate(project, catalog, spec, name) { sealed, laneDir, version ->
                        verifyPlatformConstraints(sealed, catalog.group, spec.publicDeps)
                        val candidate = if (name == "rehearseLibraryRelease") {
                            sealed.copy(repositoryRoot = signAndReadbackCandidate(sealed, laneDir).readbackRepo)
                        } else sealed
                        val homes = discoverJdkHomes(project, 27)
                        val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                        val maven = runIsolatedMavenConsumer(
                            project, candidate, catalog.group, spec.id, version, null, homes, emptyList(), null,
                            Files.createDirectories(laneDir.resolve("maven")), inventories, isPlatform = true,
                        )
                        val gradle = listOf(false, true).map { pomOnly ->
                            runIsolatedGradleConsumer(
                                project, candidate, catalog.group, spec.id, version, null, homes, emptyList(), null,
                                Files.createDirectories(laneDir.resolve(if (pomOnly) "pom" else "module")),
                                inventories, pomOnly, isPlatform = true,
                            )
                        }
                        assertResolverParity(listOf(maven) + gradle)
                        require(maven.tuples.isEmpty()) { "A bare platform import must not contribute any JAR" }
                        Files.writeString(
                            laneDir.resolve("platform-imports.tsv"),
                            (listOf(maven) + gradle).joinToString("\n", postfix = "\n") {
                                "${it.resolver}\t${candidate.digest}\t${it.runtimeClasspath.size}"
                            },
                            StandardCharsets.UTF_8,
                        )
                    }
                }
            }
        }
        project.tasks.register("checkAll") {
            group = "verification"
            description = "Run all platform checks for :${spec.id}."
            dependsOn(checkBoundaries, checkTask, javadocTask, stageMaven)
            dependsOn(readerTasks)
        }
    }
}

/** Configures an isolated Gradle build directory for each sealed reader before tasks are realized. */
private fun configureSealedOutput(project: Project, sealed: Boolean) {
    if (!sealed) return
    val path = project.providers.gradleProperty("laneOut").orNull?.let(Path::of)?.normalize()
    val expected = path?.resolve("gradle-build")?.resolve(project.name)
    if (expected != null) project.layout.buildDirectory.set(expected.toFile())
    project.gradle.taskGraph.whenReady {
        if (allTasks.none { it.project == project }) return@whenReady
        require(path != null && path.isAbsolute && !path.startsWith(project.rootDir.toPath())) {
            "Sealed readers require a private absolute -PlaneOut outside the checkout"
        }
        require(project.layout.buildDirectory.get().asFile.toPath().normalize() == expected) {
            "Sealed reader must use its own laneOut Gradle build directory"
        }
        val candidate = Path.of(project.providers.gradleProperty("candidateIn").get()).normalize()
        require(!path.startsWith(candidate) && !candidate.startsWith(path)) { "Reader output overlaps the candidate" }
    }
}

/**
 * Opens and authenticates the assigned publication, reserving a private [lane] directory before
 * invoking [block]. Rechecks the complete file set on every exit, including failed test runs.
 */
private fun withVerifiedCandidate(
    project: Project,
    catalog: LibraryCatalog,
    spec: LibraryArtifactSpec,
    lane: String,
    block: (SealedCandidate, Path, String) -> Unit,
) {
    val candidateIn = project.providers.gradleProperty("candidateIn").orNull
    val version = project.version.toString()
    val (directory, digest) = if (candidateIn != null) {
        Path.of(candidateIn) to project.providers.gradleProperty("candidateDigest").get()
    } else {
        val pointer = project.layout.buildDirectory.file("disposable-stage/latest.txt").get().asFile.toPath()
        val lines = Files.readAllLines(pointer, StandardCharsets.UTF_8)
        require(lines.size == 3 && lines[2] == version) { "Stale or malformed disposable stage pointer" }
        Path.of(lines[0]) to lines[1]
    }
    val commit = resolveGitCommit(project.rootDir.toPath())
    val forbiddenBuild = if (candidateIn == null) null else project.file("build").toPath()
    val candidate = openSealedCandidate(directory, digest, candidateIn != null, forbiddenBuild)
        .requireIdentity(catalog.group, spec.id, version, spec.profile, commit)
    val laneDir = project.providers.gradleProperty("laneOut").orNull?.let { reserveExclusiveDirectory(Path.of(it)) }
        ?: Files.createTempDirectory("korda-${spec.id}-$lane-")
    try {
        block(candidate, laneDir, version)
    } finally {
        openSealedCandidate(directory, digest, candidateIn != null, forbiddenBuild)
            .requireIdentity(catalog.group, spec.id, version, spec.profile, commit)
    }
}

/** Selects the first existing source tree and rejects empty or symbolic external test inputs. */
private fun consumerSources(project: Project, vararg paths: String): List<File> {
    val directory = paths.map { project.file(it) }.firstOrNull { it.isDirectory }
        ?: error("Missing Java consumer sources in ${paths.toList()}")
    val sources = directory.walkTopDown().filter { it.isFile && it.extension == "java" }.sorted().toList()
    require(sources.isNotEmpty()) { "Missing Java consumer sources in $directory" }
    for (source in sources) requireNoSymlinkAncestors(source.toPath())
    return sources
}

/** Requires a Java application entry point for each mandatory consumer or profile. */
private fun requireEntryPoint(value: String?, property: String): String {
    require(!value.isNullOrBlank()) { "Missing Java consumer entry point: $property" }
    return value
}

/** Rejects missing or duplicate constraints, leaked implementations and POM/module divergence. */
private fun verifyPlatformConstraints(candidate: SealedCandidate, group: String, roots: List<String>) {
    val pom = pomRoot(candidate.repositoryRoot.resolve(candidate.entries.single { it.path.endsWith(".pom") }.path))
    require(pom.value("packaging") == "pom" && pom.elements("dependencies").isEmpty()) {
        "A platform POM cannot contribute runtime dependencies"
    }
    val constraints = pom.elements("dependencyManagement").single().elements("dependencies").single()
        .elements("dependency").map { dependency ->
            require(dependency.value("groupId") == group && dependency.value("scope") in setOf(null, "compile") &&
                dependency.value("type") in setOf(null, "jar")) { "Unsupported platform dependency" }
            val version = requireNotNull(dependency.value("version"))
            require(semverPattern.matches(version)) { "Unpinned platform constraint $version" }
            requireNotNull(dependency.value("artifactId")) to version
        }
    require(constraints.map { it.first }.sorted() == roots.sorted()) { "Platform constraints do not match the catalog" }
    val module = readStrictJsonFile(candidate.repositoryRoot.resolve(candidate.entries.single { it.path.endsWith(".module") }.path))
    val variants = (module["variants"] as List<*>).map { it as Map<*, *> }
    for (variant in variants) {
        require((variant["dependencies"] as? List<*>).isNullOrEmpty()) { "A platform variant adds a runtime dependency" }
        val actual = (variant["dependencyConstraints"] as List<*>).map { item ->
            val row = item as Map<*, *>
            val version = row["version"] as Map<*, *>
            require(row["group"] == group && version.keys == setOf("requires")) { "Unsupported platform constraint" }
            (row["module"] as String) to (version["requires"] as String)
        }
        require(actual.sortedBy { it.first } == constraints.sortedBy { it.first }) { "Platform POM/module constraints diverge" }
    }
    require(variants.map { it["name"] }.containsAll(listOf("apiElements", "runtimeElements"))) {
        "Missing platform API or runtime variant"
    }
}

/** Adds the project's common license, SCM and maintainer details for [artifactId]. */
private fun MavenPublication.configureKordaPom(artifactId: String) {
    pom {
        name.set("Korda $artifactId")
        description.set("Independent Korda headless Java library: $artifactId.")
        url.set("https://github.com/IzuLoom/Korda")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/license/mit")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("izuloom")
                name.set("IzuLoom contributors")
                url.set("https://github.com/IzuLoom")
            }
        }
        scm {
            connection.set("scm:git:https://github.com/IzuLoom/Korda.git")
            developerConnection.set("scm:git:ssh://git@github.com/IzuLoom/Korda.git")
            url.set("https://github.com/IzuLoom/Korda")
        }
    }
}

/** Loads [publicInvPath] and the optional paired local repository and manifest supplied to [project]. */
internal fun loadCombinedInventories(project: Project, group: String, publicInvPath: Path): CombinedInventories {
    val pub = loadArtifactInventory(publicInvPath, group)
    val localRepo = project.providers.gradleProperty("localUpstreamRepo").orNull?.let(Path::of)
    val localInvPath = project.providers.gradleProperty("localUpstreamInventory").orNull?.let(Path::of)
    require((localRepo == null) == (localInvPath == null)) {
        "localUpstreamRepo and localUpstreamInventory must be supplied together"
    }
    val localInv = localInvPath?.let { loadArtifactInventory(it, group) }
    return CombinedInventories(pub, localInv, localRepo)
}

/** Resolves every mandatory runtime for [floor] without silently dropping missing launchers. */
internal fun discoverJdkHomes(project: Project, floor: Int): Map<Int, File> {
    val toolchains = project.extensions.getByType<JavaToolchainService>()
    return setOf(floor, 27).associateWith { version ->
        toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(version)) }.get().metadata.installationPath.asFile
    }
}

/** Binds staging and consumption to the checkout SHA, allowing a synthetic SHA for detached test fixtures. */
private fun resolveGitCommit(root: Path): String {
    val expected = System.getenv("RELEASE_SOURCE_SHA")
    if (expected != null) require(commitShaPattern.matches(expected)) { "Invalid RELEASE_SOURCE_SHA" }
    if (!Files.exists(root.resolve(".git"))) return expected ?: "0".repeat(40)
    val actual = releaseHead(root)
    require(expected == null || expected == actual) { "Checkout HEAD does not match RELEASE_SOURCE_SHA" }
    return actual
}
