import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    java
}

val feature = 27
val srRepo = providers.gradleProperty("srRepo").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrRepo=<file://.../repo> pointing to the sealed qualification repository")
val srVersion = providers.gradleProperty("srVersion").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrVersion=0.1.0-sr.<40-hex> matching the sealed manifest")
val srCentralMirror = providers.gradleProperty("srCentralMirror").orNull?.takeIf { it.isNotBlank() }
val srExpectedJava = providers.gradleProperty("srExpectedJava").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrExpectedJava for sealed consumption")
val srExpectedCoreSha256 = providers.gradleProperty("srExpectedCoreSha256").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrExpectedCoreSha256 for sealed consumption")
val srGradleHome = providers.gradleProperty("srGradleHome").orNull?.takeIf { it.isNotBlank() }
    ?: throw GradleException("Missing required -PsrGradleHome for sealed consumption")

require(srRepo.startsWith("file:")) { "Sealed Korda repository -PsrRepo must use file:// scheme, got: $srRepo" }

group = "io.github.izuloom.korda.consumer"
version = "0-SNAPSHOT"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(feature))
}

repositories {
    exclusiveContent {
        forRepository {
            maven {
                name = "sealedKorda"
                url = uri(srRepo)
                metadataSources {
                    gradleMetadata()
                }
            }
        }
        filter {
            includeGroup("io.github.izuloom.korda")
        }
    }
    if (srCentralMirror != null) {
        maven {
            name = "labCentralMirror"
            url = uri(srCentralMirror)
            isAllowInsecureProtocol = srCentralMirror.startsWith("http://127.0.0.1:") || srCentralMirror.startsWith("http://localhost:")
        }
    } else {
        mavenCentral()
    }
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
    ignoredDependencies.add("io.github.izuloom.korda:*")
}

dependencies {
    implementation("io.github.izuloom.korda:signalr:$srVersion")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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
        throw GradleException("$toolName rejected: --enable-preview is forbidden")
    }
    val daemonVersion = Runtime.version()
    if (daemonVersion.feature() != feature || daemonVersion.pre().isPresent) {
        throw GradleException("$toolName rejected: Gradle daemon must run GA JDK $feature, got $daemonVersion")
    }
    if (toolFeature != feature || toolRuntimeVersion.lowercase().contains("-ea")) {
        throw GradleException("$toolName rejected: toolchain must be GA JDK $feature, got $toolRuntimeVersion")
    }
    val daemonHome = Path.of(System.getProperty("java.home")).toRealPath()
    val toolHome = toolInstallPath.toRealPath()
    if (daemonHome != toolHome) {
        throw GradleException("$toolName rejected: daemon JDK ($daemonHome) must match toolchain JDK ($toolHome)")
    }
    val actual = "${System.getProperty("java.vendor", "")} ${System.getProperty("java.runtime.version", daemonVersion.toString())}"
    if (actual != srExpectedJava) {
        throw GradleException("$toolName rejected: expected JDK '$srExpectedJava', got '$actual'")
    }
}

fun sha256Hex(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
    return HexFormat.of().formatHex(digest)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(feature)
    options.release.disallowChanges()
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

val verifyConsumerBytecode = tasks.register("verifyConsumerBytecode") {
    group = "verification"
    description = "Verify every compiled core consumer class file has exact class-file version 71.0 (Java 27 GA)."
    dependsOn(tasks.compileJava, tasks.compileTestJava)
    val mainClasses = tasks.compileJava.flatMap { it.destinationDirectory }
    val testClasses = tasks.compileTestJava.flatMap { it.destinationDirectory }
    inputs.dir(mainClasses)
    inputs.dir(testClasses)
    doLast {
        val expectedHeader = byteArrayOf(
            0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
            0x00, 0x00, 0x00, 0x47
        )
        var count = 0
        for (dir in listOf(mainClasses.get().asFile.toPath(), testClasses.get().asFile.toPath())) {
            if (Files.isDirectory(dir)) {
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { path ->
                        count++
                        val header = Files.newInputStream(path).use { it.readNBytes(8) }
                        if (header.size != 8 || !header.contentEquals(expectedHeader)) {
                            throw GradleException("Invalid classfile header in $path (expected 71.0)")
                        }
                    }
                }
            }
        }
        if (count == 0) {
            throw GradleException("No compiled core consumer classes found")
        }
        logger.lifecycle("Verified $count core-gradle consumer class files at bytecode version 71.0")
    }
}

val verifyMetadataVariantSeparation = tasks.register("verifyMetadataVariantSeparation") {
    group = "verification"
    description = "Verify Gradle Module Metadata separates apiElements from runtimeElements and record core SHA-256."
    val compileFiles = configurations.compileClasspath
    val runtimeFiles = configurations.runtimeClasspath
    val outFile = layout.buildDirectory.file("resolved-korda.properties")
    inputs.files(compileFiles, runtimeFiles)
    outputs.file(outFile)
    doLast {
        val expectedCoreName = "signalr-$srVersion.jar"
        val compileNames = compileFiles.get().files.map { it.name }
        if (compileNames != listOf(expectedCoreName)) {
            throw GradleException(
                "Expected compileClasspath to contain strictly [$expectedCoreName], got: $compileNames"
            )
        }

        val runtimeResolved = runtimeFiles.get().files
        val runtimeNames = runtimeResolved.map { it.name }.toSet()
        val requiredRuntime = setOf(expectedCoreName, "jackson-core-3.1.8.jar", "msgpack-core-0.9.12.jar")
        if (!runtimeNames.containsAll(requiredRuntime)) {
            throw GradleException(
                "Expected runtimeClasspath to contain $requiredRuntime, got: $runtimeNames"
            )
        }
        val forbidden = runtimeNames.filter { it.startsWith("spring-") || it.startsWith("kotlin-") || it.contains("signalr-spring") }
        if (forbidden.isNotEmpty()) {
            throw GradleException("Forbidden Spring/Kotlin artifacts resolved on core runtimeClasspath: $forbidden")
        }

        val coreJar = runtimeResolved.singleOrNull { it.name == expectedCoreName }
            ?: throw GradleException("Expected resolved $expectedCoreName on runtimeClasspath")
        val actualSha256 = sha256Hex(coreJar.toPath())
        if (actualSha256 != srExpectedCoreSha256) {
            throw GradleException(
                "Resolved $expectedCoreName SHA-256 mismatch: expected $srExpectedCoreSha256, got $actualSha256"
            )
        }

        val target = outFile.get().asFile.toPath()
        Files.createDirectories(target.parent)
        val props = buildString {
            appendLine("signalr.path=${coreJar.absolutePath}")
            appendLine("signalr.sha256=$actualSha256")
        }
        Files.writeString(target, props)
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    failOnNoDiscoveredTests.set(true)
    systemProperty("sr.version", srVersion)
    systemProperty("sr.repo", Path.of(uri(srRepo)).toRealPath().toString())
    systemProperty("sr.expectedJava", srExpectedJava)
    systemProperty("sr.expectedCoreSha256", srExpectedCoreSha256)
    systemProperty("sr.gradleHome", srGradleHome)
    addTestListener(object : TestListener {
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null && (result.testCount == 0L || result.skippedTestCount != 0L)) {
                throw GradleException("$name ran ${result.testCount} tests with ${result.skippedTestCount} skipped")
            }
        }
    })
    doFirst {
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

// Verify the resolved bytes before javac can load a modified dependency.
tasks.compileJava {
    dependsOn(verifyMetadataVariantSeparation)
}

tasks.check {
    dependsOn(verifyConsumerBytecode)
}
