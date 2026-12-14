package korda

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType

internal val consumerWindows = System.getProperty("os.name").startsWith("Windows")
internal const val consumerModule = "io.github.izuloom.korda.mxc"
/** Reads a pinned tool version from the shared version catalog. */
internal fun Project.consumerToolVersion(key: String): String =
    extensions.getByType<VersionCatalogsExtension>().named("libs").findVersion(key).get().requiredVersion

/** Captures a consumer tool's exit status and combined diagnostic output. */
internal data class ConsumerProcess(val exit: Int, val output: String)

/** Run one bounded consumer command. Preserve complete diagnostics, including negative cases. */
internal fun consumerProcess(
    work: File,
    command: List<String>,
    environment: Map<String, String> = emptyMap(),
    timeout: Long = 180,
    expected: Int? = 0
): ConsumerProcess {
    work.mkdirs()
    val log = Files.createTempFile(work.toPath(), "process-", ".log").toFile()
    val builder = ProcessBuilder(command).directory(work).redirectErrorStream(true).redirectOutput(log)
    builder.environment().putAll(environment)
    val process = builder.start()
    if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        process.waitFor(10, TimeUnit.SECONDS)
        error("Timed out after ${timeout}s: ${command.first()}\n${log.readText().takeLast(16000)}")
    }
    val result = ConsumerProcess(process.exitValue(), log.readText())
    check(expected == null || result.exit == expected) {
        "${command.first()} exited ${result.exit}: ${command.drop(1)}\n${result.output.takeLast(24000)}"
    }
    return result
}

/** Returns the lowercase SHA-256 checksum of in-memory artifact bytes. */
internal fun consumerHash(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Streams a candidate file into a SHA-256 digest without loading the file into memory. */
internal fun consumerHash(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { source ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

/** Resolves a tool executable within the selected JDK, including the Windows Native Image binary. */
internal fun consumerTool(home: File, name: String): String =
    when {
        consumerWindows && name == "native-image" -> home.resolve("lib/svm/bin/native-image.exe").absolutePath
        consumerWindows -> home.resolve("bin/$name.exe").absolutePath
        else -> home.resolve("bin/$name").absolutePath
    }

/**
 * Uses a matching installed GraalVM for consumer checks when available, otherwise resolves the
 * Java toolchain.
 */
internal fun Project.consumerJavaHome(): File {
    val release = consumerToolVersion("java")
    return listOfNotNull(providers.environmentVariable("GRAALVM_HOME").orNull, providers.environmentVariable("JAVA_HOME").orNull)
        .map(::File).firstOrNull {
            File(consumerTool(it, "native-image")).isFile && it.resolve("release").readLines().any { line ->
                line.startsWith("JAVA_VERSION=\"$release.") || line == "JAVA_VERSION=\"$release\""
            }
        }
        ?: extensions.getByType<JavaToolchainService>().launcherFor {
            languageVersion.set(JavaLanguageVersion.of(release.toInt()))
        }.get().metadata.installationPath.asFile
}

/** Joins classpath entries using the current host's path separator. */
internal fun consumerClasspath(vararg rows: Any): String = rows.joinToString(File.pathSeparator)

/** Holds the pinned Kotlin compiler and standard library used by independent consumers. */
internal class ConsumerKotlin(
    private val home: File,
    private val compiler: String,
    val stdlib: File,
    private val targetRelease: String
) {
    /** Compile a consumer with the published SDK and strict Java null annotations. */
    fun compile(
        work: File,
        classpath: String,
        target: File,
        source: List<File>,
        expectSuccess: Boolean = true
    ): ConsumerProcess {
        target.mkdirs()
        return consumerProcess(
            work,
            listOf(consumerTool(home, "java"), "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-jdk-home", home.path, "-jvm-target", targetRelease, "-no-stdlib", "-no-reflect",
                "-Xjspecify-annotations=strict", "-Xrender-internal-diagnostic-names",
                "-Werror", "-classpath", consumerClasspath(classpath, stdlib), "-d", target.path) +
                source.map { it.absolutePath },
            timeout = 180,
            expected = if (expectSuccess) 0 else null
        )
    }
}

/** Resolves the pinned Kotlin compiler and its separate runtime library for consumer tests. */
internal fun Project.consumerKotlin(home: File): ConsumerKotlin {
    val version = consumerToolVersion("kotlin")
    val compiler = configurations.detachedConfiguration(
        dependencies.create("org.jetbrains.kotlin:kotlin-compiler-embeddable:$version")
    ).asPath
    val stdlib = configurations.detachedConfiguration(
        dependencies.create("org.jetbrains.kotlin:kotlin-stdlib:$version")
    ).apply { isTransitive = false }.singleFile
    return ConsumerKotlin(home, compiler, stdlib, consumerToolVersion("java"))
}

/** Run Maven as an independent client. The SDK itself was produced by Gradle. */
internal class ConsumerMaven(private val home: File, private val sdk: File, private val repository: File) {
    /** Runs the requested Maven goals inside the fixture project with the isolated repository. */
    fun execute(project: File, vararg arguments: String): String {
        val boot = sdk.resolve("boot").listFiles().orEmpty().single { it.name.startsWith("plexus-classworlds") && it.extension == "jar" }
        val command = listOf(consumerTool(home, "java"), "-Dmaven.home=$sdk",
            "-Dclassworlds.conf=${sdk.resolve("bin/m2.conf")}", "-Dmaven.multiModuleProjectDirectory=$project",
            "-cp", boot.path, "org.codehaus.plexus.classworlds.launcher.Launcher", "-B", "-ntp",
            "-Dmaven.repo.local=$repository")
        return retryDownload("independent Maven dependencies") { attempt ->
            // Force a new resolution after Maven recorded a failed transfer in the isolated repository.
            val refresh = if (attempt > 1) listOf("-U") else emptyList()
            val result = consumerProcess(project, command + refresh + arguments, timeout = 300, expected = null)
            if (result.exit != 0) {
                val message = "Maven ${arguments.joinToString(" ")} failed (${result.exit})\n${result.output.takeLast(24000)}"
                if (isTransientMavenDownloadFailure(result.output)) throw TransientDownloadException(message)
                error(message)
            }
            result.output
        }
    }
}

/** Resolves and verifies the pinned Maven distribution used by the independent consumer. */
internal fun Project.consumerMaven(home: File, work: File, repository: File): ConsumerMaven {
    val version = consumerToolVersion("maven")
    val archive = configurations.detachedConfiguration(
        dependencies.create("org.apache.maven:apache-maven:$version:bin@zip")
    ).apply { isTransitive = false }.singleFile
    check(consumerHash(archive) == consumerToolVersion("mavenSha256")) { "Invalid Maven $version distribution hash" }
    val destination = work.resolve("maven-distribution")
    copy {
        from(zipTree(archive))
        into(destination)
    }
    return ConsumerMaven(home, destination.resolve("apache-maven-$version"), repository)
}
