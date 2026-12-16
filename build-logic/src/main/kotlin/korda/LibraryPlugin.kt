package korda

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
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
import java.nio.file.StandardCopyOption

/** Optional module-local configuration for Korda library consumer and compatibility fixtures. */
open class KordaLibraryExtension {
    /** Fully qualified main class compiled and executed in standalone Maven/Gradle consumers. */
    var consumerMainClass: String? = null

    /** Fully qualified main class compiled and executed in standalone Kotlin consumers. */
    var kotlinMainClass: String? = null

    /** Fully qualified main class compiled and executed in GraalVM Native Image consumers. */
    var nativeMainClass: String? = null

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
        project.version = releaseVersionProp ?: "0-SNAPSHOT"
        require(project.version == "0-SNAPSHOT" || semverPattern.matches(project.version.toString())) {
            "Expected 0-SNAPSHOT or immutable MAJOR.MINOR.PATCH releaseVersion, saw '${project.version}'"
        }

        // Strict dependency locking for all library configurations; MXC is untouched.
        project.dependencyLocking {
            lockMode.set(LockMode.STRICT)
        }

        val isPlatform = spec.profile == "platform"
        val isGradlePlugin = spec.profile == "gradle-host"
        val isAiJvm = spec.profile == "ai-jvm"
        val floor = spec.release
        val sealedMode = project.providers.gradleProperty("candidateIn").isPresent

        installReaderTaskGraphGuard(project)

        if (isPlatform) {
            configurePlatformModule(project, catalog, spec, publicInvPath, sealedMode)
        } else {
            configureJavaModule(project, ext, catalog, spec, requireNotNull(floor), isGradlePlugin, isAiJvm, publicInvPath, sealedMode)
        }
    }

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
            javadocTool.set(toolchains.javadocToolFor { languageVersion.set(JavaLanguageVersion.of(27)) })
            (options as StandardJavadocDocletOptions).apply {
                encoding = "UTF-8"
                charSet = "UTF-8"
                noTimestamp(true)
                addStringOption("-release", floor.toString())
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
                )
                val verificationFile = project.file("dependency-verification.json").toPath()
                verifyResolvedConfigurations(spec.id, catalog, configs, allowedKorda, verificationFile, floor)
            }
        }
        project.tasks.named("compileJava") { dependsOn(checkBoundaries) }
        project.tasks.named("check") {
            dependsOn(checkBoundaries, checkMethodDocs, testFloor)
            if (isGradlePlugin) {
                project.tasks.findByName("validatePlugins")?.let { dependsOn(it) }
                project.tasks.findByName("functionalTest")?.let { dependsOn(it) }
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
                project.tasks.findByName("generatePomFileForReleaseVerificationPluginMarkerMavenPublication")?.let { dependsOn(it) }
            }
            outputs.upToDateWhen { false }
            doLast {
                val ver = project.version.toString()
                val candidateOutProp = project.providers.gradleProperty("candidateOut").orNull
                val official = candidateOutProp != null
                val effectiveVersion = if (official) {
                    require(semverPattern.matches(ver)) {
                        "Official stageMaven requires immutable -PreleaseVersion=MAJOR.MINOR.PATCH, saw '$ver'"
                    }
                    ver
                } else {
                    if (semverPattern.matches(ver)) ver else "0.1.0"
                }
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

        // Helper to resolve sealed candidate (official -PcandidateIn or local disposable shorthand) and verify before + after.
        fun withVerifiedCandidate(lane: String, block: (SealedCandidate, Path, String) -> Unit) {
            val candidateInProp = project.providers.gradleProperty("candidateIn").orNull
            val candidateDigestProp = project.providers.gradleProperty("candidateDigest").orNull
            val (candDir, candDigest, candVersion, official) = if (candidateInProp != null) {
                val d = requireNotNull(candidateDigestProp) { "candidateDigest is required with candidateIn" }
                val v = project.version.toString()
                require(semverPattern.matches(v)) { "Sealed reader requires immutable -PreleaseVersion=MAJOR.MINOR.PATCH, saw '$v'" }
                Quad(Path.of(candidateInProp), d, v, true)
            } else {
                val ptr = project.layout.buildDirectory.file("disposable-stage/latest.txt").get().asFile.toPath()
                require(Files.isRegularFile(ptr)) { "No disposable stage found; run stageMaven first" }
                val lines = Files.readAllLines(ptr, StandardCharsets.UTF_8)
                Quad(Path.of(lines[0]), lines[1], lines[2], false)
            }
            val forbiddenBuild = if (official) project.layout.buildDirectory.get().asFile.toPath() else null
            val opened = openSealedCandidate(candDir, candDigest, requireOfficial = official, forbiddenDefaultBuildDir = forbiddenBuild)
            val laneOutProp = project.providers.gradleProperty("laneOut").orNull
            val laneDir = if (laneOutProp != null) {
                reserveExclusiveDirectory(Path.of(laneOutProp))
            } else {
                Files.createTempDirectory(
                    project.layout.buildDirectory.dir("lanes/$lane").get().asFile.toPath().also { Files.createDirectories(it) },
                    "lane-",
                )
            }
            try {
                block(opened, laneDir, candVersion)
            } finally {
                // Re-verify candidate bytes on return even if consumer execution threw (EB-10).
                openSealedCandidate(candDir, candDigest, requireOfficial = official, forbiddenDefaultBuildDir = forbiddenBuild)
            }
        }

        val checkConsumers = project.tasks.register("checkConsumers") {
            group = "verification"
            description = "Verify sealed candidate via independent Maven, Gradle-module, Gradle-POM and Kotlin consumers."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate("consumers") { candidate, laneDir, candVer ->
                    val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                    verifyClosureAvailability(catalog, spec.id, inventories, includeAcceptanceRoots = false)
                    val javaSources = project.file("src/consumerTest/java").takeIf { it.isDirectory }
                        ?.walkTopDown()?.filter { it.isFile && it.extension == "java" }?.sorted()?.toList().orEmpty()
                    val kotlinSources = project.file("src/consumerTest/kotlin").takeIf { it.isDirectory }
                        ?.walkTopDown()?.filter { it.isFile && it.extension == "kt" }?.sorted()?.toList().orEmpty()
                    val homes = discoverJdkHomes(project, floor)
                    val mavenReport = runIsolatedMavenConsumer(
                        project, candidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                        Files.createDirectories(laneDir.resolve("maven")), inventories,
                    )
                    val gradleModReport = runIsolatedGradleConsumer(
                        project, candidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                        Files.createDirectories(laneDir.resolve("gradle-mod")), inventories, pomOnly = false,
                    )
                    val gradlePomReport = runIsolatedGradleConsumer(
                        project, candidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                        Files.createDirectories(laneDir.resolve("gradle-pom")), inventories, pomOnly = true,
                    )
                    assertResolverParity(listOf(mavenReport, gradleModReport, gradlePomReport))
                    if (kotlinSources.isNotEmpty() && ext.kotlinMainClass != null) {
                        val kotlinCompileHome = homes[floor] ?: homes[25] ?: homes.values.first()
                        val kotlinRunHomes = listOfNotNull(homes[floor], homes[27]).ifEmpty { listOf(kotlinCompileHome) }
                        runIsolatedKotlinConsumer(
                            project, kotlinCompileHome, floor, mavenReport.runtimeClasspath,
                            kotlinSources, ext.kotlinMainClass!!, Files.createDirectories(laneDir.resolve("kotlin")),
                            runJavaHomes = kotlinRunHomes,
                        )
                    }
                }
            }
        }

        val checkCompatibility = project.tasks.register("checkCompatibility") {
            group = "verification"
            description = "Verify staged JAR ABI, zero internal leakage, bytecode floor and compatibility fixtures."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate("compatibility") { candidate, laneDir, candVer ->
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
                    if (Files.isRegularFile(baselineFile)) {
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
                    }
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
                withVerifiedCandidate("examples") { candidate, laneDir, candVer ->
                    val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                    val javaSources = (project.file("src/consumerTest/examples/java").takeIf { it.isDirectory }
                        ?: project.file("src/consumerTest/java").takeIf { it.isDirectory })
                        ?.walkTopDown()?.filter { it.isFile && it.extension == "java" }?.sorted()?.toList().orEmpty()
                    if (javaSources.isNotEmpty()) {
                        val homes = discoverJdkHomes(project, floor)
                        runIsolatedGradleConsumer(
                            project, candidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                            Files.createDirectories(laneDir.resolve("examples-gradle")), inventories, pomOnly = false,
                        )
                    }
                }
            }
        }

        val integrationTest = project.tasks.register("integrationTest") {
            group = "verification"
            description = "Run external integration checks against the sealed candidate."
            if (!sealedMode) dependsOn(stageMaven)
            outputs.upToDateWhen { false }
            doLast {
                withVerifiedCandidate("integration") { candidate, laneDir, _ ->
                    val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                    verifyClosureAvailability(catalog, spec.id, inventories, includeAcceptanceRoots = true)
                    Files.writeString(laneDir.resolve("integration-verified.txt"), "${candidate.digest}\n", StandardCharsets.UTF_8)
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
                withVerifiedCandidate(profileTaskName) { candidate, laneDir, candVer ->
                    val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                    verifyClosureAvailability(catalog, spec.id, inventories, includeAcceptanceRoots = false)
                    val homes = discoverJdkHomes(project, floor)
                    val javaSources = (project.file("src/consumerTest/native").takeIf { it.isDirectory }
                        ?: project.file("src/consumerTest/java").takeIf { it.isDirectory })
                        ?.walkTopDown()?.filter { it.isFile && it.extension == "java" }?.sorted()?.toList().orEmpty()
                    val resolved = runIsolatedGradleConsumer(
                        project, candidate, catalog.group, spec.id, candVer, floor, homes, javaSources, null,
                        Files.createDirectories(laneDir.resolve("resolve-native")), inventories, pomOnly = false,
                    )
                    if (!isAiJvm && javaSources.isNotEmpty() && (ext.nativeMainClass ?: ext.consumerMainClass) != null) {
                        val graal = project.consumerJavaHome()
                        runIsolatedNativeImageConsumer(
                            graal, resolved.runtimeClasspath, javaSources,
                            requireNotNull(ext.nativeMainClass ?: ext.consumerMainClass),
                            floor, Files.createDirectories(laneDir.resolve("native-work")),
                        )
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
                withVerifiedCandidate("rehearsal") { candidate, laneDir, candVer ->
                    val inventories = loadCombinedInventories(project, catalog.group, publicInvPath)
                    val signed = signAndReadbackCandidate(candidate, laneDir)
                    val readbackCandidate = candidate.copy(repositoryRoot = signed.readbackRepo)
                    val javaSources = project.file("src/consumerTest/java").takeIf { it.isDirectory }
                        ?.walkTopDown()?.filter { it.isFile && it.extension == "java" }?.sorted()?.toList().orEmpty()
                    val homes = discoverJdkHomes(project, floor)
                    val m = runIsolatedMavenConsumer(
                        project, readbackCandidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                        Files.createDirectories(laneDir.resolve("readback-maven")), inventories,
                    )
                    val g = runIsolatedGradleConsumer(
                        project, readbackCandidate, catalog.group, spec.id, candVer, floor, homes, javaSources, ext.consumerMainClass,
                        Files.createDirectories(laneDir.resolve("readback-gradle")), inventories, pomOnly = false,
                    )
                    assertResolverParity(listOf(m, g))
                }
            }
        }

        project.tasks.register("checkAll") {
            group = "verification"
            description = "Run all local pre-stage and disposable consumer checks for :${spec.id}."
            dependsOn(checkBoundaries, "check", "javadoc", stageMaven, checkConsumers, checkCompatibility, checkExamples, integrationTest, profileTask)
        }
    }

    private fun configurePlatformModule(
        project: Project,
        catalog: LibraryCatalog,
        spec: LibraryArtifactSpec,
        publicInvPath: Path,
        sealedMode: Boolean,
    ) {
        project.plugins.apply("java-platform")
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
                val ver = project.version.toString()
                val candidateOutProp = project.providers.gradleProperty("candidateOut").orNull
                val official = candidateOutProp != null
                val effectiveVersion = if (official) ver else if (semverPattern.matches(ver)) ver else "0.1.0"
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
        val readerTasks = listOf("checkConsumers", "checkCompatibility", "checkExamples", "integrationTest", "alignmentTest").map { name ->
            project.tasks.register(name) {
                group = "verification"
                description = "Platform verification lane: $name."
                if (!sealedMode) dependsOn(stageMaven)
                outputs.upToDateWhen { false }
                doLast {
                    val candIn = project.providers.gradleProperty("candidateIn").orNull
                    val candDigest = project.providers.gradleProperty("candidateDigest").orNull
                    val (dir, digest, official) = if (candIn != null) {
                        Triple(Path.of(candIn), requireNotNull(candDigest), true)
                    } else {
                        val lines = Files.readAllLines(project.layout.buildDirectory.file("disposable-stage/latest.txt").get().asFile.toPath())
                        Triple(Path.of(lines[0]), lines[1], false)
                    }
                    val sealed = openSealedCandidate(dir, digest, requireOfficial = official)
                    require(sealed.entries.none { it.path.endsWith(".jar") }) { "Platform candidate must never contain a JAR" }
                }
            }
        }
        project.tasks.register("checkAll") {
            group = "verification"
            description = "Run all platform checks for :${spec.id}."
            dependsOn(checkBoundaries, checkTask, javadocTask, stageMaven)
            readerTasks.forEach { dependsOn(it) }
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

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

internal fun discoverJdkHomes(project: Project, floor: Int): Map<Int, File> {
    val toolchains = project.extensions.getByType<JavaToolchainService>()
    val result = linkedMapOf<Int, File>()
    for (ver in listOf(floor, 25, 27).distinct()) {
        runCatching {
            toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(ver)) }.get().metadata.installationPath.asFile
        }.getOrNull()?.let { result[ver] = it }
    }
    return result
}

private fun resolveGitCommit(root: Path): String {
    val fromEnv = System.getenv("RELEASE_SOURCE_SHA")?.takeIf(commitShaPattern::matches)
    if (fromEnv != null) return fromEnv
    return runCatching {
        releaseHead(root).takeIf(commitShaPattern::matches)
    }.getOrNull() ?: "0".repeat(40)
}
