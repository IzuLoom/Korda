package korda

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

/** Selects the signed guest for the hosted default and preserves explicit local choices. */
internal fun selectPerformanceGuest(override: String?, hosted: Boolean, explicit: Boolean): String =
    override ?: if (hosted && !explicit) "ubi9-micro" else "configured"

/** Distinguishes an unobserved decoder from a decoder that exceeded its thread limit. */
internal fun observedDecoderThreads(flags: String?, mode: String, count: Long): Long? {
    check(flags != "-T1" || count <= 1) { "$mode: XZ decoder exceeded its selected single thread" }
    return count.takeIf { it > 0 }
}

/** Confirms the timed probe delivered its first block and waited five seconds without receiving a reply. */
internal fun firstBlockTimedOut(stderr: String): Boolean {
    val match = Regex("(?m)^PING_REPLY_REQUIRED_BEFORE_EOF delivered=4096 replyBytes=0 afterDelivery=(\\d+)ns$")
        .find(stderr)
    return match != null && match.groupValues[1].toLong() >= 5_000_000_000L
}

/** Recognizes the observed first response timeout in the matching launcher. */
internal fun firstPerformanceReplyRefused(mode: String, stderr: String): Boolean {
    if (mode == "native") return firstBlockTimedOut(stderr)
    return stderr.lineSequence().any {
        it == "Caused by: java.lang.AssertionError: PING_REPLY_REQUIRED_BEFORE_EOF after first 4096 bytes delivered"
    }
}

/** Runs receipt, fixture ownership and process watchdog checks without a benchmark or SDK execution. */
internal fun checkPerformanceControls(output: Path) {
    output.createDirectories()
    val scratch = Files.createTempDirectory(output, "performance-controls-")
    val identity = Files.readAttributes(scratch, BasicFileAttributes::class.java)
    try {
        check(selectPerformanceGuest(null, hosted = true, explicit = false) == "ubi9-micro")
        check(selectPerformanceGuest(null, hosted = true, explicit = true) == "configured")
        check(selectPerformanceGuest(null, hosted = false, explicit = false) == "configured")
        check(selectPerformanceGuest("ubi9-micro", hosted = false, explicit = false) == "ubi9-micro")
        check(observedDecoderThreads("-T1", "native-image", 0) == null)
        check(observedDecoderThreads("-T1", "native", 1) == 1L)
        requireControlFailure("exceeded") { observedDecoderThreads("-T1", "native-image", 2) }
        val native = "PING_REPLY_REQUIRED_BEFORE_EOF delivered=4096 replyBytes=0 afterDelivery=5000000000ns"
        val java = "Caused by: java.lang.AssertionError: PING_REPLY_REQUIRED_BEFORE_EOF after first 4096 bytes delivered"
        check(firstPerformanceReplyRefused("native", native))
        check(!firstPerformanceReplyRefused("native", native.replace("5000000000", "4")))
        check(!firstPerformanceReplyRefused("native", native.replace("4096", "0")))
        check(firstPerformanceReplyRefused("jvm", java))
        check(!firstPerformanceReplyRefused("native-image", java.replace("AssertionError", "IllegalStateException")))
        comparePerformanceControls(scratch)
        verifyGuestCacheControls(scratch)
        if (LinuxHost.isLinuxX64()) {
            runWatchdogControls(scratch)
            verifyFixtureIdentity(scratch)
        }
        println("Performance control checks passed")
    } finally {
        deletePerformanceTree(scratch, identity)
    }
}

/** Checks OCI blob binding and cache isolation without downloading an image. */
private fun verifyGuestCacheControls(scratch: Path) {
    val cache = (scratch / "guest").createDirectory()
    val archive = cache / "rootfs.tar.xz"
    archive.writeText("unchanged")
    val expected = performanceHash(archive)
    val size = archive.fileSize()
    val inventory = mapOf(archive.name to expected)
    verifyPerformanceGuestBlob(archive, "sha256:$expected", size)
    verifyPerformanceGuestCache(cache, inventory)
    requireControlFailure("differs") { verifyPerformanceGuestBlob(archive, "sha256:$expected", size + 1) }
    val added = cache / "unexpected"
    added.writeText("additional file")
    requireControlFailure("changed") { verifyPerformanceGuestCache(cache, inventory) }
    added.deleteExisting()
    archive.writeText("different")
    requireControlFailure("differs") { verifyPerformanceGuestBlob(archive, "sha256:$expected", size) }
    requireControlFailure("changed") { verifyPerformanceGuestCache(cache, inventory) }
}

/** Rejects missing, copied, or mismatched performance measurements. */
private fun comparePerformanceControls(scratch: Path) {
    val name = "jvm/startup/empty"
    /** Creates comparison evidence with fixed inputs and the specified latency percentile. */
    fun receipt(p95: Int): PerformanceJson {
        val jar = "1".repeat(64)
        val lane = mapOf("status" to "passed", "positiveBackendAcceptance" to true)
        return mapOf("backend" to "bubblewrap", "conditions" to mapOf("cpu" to "test"), "sourceCommit" to "2".repeat(40),
            "candidateSha256" to jar, "jarSha256" to jar, "policySha256" to "3".repeat(64),
            "backendParity" to mapOf("bubblewrap/jvm" to lane, "bubblewrap/native-image" to lane),
            "series" to mapOf(name to mapOf("latencyNanos" to mapOf("count" to 50, "p95" to p95))))
    }
    val current = receipt(150)
    val baseline = scratch / "baseline.json"
    val first = scratch / "repeat-1.json"
    val second = scratch / "repeat-2.json"
    writePerformanceJson(baseline, receipt(100))
    writePerformanceJson(first, receipt(170))
    writePerformanceJson(second, receipt(152))
    val report = comparePerformance(current, baseline, listOf(first, second))
    check(report["repetitions"] == 3 && report.objectAt("regressions").objectAt("$name/latencyNanos")["investigate"] == true)

    val copy = receipt(170).objectAt("series").objectAt(name) + ("processResources" to mapOf("elapsedNanos" to 1234))
    writePerformanceJson(second, receipt(170) + ("series" to mapOf(name to copy)))
    requireControlFailure("reuse") { comparePerformance(current, baseline, listOf(first, second)) }

    val digest = "a".repeat(64)
    writePerformanceJson(first, receipt(170) + ("samplesSha256" to digest))
    writePerformanceJson(second, receipt(152) + ("samplesSha256" to digest))
    requireControlFailure("reused") { comparePerformance(current, baseline, listOf(first, second)) }
    requireControlFailure("parity") { comparePerformance(current + ("backendParity" to emptyMap<String, Any?>()), baseline, emptyList()) }
    val different = current + ("series" to mapOf("other" to current.objectAt("series").objectAt(name)))
    requireControlFailure("differ") { comparePerformance(different, baseline, emptyList()) }
}

/** Exercises watchdog progress, cleanup and exact wave counts with bounded shell fixtures. */
internal fun runWatchdogControls(scratch: Path, macMonitor: Path? = null) {
    val monitor = PerformanceMonitor(scratch, macMonitor)
    /** Exercises the watchdog with a shell fixture and an expected number of progress records. */
    fun run(script: String, n: Int, sample: Boolean = false) =
        monitor.run(listOf("/bin/sh", "-c", script), emptyMap(), 1, n, sample = sample)
    val complete = run("printf 'VERIFIED_WARMUP\\n'; for i in 1 2 3 4 5; do sleep 0.3; printf 'SAMPLE {}\\n'; done", 6,
        sample = true)
    check(complete.code == 0 && complete.stdout.lineSequence().count { it == "SAMPLE {}" } == 5)
    check(complete.counters.getValue("fdSamples") != 0L)
    requireControlFailure("0/1 waves") { run("while :; do echo working; printf 'SAMPLE {}\\n' >&2; sleep 0.05; done", 1) }
    requireControlFailure("1/1 waves") { run("printf 'SAMPLE {}\\n'; sleep 10", 1) }
    requireControlFailure("0/1 benchmark waves") { run("echo 'no measured wave'", 1) }
    requireControlFailure("More benchmark waves") { run("printf 'SAMPLE {}\\nSAMPLE {}\\n'", 1) }
    val failure = run("echo 'actual error' >&2; exit 3", 3)
    check(failure.code == 3 && "actual error" in failure.stderr)
    if (macMonitor != null) {
        // A launcher can finish before the first periodic sample.
        val quick = monitor.run(listOf("/usr/bin/true"), emptyMap(), 5)
        check(quick.code == 0 && listOf("peakRssBytes", "peakOsThreads", "peakFds", "fdSamples", "elapsedNanos")
            .all { (quick.counters.getValue(it) as Number).toLong() > 0 }) { "Missing fast launch data: $quick" }
        for (key in listOf("loadAverageBefore", "loadAverageAfter")) {
            check((quick.counters.getValue(key) as List<*>).size == 3)
        }
        // Start a child in its own session as Seatbelt does. Killing only the wrapper group leaks it.
        val script = "\"\$1\" - /bin/sleep 30 & echo \$! > watchdog-child; wait"
        requireControlFailure("0/1 waves") {
            monitor.run(listOf("/bin/sh", "-c", script, "watchdog", macMonitor.toString()), emptyMap(), 1, 1)
        }
        val pid = (scratch / "watchdog-child").readText().trim().toLong()
        ProcessHandle.of(pid).ifPresent { it.onExit().get(5, TimeUnit.SECONDS) }
    }
}

/** Demonstrates that cleanup preserves a replacement and any directory reached through its symlink. */
private fun verifyFixtureIdentity(scratch: Path) {
    val directory = (scratch / "fixture").createDirectory()
    val identity = Files.readAttributes(directory, BasicFileAttributes::class.java)
    (directory / "generated").writeText("old fixture")
    val unrelated = (scratch / "caller").createDirectory()
    (unrelated / "marker").writeText("keep")
    directory.moveTo(scratch / "original")
    Files.createSymbolicLink(directory, unrelated)
    requireControlFailure("replaced") { deletePerformanceTree(directory, identity) }
    check(directory.isSymbolicLink() && (unrelated / "marker").readText() == "keep")
}

/** Verifies the specific expected failure even when emitted from a monitoring worker thread. */
private fun requireControlFailure(message: String, test: () -> Any?) {
    val failure = runCatching(test).exceptionOrNull()
    check(generateSequence(failure) { it.cause }.any { message in it.message.orEmpty() }) {
        "Expected performance control failure '$message', observed $failure"
    }
}
