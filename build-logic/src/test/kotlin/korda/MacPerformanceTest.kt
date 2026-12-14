package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*

/** Check the Seatbelt receipt contracts on any build host, without inventing a local backend. */
class MacPerformanceTest {
    /** Reject platform reports from another host, candidate or library, and any incomplete run. */
    @Test
    fun requiresMatchingPlatformParity() {
        val parity = mapOf("runtime" to "macos-aarch64", "jarSha256" to "jar", "librarySha256" to "dylib",
            "backendAvailable" to true, "scenarios" to listOf("separate", "binary", "pty", "timeout", "read-allowed", "read-denied"))
        checkSeatbeltCandidate(parity, "jar", "dylib")
        for (change in listOf("runtime" to "linux-x86_64", "jarSha256" to "other", "librarySha256" to "other",
            "backendAvailable" to false, "scenarios" to listOf("binary"))) {
            assertThrows(IllegalStateException::class.java) { checkSeatbeltCandidate(parity + change, "jar", "dylib") }
        }
    }

    /** Require all three launchers to agree on the request and payload for every Linux case, including PTYs. */
    @Test
    fun matchesPosixWorkloads() {
        val cases = performanceCases(65536)
        assertEquals(21, cases.size)
        assertEquals(listOf(1, 8, 32, 64), cases.filter { it.pty && it.cohort }.map { it.width })
        val verified = cases.associate { case ->
            val bytes = case.width * (case.input + case.stdout + case.stderr)
            val proof = mapOf("requestSha256" to "hash", "verifiedBytes" to bytes, "verifiedWireBytes" to bytes)
            case.name to mapOf("jvm" to proof, "native-image" to proof, "native" to proof)
        }
        val parity = seatbeltParity(cases, verified)
        for (mode in listOf("jvm", "native-image")) {
            assertEquals(true, parity.objectAt("seatbelt/$mode")["positiveBackendAcceptance"])
        }
        val name = "concurrent/pty/64"
        val original = verified.getValue(name)
        assertThrows(IllegalStateException::class.java) { seatbeltParity(cases, verified - name) }
        for (mode in original.keys) for (change in listOf("requestSha256" to "different", "verifiedBytes" to 0,
            "verifiedWireBytes" to 3)) {
            val bad = original + (mode to (original.getValue(mode) + change))
            assertThrows(IllegalStateException::class.java) { seatbeltParity(cases, verified + (name to bad)) }
        }
    }

    /** Random sandbox roots should not obscure changes to the measured policy or fixture source. */
    @Test
    fun comparablePolicies(@TempDir directory: Path) {
        val source = (directory / "workload.c").apply { writeText("first") }
        /** Hash a real request file under a distinct temporary root. */
        fun policy(name: String, size: Int = 4096): String {
            val root = (directory / name).createDirectory()
            val fixture = LinuxFixture(root / "tools/workload", root / "sandbox")
            val request = (root / "request.json").apply { writeText("${fixture.workload} emit $size stdout") }
            return seatbeltPolicyHash(mapOf("emit" to request), fixture, source)
        }
        val original = policy("a")
        assertEquals(original, policy("b"))
        assertNotEquals(original, policy("c", 4097))
        source.writeText("second")
        assertNotEquals(original, policy("d"))
    }
}
