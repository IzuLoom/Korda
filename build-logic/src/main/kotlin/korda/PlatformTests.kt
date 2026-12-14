package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/** Registers the installed artifact parity task and the producer-side ABI checks. */
fun Project.configurePlatformTests() {
    val external = providers.gradleProperty("candidateRepo").isPresent
    val output = layout.buildDirectory.dir("reports/platform")
    tasks.register("checkPlatform") {
        group = "verification"
        description = "Compare the installed SDK's platform behavior with its raw native library."
        if (!external) dependsOn("stageMaven")
        inputs.dir("src/nativeTest")
        onlyIf("this check covers Windows ProcessContainer and macOS Seatbelt") {
            NativeRuntime.host() != NativeRuntime.LINUX
        }
        doLast {
            withConsumerCandidate { candidate ->
                val report = output.get().asFile.apply { mkdirs() }
                val work = Files.createTempDirectory(report.toPath(), "parity-").toFile()
                val evidence = checkConsumerNativeParity(work, candidate.classpath, candidate.runtimeId, candidate.librarySha256) +
                    mapOf("jarSha256" to consumerHash(candidate.jar))
                report.resolve("parity.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(evidence)) + "\n")
            }
        }
    }
    configurePlatformAbi()
}

/** Reuses the parity check only for the same installed JAR, runtime and native bytes. */
internal fun Project.readConsumerNativeParity(runtimeId: String, candidate: File, librarySha256: String): Map<String, Any?> {
    val report = layout.buildDirectory.file("reports/platform/parity.json").get().asFile
    val evidence = nativeObject(JsonSlurper().parse(report))
    check(evidence["runtime"] == runtimeId && evidence["jarSha256"] == consumerHash(candidate)
            && evidence["librarySha256"] == librarySha256) {
        "The platform parity result was not recorded against the exact installed candidate"
    }
    return evidence
}

/** Resolves the JDK selected by the module for all platform probe processes. */
internal fun Project.platformJdk(): File =
    extensions.getByType<JavaToolchainService>().launcherFor(extensions.getByType<JavaPluginExtension>().toolchain)
        .get().metadata.installationPath.asFile

/** Returns the requested JDK executable using the selected host convention. */
internal fun platformTool(home: File, name: String): String =
    home.resolve("bin/" + name + NativeRuntime.host().executableSuffix).absolutePath

/** Compares the SDK and independent C ABI using the exact same installed native bytes. */
fun Project.checkConsumerNativeParity(
    work: File,
    classpath: String,
    runtimeId: String,
    librarySha256: String,
): Map<String, Any> {
    val settings = nativeSettings()
    val runtime = settings.runtime
    require(runtime.id == runtimeId && runtime != NativeRuntime.LINUX) {
        "Expected the installed platform parity candidate for " + runtime.id + ", observed " + runtimeId
    }
    work.mkdirs()
    val nativeTests = file("src/nativeTest")
    val classes = work.resolve("classes").apply { mkdirs() }
    val fixture = work.resolve("fixture").apply { mkdirs() }
    val installed = work.resolve(runtime.library)
    installed.writeBytes(installedPlatformLibrary(classpath, runtime).also { bytes ->
        check(consumerHash(bytes) == librarySha256) { "Installed native library digest differs from the candidate receipt" }
    })
    val windows = runtime == NativeRuntime.WINDOWS
    val jdk = platformJdk()
    val sourceNames = listOf("PlatformNative", "Observations") +
        if (windows) listOf("WindowsReference", "ProcessContainer", "WindowsDeadline", "WindowsPipeWaitTest", "WindowsPipeTest")
        else listOf("SeatbeltReference", "Seatbelt", "MacExitPollTest", "MacPipeWakeupTest", "MacPipeTest")
    consumerProcess(work, listOf(platformTool(jdk, "javac"), "--release", "25", "-encoding", "UTF-8",
        "-Xlint:all", "-Werror", "-cp", classpath, "-d", classes.absolutePath) +
        sourceNames.map { nativeTests.resolve("java/$it.java").absolutePath })

    val java = listOf(platformTool(jdk, "java"), "--enable-native-access=ALL-UNNAMED", "-Dstdout.encoding=UTF-8",
        "-cp", classes.absolutePath + File.pathSeparator + classpath)
    val native: String
    val sdkCommand: List<String>
    val scenarios: List<String>
    if (windows) {
        val environment = settings.cEnvironment()
        val compiler = nativeWhich("cl.exe", environment) ?: error("MSVC x64 must be available")
        val workload = fixture.resolve("mxc workload.exe")
        consumerProcess(fixture, listOf(compiler.toString(), "/nologo", "/W4", "/WX", "/MT", "/std:c11",
            "/Fe:" + workload.absolutePath, nativeTests.resolve("c/windows-workload.c").absolutePath),
            environment = environment, timeout = 45)
        val marker = fixture.resolve("policy marker 界.bin")
        marker.writeText("mxc-windows-policy-control\r\n")
        writeWindowsRequests(fixture, workload, marker)
        native = consumerProcess(work, java + listOf("acceptance.platform.WindowsReference",
            installed.absolutePath, fixture.absolutePath, settings.pins.nativeVersion), timeout = 120).output
        val expected = listOf("separate", "binary", "timeout", "timeout-exact", "read-allowed", "read-denied",
            "pty-unsupported", "backend-unavailable")
        scenarios = expected.filter { scenario -> native.lineSequence().any { it.startsWith("$scenario ") } }
        check(scenarios == listOf("backend-unavailable") ||
            scenarios.containsAll(expected.filterNot { it == "read-denied" || it == "backend-unavailable" }) &&
            "backend-unavailable" !in scenarios) { "Incomplete native ProcessContainer observations:\n$native" }
        if (providers.gradleProperty("requireProcessContainer").orNull == "true") {
            check("backend-unavailable" !in scenarios) { "This Windows host does not provide a usable ProcessContainer tier" }
        }
        sdkCommand = java + listOf("ProcessContainer", fixture.absolutePath) + scenarios
    } else {
        val cc = nativeWhich("cc") ?: error("Apple Clang must be available on PATH")
        consumerProcess(fixture, listOf(cc.toString(), "-std=c11", "-Wall", "-Wextra", "-Werror", "-fsyntax-only",
            nativeTests.resolve("c/posix-probe.c").absolutePath), timeout = 45)
        val marker = fixture.resolve("policy-marker").canonicalFile
        marker.writeText("seatbelt-policy-control\n")
        val read = "/bin/cat '" + marker.path.replace("'", "'\"'\"'") + "'"
        native = consumerProcess(work, java + listOf("acceptance.platform.SeatbeltReference", installed.absolutePath,
            marker.path, read, settings.pins.nativeVersion), timeout = 120).output
        scenarios = listOf("separate", "binary", "pty", "timeout", "read-allowed", "read-denied")
        check(platformRows(native).map { it.substringBefore(' ') }.sorted() == scenarios.sorted()) {
            "Incomplete native Seatbelt observations:\n$native"
        }
        sdkCommand = java + listOf("Seatbelt", marker.path, read)
    }

    var actual = emptyList<String>()
    withConsumerPrivateCache { cache ->
        val sdk = consumerProcess(work, sdkCommand, environment = mapOf("XDG_CACHE_HOME" to cache.absolutePath),
            timeout = 120).output
        val loaded = platformRows(sdk).single { it.startsWith("library ") }
            .removePrefix("library ").let { File(it).toPath().toRealPath() }
        check(loaded.startsWith(cache.toPath().toRealPath()) && nativeDigest(loaded) == librarySha256) {
            "The SDK did not load the verified native library from the private cache"
        }
        actual = platformRows(sdk).filterNot { it.startsWith("library ") }
    }
    val reference = platformRows(native)
    check(actual.sorted() == reference.sorted()) {
        "The packaged SDK differs from its native C ABI.\nNative: $reference\nJava: $actual"
    }
    logger.lifecycle("Verified {} with native digest {} and scenarios {}", runtimeId, librarySha256, scenarios.joinToString())
    return mapOf("scenarios" to scenarios, "runtime" to runtimeId, "librarySha256" to librarySha256,
        "backendAvailable" to ("backend-unavailable" !in scenarios), "native" to reference, "java" to actual)
}

/** Retains each populated observation row, normalizing trailing whitespace. */
private fun platformRows(output: String): List<String> =
    output.lineSequence().filter(String::isNotBlank).map(String::trimEnd).toList()

/** Extracts precisely one installed native runtime across the consumer classpath. */
private fun installedPlatformLibrary(classpath: String, runtime: NativeRuntime): ByteArray {
    val entryName = "META-INF/korda-mxc/" + runtime.id + "/native/" + runtime.library
    return classpath.split(File.pathSeparator).map(::File).filter { it.extension == "jar" }.flatMap { file ->
        ZipFile(file).use { jar ->
            jar.entries().asSequence().filter { it.name == entryName }.map { entry ->
                jar.getInputStream(entry).use { it.readBytes() }
            }.toList()
        }
    }.single()
}

/** Writes the exact equivalent requests consumed by the native and SDK fixture programs. */
private fun writeWindowsRequests(directory: File, executable: File, marker: File) {
    val exe = executable.canonicalPath
    val data = marker.canonicalPath
    for (name in listOf("separate", "binary", "timeout", "timeout-exact", "read-allowed", "read-denied")) {
        val timed = name == "timeout" || name == "timeout-exact"
        val command = "\"$exe\" " + when {
            timed -> "sleep"
            name.startsWith("read-") -> "read \"$data\""
            else -> name
        }
        val filesystem = mutableMapOf("readonlyPaths" to if (name == "read-allowed") listOf(exe, data) else listOf(exe))
        if (name == "read-denied") filesystem["deniedPaths"] = listOf(data)
        val request = linkedMapOf("version" to "1.0.0",
            "containment" to if (name == "separate") "processcontainer" else "process",
            "filesystem" to filesystem,
            "process" to mapOf("commandLine" to command, "timeout" to if (timed) 500 else 10000))
        directory.resolve("$name.command").writeText(command)
        directory.resolve("$name.json").writeText(JsonOutput.toJson(request))
    }
}
