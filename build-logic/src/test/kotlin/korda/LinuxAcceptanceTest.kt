package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/** Controls for Linux verification scope and receipt ownership without a platform build. */
internal class LinuxAcceptanceTest {
    @TempDir lateinit var temporary: Path

    /** Reject unknown and duplicate profiles and preserve explicit partial selections. */
    @Test
    fun acceptsOnlyRegisteredBackendSelections() {
        assertEquals(linuxProfiles, LinuxHost.requested(null, linuxProfiles))
        assertEquals(listOf("lxc-unprivileged"),
            LinuxHost.requested("bubblewrap,lxc-unprivileged", listOf("lxc-unprivileged", "lxc-privileged")))
        for (input in listOf("bubblewrap,bubblewrap", "nonexistent", "")) {
            assertThrows(IllegalArgumentException::class.java) { LinuxHost.requested(input, linuxProfiles) }
        }
    }

    /** Replace an earlier success with a concrete preflight failure without touching another lane. */
    @Test
    fun preflightFailureInvalidatesOnlyItsReceipt() {
        val parity = temporary.resolve("parity")
        val security = temporary.resolve("security")
        linuxEvidence(parity) { _, receipt -> linuxReceipt(receipt, mapOf("status" to "passed", "jarSha256" to "old")) }
        linuxEvidence(security) { _, receipt -> linuxReceipt(receipt, mapOf("status" to "passed", "jarSha256" to "other")) }
        assertThrows(IllegalStateException::class.java) {
            linuxEvidence(parity) { _, receipt ->
                assertFalse(receipt.isRegularFile())
                error("Invalid test selected")
            }
        }
        val failed = linuxJson(parity.resolve("evidence.json").readText())
        assertEquals("failed", failed["status"])
        assertEquals(false, failed["completeHostLane"])
        assertTrue(failed.getValue("reason").toString().contains("Invalid test selected"))
        assertEquals("other", linuxJson(security.resolve("evidence.json").readText())["jarSha256"])
    }

    /** Prevent a concurrent retry from invalidating the active run's observations. */
    @Test
    fun activeOwnerRetainsItsReceipt() {
        linuxEvidence(temporary) { _, receipt ->
            linuxReceipt(receipt, mapOf("status" to "passed", "jarSha256" to "active"))
            assertThrows(OverlappingFileLockException::class.java) {
                linuxEvidence(temporary) { _, _ -> throw AssertionError("Concurrent check entered an active receipt") }
            }
            assertEquals("active", linuxJson(receipt.readText())["jarSha256"])
        }
    }
}
