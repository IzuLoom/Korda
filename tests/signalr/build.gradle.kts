import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.max
import kotlin.math.min
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

plugins {
    java
}

val feature = libs.versions.signalrJava.get().toInt()
require(feature == 27) { "SR-ARCH requires signalrJava = 27, got $feature" }

group = "io.github.izuloom.korda"
version = "0-SNAPSHOT"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(feature))
}

dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

abstract class SignalrResourceBudget : BuildService<BuildServiceParameters.None>

val totalCpus = Runtime.getRuntime().availableProcessors()
val availableCpus = if (totalCpus > 1) totalCpus - 1 else 1
val osBean = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
val totalMemBytes = osBean?.totalMemorySize ?: (8L * 1024 * 1024 * 1024)
val freeMemBytes = osBean?.freeMemorySize ?: (totalMemBytes / 2)
val reservedMemBytes = totalMemBytes / 4
val freeAfterReserve = max(0L, freeMemBytes - reservedMemBytes)
val memSlots = max(1, (freeAfterReserve / (2L * 1024 * 1024 * 1024)).toInt())
val budgetMaxParallel = max(1, min(availableCpus, memSlots))

val resourceBudget = gradle.sharedServices.registerIfAbsent(
    "signalrResourceBudget",
    SignalrResourceBudget::class.java
) {
    maxParallelUsages.set(budgetMaxParallel)
}

fun validateGa27Jvm(
    toolName: String,
    toolFeature: Int,
    toolRuntimeVersion: String,
    toolInstallPath: Path,
    extraArgs: List<String>
) {
    val daemonArgs = ManagementFactory.getRuntimeMXBean().inputArguments
    if (daemonArgs.any { it.contains("--enable-preview") } || extraArgs.any { it.contains("--enable-preview") }) {
        throw GradleException("$toolName rejected: --enable-preview is forbidden by SR-ARCH")
    }
    val daemonVersion = Runtime.version()
    if (daemonVersion.feature() != feature || daemonVersion.pre().isPresent) {
        throw GradleException("$toolName rejected: Gradle daemon must run GA JDK $feature, got $daemonVersion")
    }
    if (toolFeature != feature || toolRuntimeVersion.lowercase().contains("-ea") || toolRuntimeVersion.lowercase().contains("ea")) {
        throw GradleException("$toolName rejected: toolchain must be GA JDK $feature, got $toolRuntimeVersion")
    }
    val daemonHome = Path.of(System.getProperty("java.home")).toRealPath()
    val toolHome = toolInstallPath.toRealPath()
    if (daemonHome != toolHome) {
        throw GradleException("$toolName rejected: Gradle daemon JDK ($daemonHome) must match toolchain JDK ($toolHome)")
    }
}

val srRunProvider = providers.gradleProperty("srRun").map { it.trim() }
val upstreamProvider = providers.environmentVariable("UPSTREAM").map { it.trim() }

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(feature)
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Werror"))
    doFirst {
        val meta = javaCompiler.get().metadata
        validateGa27Jvm(
            "JavaCompile($name)",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            options.compilerArgs + options.allCompilerArgs
        )
    }
}

val checkMethodDocs = tasks.register<Exec>("checkMethodDocs") {
    group = "verification"
    description = "Verify meaningful English Javadoc on every handwritten Java method and constructor in :signalr-lab."
    val audit = rootProject.file("build-logic/src/audit/java/DocumentedMethods.java")
    val sources = file("src")
    val launcher = javaToolchains.launcherFor(java.toolchain)
    inputs.file(audit)
    inputs.files(fileTree(sources) { include("**/*.java") })
    doFirst {
        val tool = launcher.get()
        validateGa27Jvm(
            "checkMethodDocs",
            tool.metadata.languageVersion.asInt(),
            tool.metadata.javaRuntimeVersion,
            tool.metadata.installationPath.asFile.toPath(),
            emptyList()
        )
        commandLine(tool.executablePath, audit, sources)
    }
}

val verifyBootstrapBytecode = tasks.register("verifyBootstrapBytecode") {
    group = "verification"
    description = "Verify every compiled lab.bootstrap class file has version 71.0 (Java 27 GA)."
    dependsOn(tasks.compileJava)
    val classesDir = tasks.compileJava.flatMap { it.destinationDirectory }
    inputs.dir(classesDir)
    doLast {
        val root = classesDir.get().asFile.toPath()
        val expectedHeader = byteArrayOf(
            0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
            0x00, 0x00, 0x00, 0x47
        )
        var classCount = 0
        if (Files.isDirectory(root)) {
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { path ->
                    classCount++
                    val header = Files.newInputStream(path).use { it.readNBytes(8) }
                    if (header.size != 8 || !header.contentEquals(expectedHeader)) {
                        val hex = header.joinToString(" ") { "%02x".format(it) }
                        throw GradleException(
                            "Invalid classfile header in $path: expected 'ca fe ba be 00 00 00 47' (71.0), got '$hex'"
                        )
                    }
                }
            }
        }
        if (classCount == 0) {
            throw GradleException("Expected compiled lab.bootstrap class files under $root, found 0")
        }
        logger.lifecycle("Verified $classCount lab.bootstrap class files at version 71.0")
    }
}

val bootstrapSelfCheck = tasks.register<JavaExec>("bootstrapSelfCheck") {
    group = "verification"
    description = "Execute SR-B01 and SR-B02 bootstrap positive and negative control self-checks."
    dependsOn(tasks.compileJava, verifyBootstrapBytecode)
    val launcher = javaToolchains.launcherFor(java.toolchain)
    javaLauncher.set(launcher)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lab.bootstrap.BootstrapSelfCheck")
    args(rootDir.absolutePath)
    doFirst {
        val meta = launcher.get().metadata
        validateGa27Jvm(
            "bootstrapSelfCheck",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    // Base :signalr-lab:test is only executed when test sources exist; focused selectors own SR-B02 suites.
    onlyIf { fileTree("src/test/java") { include("**/*.java") }.files.isNotEmpty() }
    failOnNoDiscoveredTests.set(true)
    val workDir = layout.buildDirectory.dir("test-work/$name")
    workingDir = workDir.get().asFile
    doFirst {
        workingDir.mkdirs()
        val meta = javaLauncher.get().metadata
        validateGa27Jvm(
            "Test($name)",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
    }
}

tasks.check {
    dependsOn(checkMethodDocs, verifyBootstrapBytecode, bootstrapSelfCheck)
}

tasks.register("warmInputs") {
    group = "verification"
    description = "Resolve all SignalR producer configurations without compiling products, creating run directories, or publishing."
    dependsOn(":signalr:warmInputs", ":signalr-spring:warmInputs")
    val labCfgs = listOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath")
        .map { configurations.named(it) }
    doLast {
        var fileCount = 0
        for (cfg in labCfgs) {
            fileCount += cfg.get().incoming.artifactView {
                componentFilter { it !is org.gradle.api.artifacts.component.ProjectComponentIdentifier }
            }.files.files.size
        }
        logger.lifecycle("Warmed :signalr-lab configurations ($fileCount external artifact entries resolved; zero builds/publications).")
    }
}

val preflightPrepareRun = tasks.register<JavaExec>("preflightPrepareRun") {
    group = "verification"
    description = "Validate clean HEAD, UPSTREAM, GA JDK 27, digests, non-empty 71.0 JARs, and atomically create the exclusive run directory."
    dependsOn(
        tasks.compileJava,
        verifyBootstrapBytecode,
        ":signalr:jar",
        ":signalr:verifyBytecode",
        ":signalr-spring:jar",
        ":signalr-spring:verifyBytecode"
    )
    val launcher = javaToolchains.launcherFor(java.toolchain)
    javaLauncher.set(launcher)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lab.bootstrap.PrepareRunCli")
    val coreJar = project(":signalr").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val springJar = project(":signalr-spring").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    doFirst {
        val srRun = srRunProvider.orNull
        if (srRun.isNullOrBlank()) {
            throw GradleException("Missing required -PsrRun=<absolute-path-to-run.json> for :signalr-lab:prepareRun")
        }
        val upstream = upstreamProvider.orNull
        if (upstream.isNullOrBlank()) {
            throw GradleException("Missing required UPSTREAM environment variable pointing to verified aspnetcore checkout")
        }
        val meta = launcher.get().metadata
        validateGa27Jvm(
            "preflightPrepareRun",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
        args(
            "preflight",
            srRun,
            rootDir.absolutePath,
            upstream,
            coreJar.get().asFile.absolutePath,
            springJar.get().asFile.absolutePath
        )
    }
}

val isPrepareRunInvocation = gradle.startParameter.taskNames.any {
    it == ":signalr-lab:prepareRun" || it == "prepareRun"
}

tasks.register<JavaExec>("prepareRun") {
    group = "verification"
    description = "Stage both SignalR publications into an exclusive local repository and atomically seal run.json."
    dependsOn(preflightPrepareRun)
    if (isPrepareRunInvocation && !srRunProvider.orNull.isNullOrBlank()) {
        dependsOn(
            ":signalr:publishMavenPublicationToQualificationRepository",
            ":signalr-spring:publishMavenPublicationToQualificationRepository"
        )
    }
    val launcher = javaToolchains.launcherFor(java.toolchain)
    javaLauncher.set(launcher)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lab.bootstrap.PrepareRunCli")
    val gradleVer = gradle.gradleVersion
    doFirst {
        val srRun = srRunProvider.orNull
        if (srRun.isNullOrBlank()) {
            throw GradleException("Missing required -PsrRun=<absolute-path-to-run.json> for :signalr-lab:prepareRun")
        }
        val upstream = upstreamProvider.orNull
        if (upstream.isNullOrBlank()) {
            throw GradleException("Missing required UPSTREAM environment variable pointing to verified aspnetcore checkout")
        }
        val meta = launcher.get().metadata
        validateGa27Jvm(
            "prepareRun",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
        args("seal", srRun, rootDir.absolutePath, upstream, gradleVer)
    }
}

data class ReaderSpec(
    val name: String,
    val description: String,
    val packageFilter: String,
    val requiresManifest: Boolean,
    val optional: Boolean = false
)

val readerSpecs = listOf(
    ReaderSpec("verifyVectors", "Audit SR-P01 source keys and fixture calibration without requiring a manifest.", "lab.vectors.*", requiresManifest = false),
    ReaderSpec("protocolTest", "Replay SR-P02 through SR-P12 protocol cases against sealed candidates.", "lab.suite.*", requiresManifest = true),
    ReaderSpec("hostTest", "Run Boot and plain MVC host assembly and negative security matrices (SR-S01/SR-S02).", "lab.host.*", requiresManifest = true),
    ReaderSpec("interopTest", "Run official Microsoft .NET driver against reference and Java profiles.", "lab.suite.*", requiresManifest = true),
    ReaderSpec("tsInteropTest", "Run locked Node/TypeScript SignalR clients under SR-I11/SR-I12.", "lab.suite.*", requiresManifest = true),
    ReaderSpec("packageTest", "Run independent Maven, Gradle, and Kotlin consumers and tamper checks (SR-G01).", "lab.packagecheck.*", requiresManifest = true),
    ReaderSpec("stressTest", "Run deterministic stress, timing, and resource checks (SR-C06).", "lab.suite.*", requiresManifest = true),
    ReaderSpec("nativeTest", "Explicit optional GraalVM Native Image trial (SR-S03); never wired into JVM lifecycle tasks.", "lab.nativecheck.*", requiresManifest = true, optional = true)
)

fun registerReaderTask(spec: ReaderSpec): TaskProvider<Test> {
    val preflight = tasks.register("preflight${spec.name.replaceFirstChar { it.uppercase() }}") {
        group = "verification"
        description = "Validate GA JDK 27, required -PsrRun manifest, and non-empty test runner for :signalr-lab:${spec.name}."
        dependsOn(tasks.compileJava, tasks.compileTestJava)
        val launcher = javaToolchains.launcherFor(java.toolchain)
        val bootstrapClasspath = sourceSets.main.get().runtimeClasspath
        val testClassesDir = tasks.compileTestJava.flatMap { it.destinationDirectory }
        doLast {
            val tool = launcher.get()
            validateGa27Jvm(
                "Reader(${spec.name})",
                tool.metadata.languageVersion.asInt(),
                tool.metadata.javaRuntimeVersion,
                tool.metadata.installationPath.asFile.toPath(),
                emptyList()
            )
            val srRun = srRunProvider.orNull
            if (spec.requiresManifest) {
                if (srRun.isNullOrBlank()) {
                    throw GradleException(
                        "Reader task :signalr-lab:${spec.name} requires an existing sealed manifest via -PsrRun=<absolute-path-to-run.json>"
                    )
                }
                val proc = ProcessBuilder(
                    tool.executablePath.asFile.absolutePath,
                    "-cp", bootstrapClasspath.asPath,
                    "lab.bootstrap.PrepareRunCli",
                    "verify-manifest", srRun, rootDir.absolutePath
                ).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                if (proc.waitFor() != 0) {
                    throw GradleException("Manifest verification failed for ${spec.name}:\n$out")
                }
            }
            val pkgRel = spec.packageFilter.removeSuffix(".*").replace('.', '/')
            val pkgDir = testClassesDir.get().asFile.toPath().resolve(pkgRel)
            val hasTests = Files.isDirectory(pkgDir) && Files.walk(pkgDir).use { stream ->
                stream.anyMatch { Files.isRegularFile(it) && it.toString().endsWith(".class") }
            }
            if (!hasTests) {
                throw GradleException(
                    "No compiled test classes found under ${spec.packageFilter} for selector :signalr-lab:${spec.name}; zero-test runs never pass."
                )
            }
        }
    }
    return tasks.register<Test>(spec.name) {
        group = "verification"
        description = spec.description
        usesService(resourceBudget)
        dependsOn(preflight)
        useJUnitPlatform {
            includeTags(spec.name)
        }
        filter {
            includeTestsMatching(spec.packageFilter)
            isFailOnNoMatchingTests = true
        }
        failOnNoDiscoveredTests.set(true)
        val workDir = layout.buildDirectory.dir("test-work/${spec.name}")
        workingDir = workDir.get().asFile
        val launcher = javaToolchains.launcherFor(java.toolchain)
        doFirst {
            workingDir.mkdirs()
            val tool = launcher.get()
            validateGa27Jvm(
                "Reader(${spec.name})",
                tool.metadata.languageVersion.asInt(),
                tool.metadata.javaRuntimeVersion,
                tool.metadata.installationPath.asFile.toPath(),
                jvmArgs + allJvmArgs
            )
            val srRun = srRunProvider.orNull
            if (!srRun.isNullOrBlank()) {
                systemProperty("sr.run", srRun)
            }
            systemProperty("sr.selector", spec.name)
            systemProperty("sr.budget.maxParallel", budgetMaxParallel.toString())
        }
    }
}

val registeredReaders = readerSpecs.associate { it.name to registerReaderTask(it) }
val mandatoryReaders = readerSpecs.filterNot { it.optional }.map { registeredReaders.getValue(it.name) }

val verifyRun = tasks.register<JavaExec>("verifyRun") {
    group = "verification"
    description = "Verify all seven mandatory reader receipts against the sealed manifest without triggering publication."
    dependsOn(tasks.compileJava)
    mustRunAfter(mandatoryReaders)
    val launcher = javaToolchains.launcherFor(java.toolchain)
    javaLauncher.set(launcher)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lab.bootstrap.PrepareRunCli")
    doFirst {
        val srRun = srRunProvider.orNull
        if (srRun.isNullOrBlank()) {
            throw GradleException(
                "Task :signalr-lab:verifyRun requires an existing sealed manifest via -PsrRun=<absolute-path-to-run.json>"
            )
        }
        val meta = launcher.get().metadata
        validateGa27Jvm(
            "verifyRun",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
        args("verify-run", srRun, rootDir.absolutePath)
    }
}

val requireSealedManifestForCheckAll = tasks.register<JavaExec>("requireSealedManifestForCheckAll") {
    group = "verification"
    description = "Fail closed before :signalr-lab:checkAll when -PsrRun is missing or unsealed."
    dependsOn(tasks.compileJava)
    val launcher = javaToolchains.launcherFor(java.toolchain)
    javaLauncher.set(launcher)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lab.bootstrap.PrepareRunCli")
    doFirst {
        val srRun = srRunProvider.orNull
        if (srRun.isNullOrBlank()) {
            throw GradleException(
                ":signalr-lab:checkAll requires an existing sealed candidate manifest via -PsrRun=<absolute-path-to-run.json>. Run :signalr-lab:prepareRun first."
            )
        }
        val meta = launcher.get().metadata
        validateGa27Jvm(
            "requireSealedManifestForCheckAll",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            jvmArgs + allJvmArgs
        )
        args("verify-manifest", srRun, rootDir.absolutePath)
    }
}

mandatoryReaders.forEach { reader ->
    reader.configure {
        mustRunAfter(requireSealedManifestForCheckAll)
    }
}

tasks.register("checkAll") {
    group = "verification"
    description = "Run all seven mandatory lab reader tasks and verifyRun against an existing sealed -PsrRun manifest (excludes optional nativeTest)."
    dependsOn(requireSealedManifestForCheckAll)
    dependsOn(mandatoryReaders)
    dependsOn(verifyRun)
}
