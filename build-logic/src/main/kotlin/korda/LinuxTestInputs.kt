package korda

import groovy.json.JsonSlurper
import java.io.File.pathSeparator
import java.nio.file.Path
import java.time.Duration
import java.util.jar.JarFile
import kotlin.io.path.*

/** Load structured fixture evidence. */
@Suppress("UNCHECKED_CAST")
internal fun linuxJson(text: String): Map<String, Any?> = JsonSlurper().parseText(text) as Map<String, Any?>

/** Read a JSON array consisting of structured rows. */
@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.linuxObjects(key: String): List<Map<String, Any?>> = getValue(key) as List<Map<String, Any?>>

/** Read one required integer observation. */
internal fun Map<String, Any?>.linuxInt(key: String): Int = (getValue(key) as Number).toInt()

/** Compile these test sources against the exact staged candidate. */
internal fun LinuxTestInputs.compile(sources: List<Path>, extra: List<Path>, destination: Path, env: Map<String, String>) {
    destination.createDirectories()
    LinuxHost.run(listOf(javac.toString(), "--release", "25", "-encoding", "UTF-8", "-Xlint:all", "-Werror",
        "-cp", (listOf(jar) + dependencies + extra).joinToString(pathSeparator),
        "-d", destination.toString()) + sources.map(Path::toString),
        destination, env).requireSuccess("Linux test compilation")
}

/** Build a classpath image without loading SDK native state during image construction. */
internal fun LinuxTestInputs.image(
    main: String, classes: Path, work: Path, env: Map<String, String>, candidate: Path = jar,
): Path {
    work.createDirectories()
    val output = work.resolve("probe")
    val cache = work.resolve("construction-cache")
    LinuxHost.run(listOf(nativeImage.toString(), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
        "--enable-native-access=ALL-UNNAMED", "-cp", classpath(classes, candidate), main, output.toString()),
        work, env + ("XDG_CACHE_HOME" to cache.toString()), Duration.ofMinutes(30), log = true).requireSuccess("Native Image $main")
    check(output.isRegularFile() && output.isExecutable()) { "Native Image produced no executable for $main" }
    check(!cache.resolve("izuloom").exists()) { "SDK extraction occurred during Native Image construction" }
    return output
}

/** Put the exact candidate on the scope's test runtime classpath. */
internal fun LinuxTestInputs.classpath(classes: Path, candidate: Path = jar, extra: List<Path> = emptyList()): String =
    (listOf(classes, candidate) + dependencies + extra).distinct().joinToString(pathSeparator)

/** Verify each native resource and build an independent C probe linked to the candidate library. */
internal fun LinuxTestInputs.reference(header: Path, work: Path, env: Map<String, String>): Path {
    val library = work.resolve("libmxc_ffi.so")
    val pins = linuxJson(module.resolve("src/native/pins.json").readText())
    JarFile(jar.toFile()).use { archive ->
        val names = archive.entries().asSequence().map { it.name }.toList()
        check(names.distinct().size == names.size) { "Duplicate files in the candidate JAR" }
        val manifests = names.filter { it.startsWith("META-INF/korda-mxc/") && it.endsWith("/runtime.json") }
        check("META-INF/korda-mxc/linux-x86_64/runtime.json" in manifests)
        val allowed = (pins.getValue("targets") as Map<*, *>).keys
        for (name in manifests) {
            val prefix = name.substringBeforeLast('/') + '/'
            val runtime = prefix.trimEnd('/').substringAfterLast('/')
            val manifest = linuxJson(archive.getInputStream(archive.getJarEntry(name)).use { String(it.readBytes(), Charsets.UTF_8) })
            check(runtime in allowed && manifest["runtimeId"] == runtime && manifest["nativeVersion"] == pins["nativeVersion"] &&
                manifest["upstreamCommit"] == pins["upstreamCommit"]) { "Unexpected native cohort $name" }
            for (entry in manifest.linuxObjects("files")) {
                val path = prefix + entry.getValue("path")
                val content = archive.getInputStream(checkNotNull(archive.getJarEntry(path)) { "Missing resource $path" }).use { it.readBytes() }
                check(linuxSha256(content) == entry["sha256"]) { "Runtime hash differs for $path" }
                if (path == "META-INF/korda-mxc/linux-x86_64/native/libmxc_ffi.so") library.writeBytes(content)
            }
        }
    }
    check(library.isRegularFile()) { "Matching native library lacks a verified manifest" }
    val binary = work.resolve("reference")
    LinuxHost.run(listOf(env["CC"] ?: "cc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-I", header.toString(),
        module.resolve("src/integrationTest/c/linux-replay.c").toString(), library.toString(),
        "-Wl,-rpath,\$ORIGIN", "-o", binary.toString()), work, env).requireSuccess("Independent C reference compilation")
    val version = LinuxHost.run(listOf(binary.toString(), "version"), work, env).requireSuccess("Independent C reference version")
    check(version.stdout.trim() == pins["nativeVersion"]) { "Direct ABI loaded a different engine cohort" }
    return binary
}
