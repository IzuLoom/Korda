package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Verifies the Windows measurement protocol independently of the host OS. */
class WindowsPerformanceTest {
    private val dual = PerformanceCase("dual", "duplex", 16, "both", width = 4, warmups = 1, iterations = 2)
    private val rows = "WARMUP\r\nSAMPLE 100 64 64\r\nSAMPLE 200 64 64\r\n"
    private val counters = "500 230 4000 16 7 9 0\n"

    /** ProcessContainer shares every nonterminal case, with the original transfer sizes and sample counts. */
    @Test
    fun sharesHostWorkloads() {
        val linux = performanceCases(65536)
        val windows = windowsPerformanceCases()
        assertEquals(linux.filterNot { it.name.startsWith("pty/") || it.name.startsWith("concurrent/pty/") }, windows)
        assertEquals(listOf(1, 8, 32, 64), windows.filter { it.cohort }.map { it.width })
        assertEquals(listOf("stdout", "stderr", "both"), windows.filter { it.size == 64 * 1024 * 1024 }.map { it.stream })
        assertEquals(1000, windows.single { it.kind == "retention" }.iterations)
        assertEquals(10000, performancePlacements.getValue("fixture-lifecycle"))
        assertEquals(100, performancePlacements.getValue("fixture-cancel"))
        assertEquals(-10 until 50, coldLaunchIterations)
    }

    /** Warmups never contribute to throughput, latency or measured wave counts. */
    @Test
    fun measuresBothOutputsAcrossWorkers() {
        val result = windowsMeasurements(dual, rows, counters)
        assertEquals(listOf(100L, 200L), result["samplesNanos"])
        assertEquals(200.0, (result["latencyNanos"] as Map<*, *>)["p95"])
        assertEquals(640000000.0, result.objectAt("bytesPerSecond")["min"])
        assertEquals(16L, result.objectAt("launcher")["peakHandles"])
        assertEquals(9L, result.objectAt("launcher")["jobTotalProcesses"])
    }

    /** Empty or FFM waves have a latency distribution but no I/O throughput. */
    @Test
    fun omitsThroughputForEmptyPayload() {
        val case = PerformanceCase("ffm-version/1024-calls", "ffm", warmups = 0, iterations = 1)
        val result = windowsMeasurements(case, "SAMPLE 100 0 0\n", counters)
        assertEquals(100.0, result.objectAt("latencyNanos")["p50"])
        assertFalse("bytesPerSecond" in result)
    }

    /** A missing backend, corrupt output or a stalled clock must never produce timings. */
    @Test
    fun rejectsInvalidSamples() {
        for (invalid in listOf("BACKEND_UNAVAILABLE", rows.substringAfter('\n'), rows + "SAMPLE 99 64 64",
            rows.replace("WARMUP", "SAMPLE 50 64 64"), rows.replace("100 64 64", "100 64 63"),
            rows.replace("200 64 64", "200 0 64"), rows.replace("SAMPLE 100", "SAMPLE 0"))) {
            assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(dual, invalid, counters) }
        }
    }

    /** Require complete resource observations and a wall clock covering every measured wave. */
    @Test
    fun rejectsInvalidMonitorData() {
        for (invalid in listOf("10 12 34 56 7 9 0", "500 230 4000 16 0 9 0", "500 230 4000",
            "500 -1 4000 16 7 9 0", "500 230 4000 16 7 9 1", "500 230 4000 16 7 0 0")) {
            assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(dual, rows, invalid) }
        }
    }

    /** Retention requires all six snapshots and rejects steady leaked handles. */
    @Test
    fun validatesRetentionCheckpoints() {
        val retention = PerformanceCase("retained/genuine", "retention", warmups = 0, iterations = 1000)
        val samples = "SAMPLE 1 0 0\n".repeat(retention.iterations)
        val base = "3000 120 10000 200 20 1001 0"
        val stable = "$base 10 1000 3000 13 5000 3100 11 6000 3300 12 4100 4000 11 4600 4100 12 4100 4400"
        val result = windowsMeasurements(retention, samples, stable).objectAt("launcher")
        assertEquals(2L, result.objectAt("retentionDelta")["handles"])
        assertEquals(1400L, result.objectAt("retentionDelta")["privateBytes"])
        assertEquals(6, (result["retention"] as List<*>).size)
        assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(retention, samples, base) }
        assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(retention, samples, stable.replace("1001", "2")) }
        val leaking = "$base 10 1000 3000 12 1000 3000 14 1000 3000 16 1000 3000 18 1000 3000 20 1000 3000"
        assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(retention, samples, leaking) }
    }

    /** Fixture and SDK cleanup use distinct counts and each requires balanced quiescence. */
    @Test
    fun validatesCleanupEvidence() {
        val cleanup = "WARMUP\nCLEANUP 3 10\nCLEANUP 5 20\n"
        val fixture = windowsCleanup("fixture-lifecycle", 2, cleanup + "QUIESCENT 2 2\n", counters)
        assertEquals(2L, fixture.objectAt("quiescence")["destructions"])
        assertEquals(listOf(10L, 20L), fixture["samplesNanos"])
        assertEquals(5.0, fixture.objectAt("observationNanos")["p95"])
        val sdk = windowsCleanup("descendant", 2, cleanup + "QUIESCENT 10 10 4 4\n", counters)
        assertEquals(4L, sdk.objectAt("quiescence")["released"])
        assertThrows(IllegalArgumentException::class.java) {
            windowsCleanup("fixture-lifecycle", 2, cleanup + "QUIESCENT 2 1\n", counters)
        }
        assertThrows(IllegalArgumentException::class.java) {
            windowsCleanup("descendant", 2, cleanup + "QUIESCENT 10 11 4 3\n", counters)
        }
        assertThrows(IllegalArgumentException::class.java) {
            windowsCleanup("blocked-input", 2, cleanup.replace("CLEANUP 3 10", "CLEANUP 3 1") + "QUIESCENT 10 10 4 4\n", counters)
        }
    }
}
