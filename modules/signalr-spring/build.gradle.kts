import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.external.javadoc.StandardJavadocDocletOptions

plugins {
    `java-library`
    `maven-publish`
}

val feature = libs.versions.signalrJava.get().toInt()
require(feature == 27) { "SR-ARCH requires signalrJava = 27, got $feature" }

val isPrepareRun = gradle.startParameter.taskNames.any {
    it == ":signalr-lab:prepareRun" || it == "signalr-lab:prepareRun" || it == "prepareRun"
}
val srRunProp = providers.gradleProperty("srRun").orNull?.takeIf { it.isNotBlank() }

group = "io.github.izuloom.korda"
version = if (isPrepareRun && srRunProp != null) {
    val head = providers.exec {
        workingDir(rootDir)
        commandLine("git", "rev-parse", "HEAD")
    }.standardOutput.asText.get().trim()
    require(head.matches(Regex("[0-9a-f]{40}"))) { "Malformed Korda HEAD SHA: $head" }
    require(providers.gradleProperty("srKordaSha").getOrElse(head) == head) {
        "Qualification requires srKordaSha to match the checked-out HEAD ($head)"
    }
    providers.environmentVariable("KORDA_SIGNALR_RELEASE_VERSION").orNull?.also {
        require(it.matches(Regex("""(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}"""))) {
            "KORDA_SIGNALR_RELEASE_VERSION must be a canonical MAJOR.MINOR.PATCH version"
        }
    } ?: "0.1.0-sr.$head"
} else {
    "0-SNAPSHOT"
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(feature))
    withSourcesJar()
    withJavadocJar()
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

configurations.named("apiElements") {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, feature)
}
configurations.named("runtimeElements") {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, feature)
}

dependencies {
    api(project(":signalr"))
    api(libs.spring.webmvc)

    compileOnly(libs.jakarta.servlet.api)
    compileOnly(libs.jakarta.websocket.api)
    compileOnly(libs.jakarta.websocket.client.api)
    compileOnly(libs.spring.boot.autoconfigure)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    // Embedded Tomcat already supplies the Servlet and both Jakarta WebSocket APIs.
    testImplementation(libs.tomcat.embed.core)
    testImplementation(libs.tomcat.embed.websocket)
    testImplementation(libs.spring.websocket)
    testImplementation(libs.spring.boot.autoconfigure)
    testImplementation(libs.spring.boot.starter.websocket)
    testImplementation(libs.spring.boot.starter.security)
    testImplementation(libs.spring.security.web)
    testImplementation(libs.spring.security.config)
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

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.named<Javadoc>("javadoc") {
    exclude("**/internal/**")
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        charSet = "UTF-8"
        noTimestamp(true)
        addBooleanOption("Xdoclint:all", true)
        addBooleanOption("Werror", true)
    }
    doFirst {
        val meta = javadocTool.get().metadata
        validateGa27Jvm(
            "Javadoc($name)",
            meta.languageVersion.asInt(),
            meta.javaRuntimeVersion,
            meta.installationPath.asFile.toPath(),
            emptyList()
        )
    }
}

val checkMethodDocs = tasks.register<Exec>("checkMethodDocs") {
    group = "verification"
    description = "Verify meaningful English Javadoc on every handwritten Java method and constructor."
    val audit = rootProject.file("build-logic/src/audit/java/DocumentedMethods.java")
    val sources = file("src")
    val launcher = javaToolchains.launcherFor(java.toolchain)
    inputs.file(audit)
    inputs.files(fileTree(sources) { include("**/*.java") })
    doFirst {
        val javaFiles = if (sources.exists()) {
            fileTree(sources) { include("**/*.java") }.files
        } else {
            emptySet()
        }
        if (javaFiles.isEmpty()) {
            throw GradleException("No handwritten Java sources found under ${project.path}/src; empty modules cannot pass checkMethodDocs.")
        }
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

val verifyBytecode = tasks.register("verifyBytecode") {
    group = "verification"
    description = "Verify every class file in the adapter JAR has class-file version 71.0 (Java 27 GA) and JVM 27 variant attributes."
    dependsOn(tasks.jar)
    val jarFile = tasks.jar.flatMap { it.archiveFile }
    val apiJvmVersion = configurations.named("apiElements").map {
        it.attributes.getAttribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE)
    }
    val runtimeJvmVersion = configurations.named("runtimeElements").map {
        it.attributes.getAttribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE)
    }
    inputs.file(jarFile)
    doLast {
        if (apiJvmVersion.get() != feature || runtimeJvmVersion.get() != feature) {
            throw GradleException(
                "Expected org.gradle.jvm.version=$feature on apiElements and runtimeElements, got api=${apiJvmVersion.get()} runtime=${runtimeJvmVersion.get()}"
            )
        }
        val file = jarFile.get().asFile
        if (!file.isFile) {
            throw GradleException("Missing adapter JAR: $file")
        }
        val expectedHeader = byteArrayOf(
            0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
            0x00, 0x00, 0x00, 0x47
        )
        var classCount = 0
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.isDirectory && entry.name.endsWith(".class")) {
                    classCount++
                    val header = zip.getInputStream(entry).use { it.readNBytes(8) }
                    if (header.size != 8 || !header.contentEquals(expectedHeader)) {
                        val hex = header.joinToString(" ") { "%02x".format(it) }
                        throw GradleException(
                            "Invalid classfile header in ${file.name}!/${entry.name}: expected 'ca fe ba be 00 00 00 47' (71.0), got '$hex'"
                        )
                    }
                }
            }
        }
        if (classCount == 0) {
            throw GradleException("Adapter JAR ${file.name} contains 0 .class entries; empty JARs are never certified green.")
        }
        logger.lifecycle("Verified $classCount class files in ${file.name} at version 71.0 (org.gradle.jvm.version=$feature)")
    }
}

val requireTestsPresent = tasks.register("requireTestsPresent") {
    group = "verification"
    description = "Fail closed if :signalr-spring has no compiled test classes so zero-test runs never silently skip."
    dependsOn(tasks.compileTestJava)
    val testClassesDir = tasks.compileTestJava.flatMap { it.destinationDirectory }
    doLast {
        val dir = testClassesDir.get().asFile.toPath()
        val hasClasses = Files.isDirectory(dir) && Files.walk(dir).use { stream ->
            stream.anyMatch { Files.isRegularFile(it) && it.toString().endsWith(".class") }
        }
        if (!hasClasses) {
            throw GradleException("No compiled test classes found in ${project.path}; empty test suites cannot pass.")
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(requireTestsPresent)
    useJUnitPlatform()
    failOnNoDiscoveredTests.set(true)
    addTestListener(object : TestListener {
        /** Reject partial suites even when every executed test passed. */
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null && (result.testCount == 0L || result.skippedTestCount > 0L)) {
                throw GradleException("$path requires all tests to run, found ${result.testCount} with ${result.skippedTestCount} skipped")
            }
        }
    })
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
    dependsOn(checkMethodDocs, verifyBytecode)
}

tasks.register("warmInputs") {
    group = "verification"
    description = "Resolve external compile and test configurations for :signalr-spring without compiling or publishing."
    val cfgs = listOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath")
        .map { configurations.named(it) }
    doLast {
        var count = 0
        for (cfg in cfgs) {
            count += cfg.get().incoming.artifactView {
                componentFilter { it !is org.gradle.api.artifacts.component.ProjectComponentIdentifier }
            }.files.files.size
        }
        logger.lifecycle("Warmed :signalr-spring configurations ($count external artifact entries).")
    }
}

tasks.register("checkAll") {
    group = "verification"
    description = "Run all SignalR Spring adapter checks (tests, Javadoc, method docs, and 71.0 bytecode verification)."
    dependsOn(tasks.check, tasks.javadoc, checkMethodDocs, verifyBytecode)
    doFirst {
        check(gradle.startParameter.excludedTaskNames.isEmpty()) { "$path requires all checks without task exclusions" }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name.set("Korda SignalR Spring")
                description.set("Spring MVC and Boot Servlet/WebSocket adapter for Korda SignalR on Java 27.")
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
    }
    if (isPrepareRun && srRunProp != null) {
        val runFile = Path.of(srRunProp)
        if (!runFile.isAbsolute) {
            throw GradleException("-PsrRun must be an absolute path: $srRunProp")
        }
        val runDir = runFile.parent ?: throw GradleException("-PsrRun must have a parent run directory: $srRunProp")
        val repoUri = runDir.resolve("repo").toUri()
        if (repoUri.scheme != "file") {
            throw GradleException("Qualification repository URL must use file scheme: $repoUri")
        }
        repositories {
            maven {
                name = "qualification"
                url = repoUri
            }
        }
    }
}

tasks.withType<GenerateModuleMetadata>().configureEach {
    enabled = true
}

tasks.withType<PublishToMavenLocal>().configureEach {
    enabled = false
}

tasks.withType<PublishToMavenRepository>().configureEach {
    val allowed = isPrepareRun && srRunProp != null && name == "publishMavenPublicationToQualificationRepository"
    enabled = allowed
    if (allowed) {
        val preflight = tasks.getByPath(":signalr-lab:preflightPrepareRun")
        val expectedRepo = Path.of(requireNotNull(srRunProp)).resolveSibling("repo")
        dependsOn(
            preflight,
            ":signalr:jar",
            ":signalr:sourcesJar",
            ":signalr:javadocJar",
            ":signalr:verifyBytecode",
            ":signalr-spring:jar",
            ":signalr-spring:sourcesJar",
            ":signalr-spring:javadocJar",
            ":signalr-spring:verifyBytecode"
        )
        doFirst {
            preflight.state.rethrowFailure()
            require(preflight.state.didWork && !preflight.state.skipped) {
                "Qualification publication requires a successful preflight in this invocation"
            }
            require(repository.url.scheme == "file" && Path.of(repository.url) == expectedRepo &&
                Files.isDirectory(expectedRepo) && expectedRepo.toRealPath() == expectedRepo) {
                "Qualification publication must use the preflight-owned directory $expectedRepo"
            }
        }
    }
}
