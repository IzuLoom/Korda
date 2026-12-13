package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.zip.ZipFile
import org.gradle.api.Project

private const val consumerGroupPath = "io/github/izuloom/korda/mxc"
private const val runtimeResources = "META-INF/korda-mxc/"
private val consumerModes = listOf("classpath", "JPMS")
private val releaseNumber = Regex("(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)")

/** Shares the verified candidate and completed image modes across consumer tasks. */
private class ConsumerTaskState(var candidate: ConsumerCandidate? = null, var aotModes: List<String>? = null)

/** The only version components that may appear in candidate paths. */
internal fun isConsumerVersion(value: String): Boolean = value == "0-SNAPSHOT" || releaseNumber.matches(value)

/** Binds the extracted library bytes to the manifest selected from the candidate JAR. */
internal data class ConsumerRuntimeIdentity(val manifestSha256: String, val librarySha256: String)

/** Files and identity of an installed candidate resolved by an independent Maven consumer. */
class ConsumerCandidate internal constructor(
    val jar: File,
    val version: String,
    val classpath: String,
    val runtimeId: String,
    val libraryPath: String,
    val librarySha256: String,
    val manifestSha256: String,
    val work: File,
    internal val jvmRelease: String,
    internal val javaHome: File,
    internal val fixtures: File,
    internal val maven: ConsumerMaven,
    internal val originalFiles: Map<File, String>,
    internal val installedFiles: Map<File, String>
) {
    /** The expected SHA-256 of the installed JAR, captured before any consumer ran. */
    val jarHash: String get() = installedFiles.getValue(jar)
}

/** Selects the packaged runtime identifier and library path for the current host. */
private fun consumerHost(): Pair<String, String> {
    val architecture = System.getProperty("os.arch").lowercase(Locale.ROOT)
    val os = System.getProperty("os.name").lowercase(Locale.ROOT)
    return when {
        os.startsWith("windows") && architecture in setOf("amd64", "x86_64") -> "windows-x86_64" to "native/mxc_ffi.dll"
        os.startsWith("mac") && architecture in setOf("arm64", "aarch64") -> "macos-aarch64" to "native/libmxc_ffi.dylib"
        os.startsWith("linux") && architecture in setOf("amd64", "x86_64") -> "linux-x86_64" to "native/libmxc_ffi.so"
        else -> error("No MXC release runtime for $os $architecture")
    }
}

/** Installs the four Maven files in a fresh repository and verifies the resolved runtime identity. */
private fun Project.resolveConsumerCandidate(): ConsumerCandidate {
    val version = this.version.toString()
    require(isConsumerVersion(version)) {
        "Expected an SDK version with safe Maven coordinates"
    }
    val supplied = providers.gradleProperty("candidateRepo").orNull?.let(::File)
    require(supplied == null || supplied.isAbsolute) { "candidateRepo must be an absolute Maven repository root" }
    val output = layout.buildDirectory.dir("consumer-verification").get().asFile
    output.mkdirs()
    val work = Files.createTempDirectory(output.toPath(), "candidate-").toFile()
    val source = (supplied ?: layout.buildDirectory.dir("repository").get().asFile).canonicalFile
    val location = "$consumerGroupPath/$version"
    val repository = work.resolve("repository")
    val originals = listOf(".pom", ".jar", "-sources.jar", "-javadoc.jar")
        .map { source.resolve("$location/mxc-$version$it") }
        .associateWith {
            require(it.isFile && it.toPath().toRealPath() == it.toPath()) { "Missing or noncanonical Maven artifact $it" }
            consumerHash(it)
        }
    val installed = originals.mapKeys { (file, _) ->
        val destination = repository.resolve("$location/${file.name}")
        file.copyTo(destination)
        destination
    }
    val jar = repository.resolve("$location/mxc-$version.jar")
    val home = consumerJavaHome()
    val jvmRelease = consumerToolVersion("java")
    val fixtures = projectDir.resolve("src/consumerTest")
    val maven = consumerMaven(home, work, repository)
    // Resolve the Maven dependency closure as an external user would, starting from an empty local repository.
    val resolveProject = work.resolve("maven-resolve").apply { mkdirs() }
    renderConsumerPom(fixtures, version, jvmRelease, resolveProject)
    val classpathFile = resolveProject.resolve("classpath.txt")
    maven.execute(resolveProject, "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
        "-DincludeScope=runtime", "-Dmdep.outputFile=$classpathFile")
    val classpath = classpathFile.readText().trim()
    check(classpath.split(File.pathSeparator).map { File(it).canonicalFile }.count { it == jar.canonicalFile } == 1) {
        "Maven must resolve exactly the installed candidate JAR"
    }
    val (runtime, library) = consumerHost()
    val pins = JsonSlurper().parse(projectDir.resolve("src/native/pins.json")) as Map<*, *>
    val (manifestSha, librarySha) = inspectConsumerRuntime(jar, version, runtime, library,
        pins["nativeVersion"] as String, pins["upstreamCommit"] as String)
    return ConsumerCandidate(jar, version, classpath, runtime, library, librarySha, manifestSha,
        work, jvmRelease, home, fixtures, maven, originals, installed)
}

/** Bind the packaged native library and source pins to a unique runtime manifest. */
internal fun inspectConsumerRuntime(
    jar: File, version: String, runtime: String, library: String,
    nativeVersion: String, upstreamCommit: String
): ConsumerRuntimeIdentity = ZipFile(jar).use { archive ->
        val prefix = "$runtimeResources$runtime/"
        val names = archive.entries().asSequence().map { it.name }.toList()
        /** Reads a uniquely named archive entry, rejecting missing entries and duplicate ZIP names. */
        fun read(name: String): ByteArray {
            check(names.count { it == name } == 1) { "Expected one packaged resource: $name" }
            return archive.getInputStream(archive.getEntry(name)).use { it.readBytes() }
        }
        val raw = read(prefix + "runtime.json")
        val manifest = JsonSlurper().parse(raw) as Map<*, *>
        check(manifest["runtimeId"] == runtime && manifest["sdkVersion"] == version &&
            manifest["nativeVersion"] == nativeVersion && manifest["upstreamCommit"] == upstreamCommit) {
            "Unexpected native manifest identity"
        }
        val index = JsonSlurper().parse(read(runtimeResources + "expected-runtimes.json")) as Map<*, *>
        val runtimes = index["runtimes"] as Map<*, *>
        val manifestHash = consumerHash(raw)
        check(index["sdkVersion"] == version && (runtimes[runtime] as? Map<*, *>)?.get("manifestSha256") == manifestHash) {
            "The selected native manifest does not match the runtime index"
        }
        val entries = (manifest["files"] as List<*>).map { it as Map<*, *> }
        val libraryHash = consumerHash(read(prefix + library))
        check(entries.single { it["role"] == "shared-library" }.let {
            it["path"] == library && it["sha256"] == libraryHash
        }) { "Native library does not match its packaged manifest" }
        ConsumerRuntimeIdentity(manifestHash, libraryHash)
}

/** Provide the same installed-candidate verification path to host-specific tests. */
fun Project.withConsumerCandidate(action: (ConsumerCandidate) -> Unit) {
    val candidate = currentConsumerCandidate()
    action(candidate)
    candidate.assertFiles()
}

/** Reuses the same independently resolved candidate for each consumer task in this build. */
private fun Project.currentConsumerCandidate(): ConsumerCandidate {
    val state = extensions.getByType(ConsumerTaskState::class.java)
    return state.candidate ?: resolveConsumerCandidate().also { state.candidate = it }
}

/** Checks the hashes of the original candidate and installed Maven files after consumption. */
internal fun ConsumerCandidate.assertFiles() {
    (originalFiles + installedFiles).forEach { (file, digest) ->
        check(consumerHash(file) == digest) { "A verified consumer artifact changed: $file" }
    }
}

/** Writes the independent Maven test project with the selected SDK version and Java release. */
private fun renderConsumerPom(fixtures: File, version: String, release: String, project: File) {
    val template = fixtures.resolve("maven/pom.xml").readText()
    project.resolve("pom.xml").writeText(template.replace("@MXC_VERSION@", version).replace("@JAVA_RELEASE@", release))
}

/** Exercise the image's own cache without giving it an untrusted ancestor. */
internal fun withConsumerPrivateCache(block: (File) -> Unit) {
    val parent = System.getenv("MXC_PRIVATE_TMPDIR") ?: if (consumerWindows) System.getenv("LOCALAPPDATA") else null
    val root = File(parent ?: System.getProperty("user.home")).canonicalFile
    val cache = Files.createTempDirectory(root.toPath(), ".korda-consumer-").toFile()
    try {
        block(cache)
    } finally {
        cache.walkBottomUp().forEach { file ->
            if (consumerWindows && file.isFile) file.setWritable(true)
        }
        check(cache.deleteRecursively()) { "Could not remove consumer cache $cache" }
    }
}

/**
 * Verifies the reported library path, cache isolation and SHA-256, then records file identity for
 * warm runs.
 */
internal fun ConsumerCandidate.verifyLoaded(cache: File, location: String): Pair<Any?, Long> {
    val root = cache.resolve("izuloom/korda-mxc/v1/$version")
    val expected = root.resolve("$runtimeId/$manifestSha256/$libraryPath")
    check(root.list().orEmpty().toSet() == setOf(runtimeId)) { "Loader extracted another native runtime" }
    check(root.resolve(runtimeId).list().orEmpty().toSet() == setOf(manifestSha256, "$manifestSha256.lock")) {
        "The loader materialized another native manifest"
    }
    check(File(location).absoluteFile == expected && expected.canonicalFile == expected)
    val owner = if (consumerWindows) null else Files.getOwner(cache.toPath(), LinkOption.NOFOLLOW_LINKS)
    for (file in cache.walkTopDown()) {
        check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile == file.absoluteFile) {
            "A native cache path redirects elsewhere: $file"
        }
        if (!consumerWindows) {
            val mode = Files.getAttribute(file.toPath(), "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
            check(mode and 63 == 0 && Files.getOwner(file.toPath(), LinkOption.NOFOLLOW_LINKS) == owner) {
                "Native cache path permits access by another user: $file"
            }
        }
    }
    check(consumerHash(expected) == librarySha256) { "The SDK loaded a different native library" }
    val attributes = Files.readAttributes(expected.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    return attributes.fileKey() to attributes.lastModifiedTime().toMillis()
}

/** Run a fresh JVM and then a second invocation against its exact cache. */
private fun ConsumerCandidate.coldAndWarm(command: List<String>, verifyText: (String) -> Unit) = withConsumerPrivateCache { cache ->
    val environment = mapOf("XDG_CACHE_HOME" to cache.path)
    val first = consumerProcess(work, command, environment, timeout = 120).output
    verifyText(first)
    val marker = "MXC_LOADED_LIBRARY "
    val path = first.lineSequence().single { it.startsWith(marker) }.removePrefix(marker)
    val identity = verifyLoaded(cache, path)
    val second = consumerProcess(work, command, environment, timeout = 120).output
    verifyText(second)
    check(second.lineSequence().single { it.startsWith(marker) }.removePrefix(marker) == path)
    check(verifyLoaded(cache, path) == identity) { "Warm JVM replaced the verified SDK runtime" }
}

/** Builds a JVM invocation with native access scoped to the selected module or classpath. */
internal fun ConsumerCandidate.javaCommand(
    named: Boolean, classes: String, main: String, module: String, vararg arguments: String
): List<String> = listOf(consumerTool(javaHome, "java"), "-ea") +
    if (named) listOf("--enable-native-access=$consumerModule", "--module-path", classes, "-m", "$module/$main") + arguments
    else listOf("--enable-native-access=ALL-UNNAMED", "-cp", classes, main) + arguments

/** Runs a standalone Gradle project against the same staged Maven repository. */
private fun Project.verifyGradleConsumer(candidate: ConsumerCandidate, source: File) {
    val gradleProject = candidate.work.resolve("gradle-consumer").apply { mkdirs() }
    candidate.fixtures.resolve("gradle").copyRecursively(gradleProject)
    source.copyRecursively(gradleProject.resolve("src/main/java"))
    val wrapper = rootProject.file("gradle/wrapper/gradle-wrapper.jar")
    val repository = candidate.work.resolve("repository")
    val command = listOf(consumerTool(candidate.javaHome, "java"), "-cp", wrapper.path,
        "org.gradle.wrapper.GradleWrapperMain", "--no-daemon",
        "--gradle-user-home", gradle.gradleUserHomeDir.path, "-p", gradleProject.path,
        "-PconsumerRepo=$repository", "-PcandidateVersion=${candidate.version}",
        "-PcandidateSha256=${candidate.jarHash}", "-PjavaRelease=${candidate.jvmRelease}", "runGradleConsumer")
    consumerProcess(gradleProject, command, mapOf("JAVA_HOME" to candidate.javaHome.path), timeout = 420)
}

/** Test the staged Maven coordinate with independent Java and Kotlin callers. */
private fun Project.verifyConsumerJvm(candidate: ConsumerCandidate) {
    val mavenClasspath = candidate.work.resolve("java-classpath").apply { mkdirs() }
    val mavenJpms = candidate.work.resolve("java-jpms").apply { mkdirs() }
    val java = mavenClasspath.resolve("src/main/java")
    candidate.fixtures.resolve("java/consumer").copyRecursively(java.resolve("consumer"))
    val kotlin = candidate.work.resolve("kotlin-src")
    candidate.fixtures.resolve("kotlin").copyRecursively(kotlin)
    val count = writeConsumerDeclarations(candidate.fixtures.resolve("api/declarations.json"),
        java.resolve("consumer/AllPublicJava.java"), kotlin.resolve("AllPublicKotlin.kt"))
    val modularSrc = mavenJpms.resolve("src/main/java")
    java.copyRecursively(modularSrc)
    candidate.fixtures.resolve("java/module-info.java").copyTo(modularSrc.resolve("module-info.java"))
    for ((project, named) in listOf(mavenClasspath to false, mavenJpms to true)) {
        renderConsumerPom(candidate.fixtures, candidate.version, candidate.jvmRelease, project)
        candidate.maven.execute(project, "compile")
        val classes = consumerClasspath(project.resolve("target/classes"), candidate.classpath)
        consumerProcess(candidate.work, candidate.javaCommand(named, classes, "consumer.ValueSmoke", "mxc.consumer"))
        val command = candidate.javaCommand(named, classes, "consumer.RuntimeSmoke", "mxc.consumer",
            candidate.version, candidate.jarHash)
        candidate.coldAndWarm(command) {
            check("runtime=${candidate.runtimeId}" in it && "candidateSha256=${candidate.jarHash}" in it)
        }
    }
    val compiler = consumerKotlin(candidate.javaHome)
    val classes = candidate.work.resolve("kotlin-classes")
    compiler.compile(candidate.work, candidate.classpath, classes, kotlin.listFiles().orEmpty().sorted())
    val kotlinClasspath = consumerClasspath(classes, candidate.classpath, compiler.stdlib)
    candidate.coldAndWarm(candidate.javaCommand(false, kotlinClasspath, "consumer.KotlinUsageKt", "mxc.consumer",
        candidate.version, candidate.runtimeId, candidate.librarySha256)) {}
    checkConsumerNegatives(candidate, compiler)
    verifyGradleConsumer(candidate, java)
    candidate.assertFiles()
    logger.lifecycle("Verified $count Java and Kotlin public declarations and the installed SDK on ${candidate.runtimeId}")
}

/** Register the consumer tasks shared by local builds and CI. */
fun Project.configureConsumers() {
    val module = this
    val external = providers.gradleProperty("candidateRepo").isPresent
    val state = ConsumerTaskState()
    extensions.add("mxcConsumerTaskState", state)
    val desktop = !System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("linux")
    val jvm = tasks.register("checkConsumers") {
        group = "verification"
        description = "Check Java, Kotlin, Maven and Gradle callers of the staged SDK."
        if (!external) dependsOn("stageMaven")
        doLast {
            layout.buildDirectory.file("receipts/${consumerHost().first}.json").get().asFile.delete()
            module.verifyConsumerJvm(module.currentConsumerCandidate())
        }
    }
    val aot = tasks.register("checkAotResources") {
        group = "verification"
        description = "Compile and execute classpath and JPMS images of the installed SDK."
        if (!external) dependsOn("stageMaven")
        mustRunAfter(jvm)
        doLast { state.aotModes = module.verifyConsumerAot(module.currentConsumerCandidate()) }
    }
    val verify = tasks.register("verifyConsumer") {
        group = "verification"
        description = "Verify the resolved Maven candidate and record matching-host evidence."
        dependsOn(jvm, aot)
        if (desktop) dependsOn("checkPlatform")
        doLast {
            val product = module.currentConsumerCandidate()
            val parity = if (desktop) module.readConsumerNativeParity(product.runtimeId, product.jar, product.librarySha256)
                else emptyMap()
            product.assertFiles()
            val receipt = layout.buildDirectory.file("receipts/${product.runtimeId}.json").get().asFile
            val record = mapOf(
                "runtimeId" to product.runtimeId,
                "version" to product.version,
                "files" to product.originalFiles.mapKeys { (file, _) -> file.name },
                "javaModes" to consumerModes,
                "nativeImageModes" to checkNotNull(state.aotModes),
                "kotlinExecuted" to true,
                "gradleExecuted" to true,
                "loadedNativeSha256" to product.librarySha256,
                "runtimeManifestSha256" to product.manifestSha256,
                "platformParity" to parity
            )
            receipt.parentFile.mkdirs()
            receipt.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(record)) + "\n")
            logger.lifecycle("Verified ${product.runtimeId} Maven consumer for candidate ${product.jarHash}")
        }
    }
    tasks.register("checkPackage") {
        group = "verification"
        description = "Qualify the package by running the independent consumer checks."
        dependsOn(verify)
    }
    tasks.register("checkExamples") {
        group = "verification"
        description = "Compile and execute the public SDK examples."
        if (!external) dependsOn("stageMaven")
        doLast { module.verifyConsumerExamples(module.currentConsumerCandidate()) }
    }
}
