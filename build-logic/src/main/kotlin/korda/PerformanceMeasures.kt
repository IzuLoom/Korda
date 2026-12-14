package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.*
import kotlin.math.ceil
import kotlin.math.sqrt

internal typealias PerformanceJson = Map<String, Any?>

/** Reads a JSON receipt object without retaining an open stream. */
@Suppress("UNCHECKED_CAST")
internal fun performanceJson(raw: String): PerformanceJson =
    JsonSlurper().parseText(raw) as? PerformanceJson ?: error("Expected a JSON object")

/** Retains compact raw evidence and makes summaries easy to inspect. */
internal fun writePerformanceJson(path: Path, value: Any) {
    path.parent.createDirectories()
    path.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(value)) + "\n")
}

/** Hashes the entire file with bounded memory. */
internal fun performanceHash(path: Path): String =
    path.inputStream().use { source ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) {
            val n = source.read(buffer)
            if (n == -1) break
            hash.update(buffer, 0, n)
        }
        HexFormat.of().formatHex(hash.digest())
    }

/** Hashes the exact bytes written to a request or input. */
internal fun performanceHash(data: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))

/** Observes Linux load consistently across the JVM and native launchers. */
internal fun performanceLoad(): List<Double> =
    Path.of("/proc/loadavg").readText().split(' ').take(3).map(String::toDouble)

/** Process output and attributes sampled by the driver. */
internal data class PerformanceResult(
    val code: Int,
    val stdout: String,
    val stderr: String,
    val counters: PerformanceJson,
) {
    /** Preserves the child diagnostics when a probe fails. */
    fun requireSuccess(command: List<String>): PerformanceResult {
        check(code == 0) {
            "Performance command exited $code: ${command.joinToString(" ")}\n" +
                stdout.takeLast(2400) + "\n" + stderr.takeLast(4000)
        }
        return this
    }
}

/** Ends sampling on procfs ENOENT or ESRCH, preserving permission errors and unrelated I/O failures. */
internal fun <T : Any> readProcSample(read: () -> T): T? {
    try {
        return read()
    } catch (failure: Exception) {
        // Files.list wraps iteration errors. Opening a vanished PID reports a path and
        // reason, while reading an already open status file can throw a plain IOException.
        val error = when (failure) {
            is UncheckedIOException -> failure.cause ?: throw failure
            is IOException -> failure
            else -> throw failure
        }
        val reason = if (error is FileSystemException) error.reason else error.message
        if (error is NoSuchFileException || reason == "No such process") return null
        throw error
    }
}

/** Observes the launcher via Linux procfs or a macOS libproc helper, independently of probe output. */
internal class PerformanceMonitor(private val directory: Path, private val macMonitor: Path? = null) {
    /** Runs a launcher with concurrent output draining, sampling, and a verified-wave watchdog. */
    fun run(
        command: List<String>,
        environment: Map<String, String>,
        seconds: Long,
        waves: Int? = null,
        sample: Boolean = true,
        decoder: Boolean = false,
    ): PerformanceResult {
        val timeout = Duration.ofSeconds(seconds).toNanos()
        val metrics = macMonitor?.takeIf { sample }?.let { directory / "metrics-${UUID.randomUUID()}.json" }
        val prefix = macMonitor?.let { listOf(it.toString(), metrics?.toString() ?: "-") } ?: listOf("setsid")
        val before = if (macMonitor == null) performanceLoad() else null
        val started = System.nanoTime()
        val child = ProcessBuilder(prefix + command)
            .directory(directory.toFile()).also { it.environment().putAll(environment) }.start()
        val deadline = AtomicLong(started + timeout)
        val completed = AtomicInteger(0)
        val diagnostics = Files.createTempFile(directory, "stderr-", ".txt")
        val threads = Executors.newFixedThreadPool(3)
        val proc = Path.of("/proc", child.pid().toString())
        val stats = linkedMapOf("peakRssBytes" to 0L, "peakFds" to 0L, "peakOsThreads" to 0L,
            "samples" to 0L, "fdSamples" to 0L, "fdSamplesDenied" to 0L, "maxDecoderThreads" to 0L)
        var finished = false
        try {
            child.outputStream.close()
            val stderr = threads.submit {
                child.errorStream.use { stream -> diagnostics.outputStream().use { stream.copyTo(it) } }
            }
            val stdout = threads.submit<String> {
                child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    buildString {
                        lines.forEach { line ->
                            appendLine(line)
                            if (waves != null && (line == "VERIFIED_WARMUP" || line.startsWith("SAMPLE "))) {
                                check(completed.incrementAndGet() <= waves) { "More benchmark waves reported than requested" }
                                deadline.set(System.nanoTime() + timeout)
                            }
                        }
                    }
                }
            }
            val sampler = threads.submit {
                if (!sample || macMonitor != null) return@submit
                while (child.isAlive) {
                    val counters = readProcSample { (proc / "status").readLines() } ?: break
                    for (line in counters) {
                        val key = when {
                            line.startsWith("VmRSS:") || line.startsWith("VmHWM:") -> "peakRssBytes"
                            line.startsWith("Threads:") -> "peakOsThreads"
                            else -> continue
                        }
                        val number = line.substringAfter(':').trim().substringBefore(' ').toLong()
                        stats[key] = maxOf(stats.getValue(key), number * if (key == "peakRssBytes") 1024 else 1)
                    }
                    if (decoder && stats.getValue("samples") % 10 == 0L)
                        stats["maxDecoderThreads"] = maxOf(stats.getValue("maxDecoderThreads"), decoderThreads(child))
                    stats["samples"] = stats.getValue("samples") + 1
                    try {
                        val count = readProcSample { Files.list(proc / "fd").use { it.count() } } ?: break
                        stats["peakFds"] = maxOf(stats.getValue("peakFds"), count)
                        stats["fdSamples"] = stats.getValue("fdSamples") + 1
                    } catch (_: AccessDeniedException) {
                        stats["fdSamplesDenied"] = stats.getValue("fdSamplesDenied") + 1
                    }
                    Thread.sleep(10)
                }
            }
            while (child.isAlive || !stdout.isDone || !stderr.isDone) {
                check(System.nanoTime() < deadline.get()) {
                    "No completed benchmark wave or process exit for ${seconds}s (${completed.get()}/$waves waves)"
                }
                if (stdout.isDone) stdout.get()
                if (stderr.isDone) stderr.get()
                if (sampler.isDone) sampler.get()
                Thread.sleep(20)
            }
            val elapsed = System.nanoTime() - started
            val code = child.exitValue()
            val output = stdout.get()
            stderr.get()
            sampler.get(5, TimeUnit.SECONDS)
            if (code == 0) {
                check(waves == null || completed.get() == waves) {
                    "Successful process reported ${completed.get()}/$waves benchmark waves"
                }
                if (sample && macMonitor == null) {
                    check(listOf("fdSamples", "peakRssBytes", "peakOsThreads").all { stats.getValue(it) > 0 }) {
                        "Incomplete Linux resource observations: $stats"
                    }
                }
            }
            val counters = when {
                macMonitor == null -> stats + mapOf("elapsedNanos" to elapsed, "intervalMillis" to 10,
                    "loadAverageBefore" to before, "loadAverageAfter" to performanceLoad())
                metrics != null && code == 0 -> performanceJson(metrics.readText())
                else -> emptyMap()
            }
            finished = true
            return PerformanceResult(code, output, diagnostics.readText(), counters)
        } finally {
            // Seatbelt launches sandboxed children in separate sessions. Visit them before
            // terminating their parent group, while they are still visible as descendants.
            if (!finished && macMonitor != null && child.isAlive) runCatching {
                child.descendants().use { it.forEach(ProcessHandle::destroyForcibly) }
            }
            // A terminated launcher may leave a descendant holding stdout or stderr open.
            if (!finished) runCatching {
                ProcessBuilder("kill", "-KILL", "--", "-${child.pid()}")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor(5, TimeUnit.SECONDS)
            }
            if (child.isAlive) {
                child.descendants().use { it.forEach(ProcessHandle::destroyForcibly) }
                child.destroyForcibly()
                child.waitFor(10, TimeUnit.SECONDS)
            }
            child.inputStream.close()
            child.errorStream.close()
            threads.shutdownNow()
            diagnostics.deleteIfExists()
            metrics?.deleteIfExists()
        }
    }

    /** Counts threads in xz descendants without traversing unrelated processes. */
    private fun decoderThreads(child: Process): Long =
        child.descendants().use { descendants ->
            descendants.mapToLong { handle ->
                try {
                    val proc = Path.of("/proc", handle.pid().toString())
                    if ((proc / "comm").readText().trim() != "xz") 0
                    else (proc / "stat").readText().substringAfterLast(')').trim().split(' ')[17].toLong()
                } catch (_: java.io.IOException) {
                    0
                }
            }.max().orElse(0)
        }
}

/** Produces the existing empirical nearest-rank quantiles and population standard deviation. */
internal fun performanceDistribution(values: List<Number>): PerformanceJson {
    val sorted = values.map(Number::toDouble).sorted()
    require(sorted.isNotEmpty() && sorted.all { it.isFinite() && it >= 0 }) {
        "A performance distribution requires finite nonnegative observations"
    }
    /** Selects the requested nearest-rank percentile from the sorted observations. */
    fun percentile(p: Double) = sorted[ceil(p * sorted.size).toInt() - 1]
    val mean = sorted.average()
    return mapOf("count" to sorted.size, "min" to sorted.first(), "max" to sorted.last(), "p50" to percentile(.5),
        "p95" to percentile(.95), "p99" to percentile(.99), "mean" to mean,
        "stddev" to sqrt(sorted.map { (it - mean) * (it - mean) }.average()))
}

/** Validates and compares one baseline and separate repetitions of the same candidate. */
internal fun comparePerformance(
    current: PerformanceJson,
    baseline: Path?,
    repeatSummaries: List<Path>,
): PerformanceJson {
    if (baseline == null) return mapOf("status" to "no_frozen_baseline")
    val prior = performanceJson(baseline.readText())
    val runs = listOf(current) + repeatSummaries.map { performanceJson(it.readText()) }
    val fingerprints = mutableSetOf<String>()
    val rawDigests = mutableSetOf<String>()
    val shapes = (listOf(prior) + runs).map { record ->
        require(record["jarSha256"] == record["candidateSha256"])
        require(Regex("[a-f0-9]{64}").matches(record["candidateSha256"].toString()))
        require(Regex("[a-f0-9]{40}").matches(record["sourceCommit"].toString()))
        val backend = record["backend"]
        val parity = record.objectAt("backendParity")
        require(listOf("jvm", "native-image").all {
            val lane = parity["$backend/$it"] as? Map<*, *>
            lane?.get("status") == "passed" && lane["positiveBackendAcceptance"] == true
        }) { "Comparison requires backend parity on the measured artifact" }
        val observations = record.objectAt("series").toSortedMap().mapValues { (name, _) ->
            record.objectAt("series").objectAt(name).filterKeys { it == "latencyNanos" || it == "bytesPerSecond" }
                .toSortedMap().mapValues { (_, distribution) -> (distribution as Map<*, *>).entries
                    .associate { entry -> entry.key.toString() to entry.value }.toSortedMap() }
        }
        require(observations.isNotEmpty() && observations.values.all { (it["latencyNanos"]?.get("count") as? Number)?.toInt()?.let { n -> n > 0 } == true })
        require(fingerprints.add(performanceHash(JsonOutput.toJson(observations).toByteArray(Charsets.UTF_8)))) {
            "Comparison receipts reuse the same measured distributions"
        }
        record["samplesSha256"]?.toString()?.let { digest ->
            require(Regex("[a-f0-9]{64}").matches(digest) && rawDigests.add(digest)) { "Invalid or reused sample digest" }
        }
        observations.mapValues { (_, metrics) -> metrics.mapValues { (_, dist) -> (dist.getValue("count") as Number).toLong() } }
    }
    require(shapes.distinct().size == 1) { "Comparison workload names, metrics or counts differ" }
    /** Extracts the runtime conditions that must match across comparisons, excluding measured load. */
    fun identity(record: PerformanceJson): List<Any?> {
        val conditions = record.objectAt("conditions").toMutableMap().apply { remove("loadAverage") }
        if ("rootfsDecoder" in conditions) {
            val decoder = conditions.objectAt("rootfsDecoder")
            val observed = (decoder["maxObservedThreadsByMode"] as? Map<*, *>)?.values.orEmpty()
            require(decoder["XZ_DEFAULTS"] != "-T1" || observed.filterIsInstance<Number>().all { it.toLong() <= 1 }) {
                "An observed decoder exceeded its selected single thread"
            }
            conditions["rootfsDecoder"] = decoder - "maxObservedThreadsByMode"
        }
        return listOf(conditions, record["backend"], record["policySha256"], record["lxcGuest"])
    }
    if ((listOf(prior) + runs).any { it["backend"].toString().startsWith("lxc-") &&
            it.objectAt("conditions").objectAt("lxcConfiguration")["defaultConfigSha256"] == null })
        return mapOf("status" to "conditions_unverified", "reason" to "Missing LXC default-config digest")
    if (runs.any { identity(it) != identity(prior) }) return mapOf("status" to "conditions_differ")
    require(runs.all { it["candidateSha256"] == current["candidateSha256"] && it["sourceCommit"] == current["sourceCommit"] }) {
        "Repetitions must measure the same candidate and source commit"
    }
    val regressions = linkedMapOf<String, Any>()
    for (series in prior.objectAt("series").keys) {
        val metrics = prior.objectAt("series").objectAt(series)
        for ((metric, quantile) in listOf("latencyNanos" to "p95", "bytesPerSecond" to "p50")) {
            if (metric !in metrics) continue
            val base = (metrics.objectAt(metric).getValue(quantile) as Number).toDouble()
            require(base.isFinite() && base > 0)
            val ratios = runs.map { record ->
                val value = (record.objectAt("series").objectAt(series).objectAt(metric).getValue(quantile) as Number).toDouble()
                require(value.isFinite() && value >= 0)
                value / base
            }
            val exceeds = ratios.map { if (metric == "latencyNanos") it > 1.2 else it < .8 }
            if (exceeds.any { it }) regressions["$series/$metric"] = mapOf("ratios" to ratios,
                "investigate" to (exceeds.size >= 3 && exceeds.take(3).all { it }))
        }
    }
    return mapOf("status" to "compared", "baselineCommit" to prior["sourceCommit"],
        "baselineJar" to prior["candidateSha256"], "repetitions" to runs.size, "regressions" to regressions)
}

/** Looks up a nested object in one of the performance receipts. */
@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.objectAt(name: String): PerformanceJson =
    getValue(name) as? PerformanceJson ?: error("Expected a performance evidence object for $name")

/** Removes a private run directory only when it still refers to the acquired directory. */
internal fun deletePerformanceTree(directory: Path, created: BasicFileAttributes) {
    val actual = Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    check(actual.isDirectory && created.fileKey() == actual.fileKey()) {
        "Refusing to clean a replaced performance directory: $directory"
    }
    Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
}
