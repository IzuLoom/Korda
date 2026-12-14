package korda

import groovy.json.JsonOutput
import org.gradle.api.Project
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/** Registers the same Windows qualification locally and on matching hosted runners. */
internal fun Project.configureWindowsPerformance() {
    val module = this
    val output = layout.buildDirectory.dir("reports/performance/windows-x86_64")
    tasks.register("windowsPerformanceTest") {
        group = "verification"
        description = "Measure ProcessContainer through the Windows C ABI, JVM and Native Image."
        if (consumerWindows) dependsOn("checkPlatform", "generateBindings")
        inputs.dir("src/performanceTest/windows")
        inputs.files(fileTree("src/performanceTest/c") { include("windows_*.c") })
        inputs.file("src/nativeTest/c/windows-workload.c")
        outputs.dir(output)
        outputs.upToDateWhen { false }
        onlyIf("Windows x64 performance requires ProcessContainer") { consumerWindows }
        doLast {
            val directory = output.get().asFile.apply { mkdirs() }
            for (name in listOf("summary.json", "samples.jsonl", "correctness.json")) {
                Files.deleteIfExists(directory.resolve(name).toPath())
            }
            module.withConsumerCandidate { candidate ->
                val parity = module.readConsumerNativeParity(candidate.runtimeId, candidate.jar, candidate.librarySha256)
                val tools = module.compileWindowsPerformance(candidate)
                WindowsBenchmark(module, candidate, tools, directory).run(parity)
            }
        }
    }
}

/** Only PTY workloads require a terminal backend. ProcessContainer explicitly rejects PTY admission. */
internal fun windowsPerformanceCases(): List<PerformanceCase> = performanceCases(0).filterNot { it.pty }

/** All launchers share a single Maven candidate, the same workload program and the same policy documents. */
private data class WindowsTools(
    val work: File, val workload: File, val monitor: File, val retention: File, val fixture: File,
    val dll: File, val modes: Map<String, List<String>>,
)

/** Compiles the workload, native reference, lifecycle controls and one JVM/AOT entry point. */
private fun Project.compileWindowsPerformance(candidate: ConsumerCandidate): WindowsTools {
    val work = candidate.work.resolve("performance").apply { mkdirs() }
    val env = nativeSettings().cEnvironment()
    val compiler = checkNotNull(nativeWhich("cl.exe", env)) { "MSVC x64 is required" }
    val headers = layout.buildDirectory.dir("generated/abi").get().asFile
    /** Builds a test executable or test-only DLL with strict x64 compiler checks. */
    fun compile(path: String, shared: Boolean = false): File {
        val source = file("src/$path.c")
        val output = work.resolve(source.nameWithoutExtension + if (shared) ".dll" else ".exe")
        val flags = if (shared) listOf("/LD") else emptyList()
        consumerProcess(work, listOf(compiler.toString(), "/nologo", "/W4", "/WX", "/MT", "/std:c11",
            "/O2", "/I$headers", "/Fe:$output", source.path) + flags, env)
        return output
    }
    val workload = compile("nativeTest/c/windows-workload")
    val monitor = compile("performanceTest/c/windows_monitor")
    val reference = compile("performanceTest/c/windows_benchmark")
    val retention = compile("performanceTest/c/windows_retention_workload")
    val fixture = compile("performanceTest/c/windows_lifetime_fixture", shared = true)
    val dll = work.resolve("mxc_ffi.dll")
    ZipFile(candidate.jar).use { jar ->
        val entry = jar.getEntry("META-INF/korda-mxc/${candidate.runtimeId}/${candidate.libraryPath}")
        jar.getInputStream(entry).use { input -> dll.outputStream().use { input.copyTo(it) } }
    }
    check(consumerHash(dll) == candidate.librarySha256)
    val classes = work.resolve("classes")
    val main = "WindowsPerformanceProbe"
    val sources = file("src/performanceTest/windows").listFiles().orEmpty().filter { it.extension == "java" }.sorted()
    compileConsumerJava(candidate, classes, sources)
    writeLifetimeMetadata(classes.toPath())
    val cp = consumerClasspath(classes, candidate.classpath)
    val options = listOf("--enable-native-access=ALL-UNNAMED", "-cp", cp, main)
    logger.lifecycle("Building Windows performance Native Image for Maven candidate {}", candidate.jarHash)
    val image = buildConsumerImage(candidate, listOf("--initialize-at-run-time=WindowsLifetimeFixture") + options,
        work.resolve("windows-probe"), env)
    val modes = mapOf(
        "native" to listOf(reference.path, dll.path),
        "jvm" to listOf(consumerTool(candidate.javaHome, "java"), "-Xmx256m") + options + candidate.librarySha256,
        "native-image" to listOf(image.path, "-Xmx256m", candidate.librarySha256),
    )
    return WindowsTools(work, workload, monitor, retention, fixture, dll, modes)
}

/** Keeps correctness checks ahead of the timed workloads so a broken fixture fails early. */
private class WindowsBenchmark(
    private val project: Project, private val candidate: ConsumerCandidate,
    private val tools: WindowsTools, private val reports: File,
) {
    private val work = tools.work
    private val cases = windowsPerformanceCases()
    private val sdkModes = listOf("jvm", "native-image")
    private val requests = linkedMapOf<String, File>()
    private val digests = linkedMapOf<String, String>()
    private val resources = linkedMapOf<String, Any>()
    private val measurements = linkedMapOf<String, PerformanceJson>()
    private val controls = linkedMapOf<String, PerformanceJson>()
    private val metrics = work.resolve("metrics.txt")
    private val cacheEnv get() = mapOf("XDG_CACHE_HOME" to cache.path)
    private lateinit var cache: File

    /** Builds one immutable JSON request per command, including the positive and negative EOF pair. */
    private fun request(case: PerformanceCase): File {
        val command = when (case.kind) {
            "empty", "retention" -> case.kind
            "emit" -> "emit ${case.size} ${case.stream}"
            "ping", "duplex" -> "${case.kind} ${case.size}"
            "buffered-control", "ping-buffered" -> "ping-buffered ${case.size}"
            else -> error("Missing Windows implementation for ${case.name}")
        }
        return requests.getOrPut(command) {
            val path = tools.workload.canonicalPath
            val policy = mapOf("version" to "1.0.0", "containment" to "processcontainer",
                "filesystem" to mapOf("readonlyPaths" to listOf(path)),
                "process" to mapOf("commandLine" to "\"$path\" $command", "timeout" to 60000))
            work.resolve("request-${requests.size}.json").apply {
                writeText(JsonOutput.toJson(policy))
                digests[command] = consumerHash(this)
            }
        }
    }

    /** Binds the host and toolchain to the measured artifact and publishes only complete runs. */
    fun run(parity: PerformanceJson) {
        val available = parity.getValue("backendAvailable") as Boolean
        val verifyOnly = project.providers.gradleProperty("performanceVerifyOnly").orNull == "true"
        val baseline = project.providers.gradleProperty("performanceBaseline").orNull?.let(Path::of)
        val repeats = project.providers.gradleProperty("performanceRepeats").orNull
            ?.split(File.pathSeparator)?.map(Path::of).orEmpty()
        require(repeats.isEmpty() || (baseline != null && repeats.size == 2 && repeats.map { it.toRealPath() }.distinct().size == 2))
        val scenarios = parity.getValue("scenarios") as List<*>
        check(if (available) "pty-unsupported" in scenarios else scenarios == listOf("backend-unavailable"))
        val report = linkedMapOf<String, Any?>(
            "runtime" to candidate.runtimeId, "backend" to "processcontainer",
            "jarSha256" to candidate.jarHash, "candidateSha256" to candidate.jarHash,
            "librarySha256" to candidate.librarySha256, "sourceCommit" to releaseHead(project.rootDir.toPath()),
            "parity" to scenarios, "conditions" to mapOf("osVersion" to System.getProperty("os.version"),
                "processors" to Runtime.getRuntime().availableProcessors(), "cpu" to System.getenv("PROCESSOR_IDENTIFIER"),
                "jdk" to consumerHash(candidate.javaHome.resolve("release")), "heapMiB" to 256),
            "unsupportedTerminalCases" to performanceCases(0).filter { it.pty }.map { it.name },
            "verifiedWorkloads" to controls, "independentControls" to resources,
        )
        withConsumerPrivateCache { directory ->
            cache = directory
            resources["embeddedRuntimeResources"] = embedded()
            verify(available)
            report["backendParity"] = sdkModes.associate { "processcontainer/$it" to mapOf(
                "status" to if (available) "passed" else "backend-unavailable", "positiveBackendAcceptance" to available) }
            report["status"] = if (available) "correctness_verified" else "backend-unavailable"
            report["requestDigests"] = digests
            // Per-run paths and PE timestamps vary. Compare the fixture source and effective policy across runs.
            report["policySha256"] = consumerHash(JsonOutput.toJson(listOf("processcontainer", "readonly-executable",
                60000, requests.keys.sorted(), consumerHash(project.file("src/nativeTest/c/windows-workload.c")))).toByteArray())
            validateInputs()
            writePerformanceJson(reports.resolve("correctness.json").toPath(), report)
            if (!verifyOnly) {
                if (available) measure()
                for (mode in sdkModes) {
                    for ((placement, count) in performancePlacements) {
                        if (!available && !placement.startsWith("fixture-")) continue
                        project.logger.lifecycle("Measure Windows {}/{} ({} iterations)", mode, placement, count)
                        val result = cleanup(mode, placement, count)
                        if (available) measurements["$mode/$placement"] = result else resources["$mode/$placement"] = result
                    }
                    val ffm = PerformanceCase("ffm-version/1024-calls", "ffm")
                    val result = probe(mode, ffm)
                    if (available) measurements["$mode/${ffm.name}"] = result else resources["$mode/${ffm.name}"] = result
                }
            }
            validateInputs()
        }
        if (available && !verifyOnly) {
            val raw = reports.resolve("samples.jsonl")
            raw.bufferedWriter().use { writer ->
                measurements.forEach { (series, data) ->
                    writer.appendLine(JsonOutput.toJson(mapOf("series" to series) + data))
                }
            }
            report["series"] = measurements.mapValues { (_, data) ->
                data.filterKeys { it !in setOf("samplesNanos", "launches", "observationsNanos") }
            }
            report["samplesSha256"] = consumerHash(raw)
            report["status"] = "measured"
            report["regressionComparison"] = comparePerformance(report, baseline, repeats)
        }
        if (!available || verifyOnly) report["series"] = emptyMap<String, PerformanceJson>()
        writePerformanceJson(reports.resolve("summary.json").toPath(), report)
        if (!available) {
            project.logger.warn("No ProcessContainer timings. Backend refusal verified in C, JVM and Native Image.")
            check(project.providers.gradleProperty("allowUnavailableProcessContainer").orNull == "true") {
                "Windows performance measurements require a usable ProcessContainer backend"
            }
        }
    }

    /** Confirms the installed DLL, shared policy documents and Maven inputs still match the originals. */
    private fun validateInputs() {
        candidate.assertFiles()
        check(consumerHash(tools.dll) == candidate.librarySha256)
        check(requests.mapValues { consumerHash(it.value) } == digests)
    }

    /** Checks every bundled runtime entry through the compiled image's own resource loader. */
    private fun embedded(): PerformanceJson {
        val inventory = work.resolve("embedded.txt")
        var bytes = 0L
        val entries = ZipFile(candidate.jar).use { jar ->
            jar.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("META-INF/korda-mxc/") }
                .map { entry ->
                    val data = jar.getInputStream(entry).use { it.readBytes() }
                    bytes += data.size
                    "${consumerHash(data)} ${entry.name}"
                }.toList()
        }
        check(entries.isNotEmpty())
        inventory.writeText(entries.joinToString("\n", postfix = "\n"))
        val command = launcher("native-image", "embedded", inventory.path)
        val result = consumerProcess(work, command, cacheEnv)
        check(result.output.trim() == "EMBEDDED ${entries.size} $bytes") { "Unexpected resource inventory: ${result.output}" }
        return mapOf("resourceCount" to entries.size, "uncompressedBytes" to bytes)
    }

    /** Verifies each workload once, plus streaming pressure, EOF controls and physical cleanup. */
    private fun verify(available: Boolean) {
        for (mode in tools.modes.keys) {
            project.logger.lifecycle("Verifying Windows {} workload and cleanup contracts", mode)
            if (available) {
                for (case in cases) {
                    val once = case.copy(warmups = 0, iterations = 1)
                    controls["$mode/${case.name}"] = probe(mode, once)
                }
                val echo = PerformanceCase("interactive/EOF-control", "buffered-control", 65536, warmups = 0, iterations = 1)
                controls["$mode/${echo.name}"] = probe(mode, echo)
                val negative = command(mode, echo.copy(kind = "ping-buffered"))
                val failure = monitored(negative, cacheEnv, expected = null)
                check(failure.exit != 0 && firstBlockTimedOut(failure.output)) {
                    "The $mode interactive control did not require a response before EOF: ${failure.output}"
                }
            } else {
                val result = consumerProcess(work, launcher(mode, request(cases.first()).path, "unavailable"),
                    cacheEnv, timeout = 90)
                check(result.output.trim() == "BACKEND_UNAVAILABLE") { "Unexpected $mode result: ${result.output}" }
            }
            if (mode == "native") continue
            if (available) {
                controls["$mode/${memoryPressureCase.name}"] = probe(mode, memoryPressureCase, constrained = true)
            }
            for (placement in performancePlacements.keys) {
                if (available || placement.startsWith("fixture-")) controls["$mode/$placement"] = cleanup(mode, placement, 1)
            }
        }
    }

    /** Times the exact preflighted cases with separate waves to avoid competition between launchers. */
    private fun measure() {
        for (case in cases) for (mode in tools.modes.keys) {
            val id = "$mode/${case.name}"
            project.logger.lifecycle("Measure Windows {} ({} warmups, {} samples)", id, case.warmups, case.iterations)
            measurements[id] = probe(mode, case)
            if (case.name.startsWith("startup/")) coldLaunches(mode, case)
        }
    }

    /** Appends the SDK mode only for managed launchers. */
    private fun launcher(mode: String, vararg args: String): List<String> =
        tools.modes.getValue(mode) + args + if (mode == "native") emptyList() else listOf(mode)

    /** Encodes workload parameters identically for the C ABI, JVM and Native Image. */
    private fun command(mode: String, case: PerformanceCase): List<String> =
        if (case.kind == "ffm") launcher(mode, "ffm-version")
        else launcher(mode, request(case).path, case.kind, case.size.toString(), case.stream,
            case.width.toString(), case.warmups.toString(), case.iterations.toString())

    /** Bounds the entire process tree and accepts counters only from this invocation. */
    private fun monitored(command: List<String>, env: Map<String, String>, expected: Int? = 0): ConsumerProcess {
        Files.deleteIfExists(metrics.toPath())
        return consumerProcess(work, listOf(tools.monitor.path, "600", metrics.path) + command, env,
            timeout = 630, expected = expected)
    }

    /** Samples the launcher at six quiescent checkpoints during the long-running retention test. */
    private fun probe(mode: String, case: PerformanceCase, constrained: Boolean = false): PerformanceJson {
        val args = command(mode, case).map { if (constrained && it == "-Xmx256m") "-Xmx32m" else it }
        val env = cacheEnv.toMutableMap()
        if (constrained) env["MXC_PERF_STREAM_BYTES"] = memoryPressureBytes.toString()
        if (case.kind == "retention" && case.iterations > 1) {
            val dir = Files.createTempDirectory(work.toPath(), "checkpoints-")
            env["MXC_PERF_RETENTION_DIR"] = dir.toString()
        }
        val result = monitored(args, env)
        return windowsMeasurements(case, result.output, metrics.readText())
    }

    /** Records both user-visible completion and final resource release for each shutdown placement. */
    private fun cleanup(mode: String, placement: String, count: Int): PerformanceJson {
        val file = if (placement.startsWith("fixture-")) tools.fixture else tools.retention
        val result = monitored(launcher(mode, file.path, "lifecycle", placement, count.toString()), cacheEnv)
        return windowsCleanup(placement, count, result.output, metrics.readText())
    }

    /** Separates process startup and SDK opening, including fresh extraction and cache reuse. */
    private fun coldLaunches(mode: String, case: PerformanceCase) {
        val once = case.copy(warmups = 0, iterations = 1)
        val args = command(mode, once)
        for (state in if (mode == "native") listOf("direct") else listOf("cold-cache", "warm-cache")) {
            val times = mutableListOf<PerformanceJson>()
            val opens = mutableListOf<Long>()
            val id = "$mode/cold-launch/$state/${case.name}"
            project.logger.lifecycle("Measure Windows {}", id)
            /** Checks one fresh process against the requested SDK cache before recording wall time. */
            fun launch(directory: File, index: Int) {
                val environment = mapOf("XDG_CACHE_HOME" to directory.path, "MXC_PERF_COLD_LAUNCH" to "1")
                val result = monitored(args, environment)
                val lines = result.output.trimEnd().lines()
                val open = lines.single { it.startsWith("OPEN ") }.removePrefix("OPEN ").toLong()
                val sample = windowsMeasurements(once, lines.filterNot { it.startsWith("OPEN ") }.joinToString("\n"),
                    metrics.readText())
                val counters = sample.objectAt("launcher")
                check(open in 1..(counters.getValue("wallNanos") as Long))
                if (mode != "native") {
                    val path = directory.resolve("izuloom/korda-mxc/v1/${candidate.version}/${candidate.runtimeId}/" +
                        "${candidate.manifestSha256}/${candidate.libraryPath}")
                    candidate.verifyLoaded(directory, path.absolutePath)
                }
                if (index >= 0) {
                    opens.add(open)
                    times.add(counters + ("cacheBytes" to if (mode == "native") 0L else
                        directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }))
                }
            }
            for (index in coldLaunchIterations) {
                if (state == "cold-cache") withConsumerPrivateCache { launch(it, index) } else launch(cache, index)
            }
            val wall = times.map { it.getValue("wallNanos") as Long }
            measurements[id] = mapOf("latencyNanos" to performanceDistribution(wall), "samplesNanos" to wall,
                "cacheBytes" to performanceDistribution(times.map { it.getValue("cacheBytes") as Long }), "launches" to times)
            measurements["$id/open"] = mapOf("latencyNanos" to performanceDistribution(opens), "samplesNanos" to opens)
        }
    }
}
