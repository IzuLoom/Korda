package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Verifies the Windows measurement protocol independently of the host OS. */
class WindowsPerformanceTest {
    private val dual = WindowsWorkload("dual", 16, width = 4, dual = true, warmups = 1, iterations = 2)
    private val rows = "WARMUP\r\nSAMPLE 100 64 64\r\nSAMPLE 200 64 64\r\n"
    private val counters = "500 230 4000 16 7\n"

    /** Warmups never contribute to throughput, latency or measured wave counts. */
    @Test
    fun measuresBothOutputsAcrossWorkers() {
        val result = windowsMeasurements(dual, rows, counters)
        assertEquals(listOf(100L, 200L), result["samplesNanos"])
        assertEquals(200.0, (result["latencyNanos"] as Map<*, *>)["p95"])
        assertEquals(640000000.0, (result["outputBytesPerSecond"] as Map<*, *>)["min"])
        assertEquals(16L, (result["launcher"] as Map<*, *>)["peakHandles"])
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
        for (invalid in listOf("10 12 34 56 7", "500 230 4000 16 0", "500 230 4000", "500 -1 4000 16 7")) {
            assertThrows(IllegalArgumentException::class.java) { windowsMeasurements(dual, rows, invalid) }
        }
    }
}
