package korda

import groovy.json.JsonOutput
import org.gradle.api.Project
import java.io.File
import java.util.zip.ZipFile

/** Runs the Windows probes against the same installed Maven candidate used for native parity. */
internal fun Project.configureWindowsPerformance() {
    val module = this
    val report = layout.buildDirectory.file("reports/performance/windows-x86_64/summary.json")
    tasks.register("windowsPerformanceTest") {
        group = "verification"
        description = "Measure ProcessContainer through the Windows C ABI, JVM and Native Image."
        if (consumerWindows) dependsOn("checkPlatform", "generateBindings")
        inputs.dir("src/performanceTest/windows")
        inputs.files("src/performanceTest/c/windows_benchmark.c", "src/performanceTest/c/windows_monitor.c")
        outputs.file(report)
        outputs.upToDateWhen { false }
        onlyIf("Windows x64 performance requires ProcessContainer") { consumerWindows }
        doLast {
            val target = report.get().asFile
            if (target.exists()) check(target.delete()) { "Cannot remove stale measurement report" }
            module.withConsumerCandidate { candidate ->
                val parity = module.readConsumerNativeParity(candidate.runtimeId, candidate.jar, candidate.librarySha256)
                val available = parity.getValue("backendAvailable") as Boolean
                val series = module.measureWindows(candidate, available)
                candidate.assertFiles()
                val summary = mapOf(
                    "runtime" to candidate.runtimeId, "backend" to "processcontainer",
                    "jarSha256" to candidate.jarHash, "librarySha256" to candidate.librarySha256,
                    "status" to if (available) "measured" else "backend-unavailable",
                    "parity" to parity["scenarios"], "series" to series,
                )
                target.parentFile.mkdirs()
                target.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(summary)) + "\n")
                if (!available) {
                    logger.warn("ProcessContainer unavailable in C, JVM and Native Image. No timings collected.")
                    check(module.providers.gradleProperty("allowUnavailableProcessContainer").orNull == "true") {
                        "Windows performance measurements require a usable ProcessContainer backend"
                    }
                }
            }
        }
    }
}

/** A wave completes only when every worker has returned the exact expected binary data. */
internal data class WindowsWorkload(
    val name: String, val bytes: Int, val width: Int = 1, val dual: Boolean = false,
    val warmups: Int = 5, val iterations: Int = 30,
)

private val windowsWorkloads = listOf(
    WindowsWorkload("empty", 0, warmups = 10, iterations = 50),
    WindowsWorkload("4KiB", 4096),
    WindowsWorkload("1MiB", 1024 * 1024),
    WindowsWorkload("dual-16MiB", 16 * 1024 * 1024, dual = true, warmups = 3, iterations = 20),
    WindowsWorkload("concurrent-8", 65536, width = 8, dual = true),
    WindowsWorkload("concurrent-32", 65536, width = 32, dual = true, warmups = 3, iterations = 20),
)

/** Builds all launchers once and times them separately to avoid cross-mode CPU contention. */
private fun Project.measureWindows(candidate: ConsumerCandidate, available: Boolean): Map<String, PerformanceJson> {
    val work = candidate.work.resolve("performance").apply { mkdirs() }
    val env = nativeSettings().cEnvironment()
    val compiler = checkNotNull(nativeWhich("cl.exe", env)) { "MSVC x64 is required" }
    val headers = layout.buildDirectory.dir("generated/abi").get().asFile
    /** Compile the workload, reference or monitor using the same release settings. */
    fun compile(path: String): File {
        val source = file("src/$path.c")
        val output = work.resolve(source.nameWithoutExtension + ".exe")
        consumerProcess(work, listOf(compiler.toString(), "/nologo", "/W4", "/WX", "/MT", "/std:c11",
            "/O2", "/I$headers", "/Fe:$output", source.path), env)
        return output
    }
    val workload = compile("nativeTest/c/windows-workload")
    val monitor = compile("performanceTest/c/windows_monitor")
    val reference = compile("performanceTest/c/windows_benchmark")
    val dll = work.resolve("mxc_ffi.dll")
    ZipFile(candidate.jar).use { jar ->
        val entry = jar.getEntry("META-INF/korda-mxc/${candidate.runtimeId}/${candidate.libraryPath}")
        jar.getInputStream(entry).use { input -> dll.outputStream().use { input.copyTo(it) } }
    }
    check(consumerHash(dll) == candidate.librarySha256)
    val classes = work.resolve("classes")
    val main = "WindowsPerformanceProbe"
    compileConsumerJava(candidate, classes, listOf(file("src/performanceTest/windows/$main.java")))
    val cp = consumerClasspath(classes, candidate.classpath)
    val options = listOf("--enable-native-access=ALL-UNNAMED", "-cp", cp, main)
    logger.lifecycle("Building Windows performance Native Image for Maven candidate {}", candidate.jarHash)
    val image = buildConsumerImage(candidate, options, work.resolve("windows-probe"), env)
    val modes = mapOf(
        "native" to listOf(reference.path, dll.path),
        "jvm" to listOf(consumerTool(candidate.javaHome, "java")) + options + candidate.librarySha256,
        "native-image" to listOf(image.path, candidate.librarySha256),
    )
    val results = linkedMapOf<String, PerformanceJson>()
    val requests = listOf("binary", "dual").associateWith { kind ->
        val request = mapOf("version" to "1.0.0", "containment" to "processcontainer",
            "filesystem" to mapOf("readonlyPaths" to listOf(workload.canonicalPath)),
            "process" to mapOf("commandLine" to "\"$workload\" $kind", "timeout" to 60000))
        work.resolve("$kind.json").apply { writeText(JsonOutput.toJson(request)) }
    }
    for ((mode, launcher) in modes) {
        withConsumerPrivateCache { cache ->
            val environment = mapOf("XDG_CACHE_HOME" to cache.path)
            val suffix = if (mode == "native") emptyList() else listOf(mode)
            if (!available) {
                val command = launcher + listOf(requests.getValue("binary").path, "unavailable") + suffix
                val result = consumerProcess(work, command, environment, timeout = 90)
                check(result.output.trim() == "BACKEND_UNAVAILABLE") { "Unexpected $mode result: ${result.output}" }
                return@withConsumerPrivateCache
            }
            for (case in windowsWorkloads) {
                val id = "$mode/${case.name}"
                val request = requests.getValue(if (case.dual) "dual" else "binary")
                val metrics = work.resolve("$mode-${case.name}.txt")
                val command = listOf(monitor.path, "600", metrics.path) + launcher +
                    listOf(request.path, case.bytes, case.width, case.warmups, case.iterations).map { it.toString() } + suffix
                val output = consumerProcess(work, command, environment, timeout = 630).output
                val result = windowsMeasurements(case, output, metrics.readText())
                results[id] = result
                logger.lifecycle("Windows {} wave latency (ns) {}", id, result["latencyNanos"])
            }
        }
    }
    check(consumerHash(dll) == candidate.librarySha256)
    return results
}

/** Rejects incomplete runs, invalid monitor counters and partial stdout or stderr transfers. */
internal fun windowsMeasurements(case: WindowsWorkload, output: String, metrics: String): PerformanceJson {
    val lines = output.trimEnd().lines()
    require(lines.size == case.warmups + case.iterations && lines.take(case.warmups).all { it == "WARMUP" }) {
        "Unexpected Windows benchmark records: ${output.takeLast(1024)}"
    }
    val stdout = case.bytes.toLong() * case.width
    val stderr = if (case.dual) stdout else 0L
    val elapsed = lines.drop(case.warmups).map { line ->
        val fields = line.split(' ')
        require(fields.size == 4 && fields[0] == "SAMPLE" && fields[2].toLong() == stdout &&
            fields[3].toLong() == stderr) { "Invalid Windows sample: $line" }
        fields[1].toLong().also { require(it > 0) }
    }
    val counters = metrics.trim().split(' ').map(String::toLong)
    require(counters.size == 5 && counters[0] >= elapsed.sum() && counters[1] >= 0 && counters.drop(2).all { it > 0 })
    val names = listOf("wallNanos", "cpuNanos", "peakWorkingSetBytes", "peakHandles", "samples")
    return mapOf("inputBytesPerProcess" to case.bytes, "width" to case.width, "warmups" to case.warmups,
        "stdoutBytesPerWave" to stdout, "stderrBytesPerWave" to stderr, "launcher" to names.zip(counters).toMap(),
        "samplesNanos" to elapsed, "latencyNanos" to performanceDistribution(elapsed),
        "outputBytesPerSecond" to performanceDistribution(elapsed.map { (stdout + stderr) * 1e9 / it }))
}
