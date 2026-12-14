package korda

private val monitorFields = listOf(
    "wallNanos", "cpuNanos", "peakWorkingSetBytes", "peakHandles", "samples", "jobTotalProcesses", "jobActiveAtExit",
)
private val resourceFields = listOf("handles", "workingSetBytes", "privateBytes")
private val retentionWaves = 0..1000 step 200

/** Decodes the monitor row and requires the launcher job to be empty before cleanup. */
internal fun windowsCounters(metrics: String, retention: Boolean = false): PerformanceJson {
    val counters = metrics.trimEnd().split(' ').map(String::toLong)
    val baseSize = monitorFields.size
    val expected = if (retention) baseSize + retentionWaves.count() * resourceFields.size else baseSize
    require(counters.size == expected && counters[0] > 0 && counters[1] >= 0 &&
        counters.subList(2, 6).all { it > 0 } && counters[6] == 0L) { "Invalid Windows monitor observations: $metrics" }

    val report = monitorFields.zip(counters.take(baseSize)).toMap().toMutableMap<String, Any?>()
    if (retention) {
        val resources = counters.drop(baseSize).chunked(resourceFields.size)
        require(resources.flatten().all { it > 0 }) { "Incomplete Windows retention checkpoints" }
        val delta = resources.last().zip(resources.first()) { end, start -> end - start }
        // Startup and GC can affect the baseline. Sustained or large open-handle growth
        // after clean checkpoints is a failure. Memory deltas remain observations.
        val handles = resources.map { it[0] }
        require(delta[0] <= 32 && !(delta[0] >= 8 && handles.zipWithNext().all { (a, b) -> a < b })) {
            "Windows launcher retained handles across completed waves: $handles"
        }
        report["retention"] = retentionWaves.zip(resources).map { (wave, sample) ->
            mapOf("completedWaves" to wave.toLong()) + resourceFields.zip(sample)
        }
        report["retentionDelta"] = resourceFields.zip(delta).toMap()
    }
    return report
}

/** Rejects incomplete runs, invalid monitor counters and partial stdout or stderr transfers. */
internal fun windowsMeasurements(case: PerformanceCase, output: String, metrics: String): PerformanceJson {
    val lines = output.trimEnd().lines()
    require(lines.size == case.warmups + case.iterations && lines.take(case.warmups).all { it == "WARMUP" }) {
        "Unexpected Windows benchmark records: ${output.takeLast(1024)}"
    }
    val stdout = case.stdout.toLong() * case.width
    val stderr = case.stderr.toLong() * case.width
    val elapsed = lines.drop(case.warmups).map { line ->
        val fields = line.split(' ')
        require(fields.size == 4 && fields[0] == "SAMPLE" && fields[2].toLong() == stdout &&
            fields[3].toLong() == stderr) { "Invalid Windows sample: $line" }
        fields[1].toLong().also { require(it > 0) { "Invalid Windows sample duration: $line" } }
    }
    val retention = case.kind == "retention" && case.iterations == 1000
    val launcher = windowsCounters(metrics, retention)
    if (retention) {
        val expectedProcesses = 1L + (case.iterations.toLong() + case.warmups) * case.width
        require((launcher.getValue("jobTotalProcesses") as Long) >= expectedProcesses) {
            "Windows monitor did not account for all retention processes"
        }
    }
    require((launcher.getValue("wallNanos") as Long) >= elapsed.reduce(Math::addExact)) {
        "Windows monitor elapsed time does not cover all measured waves"
    }
    val report = linkedMapOf<String, Any?>(
        "inputBytesPerProcess" to case.input, "width" to case.width, "warmups" to case.warmups,
        "stdoutBytesPerWave" to stdout, "stderrBytesPerWave" to stderr, "launcher" to launcher,
        "samplesNanos" to elapsed, "latencyNanos" to performanceDistribution(elapsed),
    )
    if (stdout + stderr > 0) {
        report["bytesPerSecond"] = performanceDistribution(elapsed.map { (stdout + stderr) * 1e9 / it })
    }
    return report
}

/** Requires one completed cleanup record per run and balanced native resource lifetimes. */
internal fun windowsCleanup(placement: String, iterations: Int, output: String, metrics: String): PerformanceJson {
    val lines = output.trimEnd().lines()
    require(iterations > 0 && lines.size == iterations + 2 && lines.first() == "WARMUP") {
        "Unexpected Windows $placement cleanup records: ${output.takeLast(1024)}"
    }
    val times = lines.subList(1, lines.lastIndex).map { line ->
        val fields = line.split(' ')
        require(fields.size == 3 && fields[0] == "CLEANUP") { "Invalid Windows $placement cleanup row: $line" }
        val observed = fields[1].toLong()
        val cleaned = fields[2].toLong()
        require(observed > 0 && cleaned >= observed) { "Invalid Windows $placement cleanup times: $line" }
        observed to cleaned
    }
    val evidence = lines.last().split(' ')
    require(evidence.first() == "QUIESCENT") { "Missing Windows $placement quiescence evidence" }
    val names = if (placement.startsWith("fixture-")) listOf("allocations", "destructions")
        else listOf("beforeHandles", "afterHandles", "acquired", "released")
    val counts = evidence.drop(1).map(String::toLong)
    require(counts.size == names.size && counts.all { it >= 0 } &&
        (if (names.size == 2) counts.all { it == iterations.toLong() } else counts[2] == counts[3] && counts[2] >= iterations)
    ) { "Unbalanced Windows $placement resource counts: ${lines.last()}" }
    val launcher = windowsCounters(metrics)
    val elapsed = times.map { it.second }
    require((launcher.getValue("wallNanos") as Long) >= elapsed.reduce(Math::addExact)) {
        "Windows monitor elapsed time does not cover all cleanup iterations"
    }
    return mapOf("samplesNanos" to elapsed, "latencyNanos" to performanceDistribution(elapsed),
        "observationNanos" to performanceDistribution(times.map { it.first }),
        "launcher" to launcher, "quiescence" to names.zip(counts).toMap())
}
