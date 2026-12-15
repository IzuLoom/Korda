package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Controls for Linux verification scope and receipt ownership without a platform build. */
internal class LinuxAcceptanceTest {
    @TempDir lateinit var temporary: Path

    /** Separate LXC launches vary only in the egress chain name when the firewall tool is absent. */
    @Test
    fun validatesBothMissingFirewallDiagnostics() {
        val native = "Network policy error: iptables -N MXC-mxc-763-ot2die2cqu6xc6l7 " +
            "failed: nsenter: failed to execute iptables: No such file or directory"
        val sdk = "EXACT_SETUP 12 " + native.replace("763-ot2die2cqu6xc6l7", "1df-nop7htkmrpbtsdrj")
        assertTrue(matchesLxcFirewallRefusal(native, listOf(sdk)))
        assertFalse(matchesLxcFirewallRefusal(native, listOf(sdk, sdk)))
        assertFalse(matchesLxcFirewallRefusal(native, listOf(sdk.replace("SETUP 12", "SETUP 11"))))
        assertFalse(matchesLxcFirewallRefusal(native.replace("MXC-", "MXCI-"), listOf(sdk)))
        assertFalse(matchesLxcFirewallRefusal(native, listOf(sdk.replace("nop7", "nop9"))))
        assertFalse(matchesLxcFirewallRefusal(native.replace("iptables -N", "iptables -D"), listOf(sdk)))
        assertFalse(matchesLxcFirewallRefusal(native, listOf(sdk.replace("No such file or directory", "Permission denied"))))
        assertFalse(matchesLxcFirewallRefusal("$native unexpected", listOf(sdk)))
    }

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

    /** Expose only the selected executable and clean up both directories even if its child fails. */
    @Test
    @EnabledOnOs(OS.LINUX)
    fun stagesWorkloadOutsideTheCheckout() {
        val source = temporary.resolve("workload")
        source.writeText("test workload")
        temporary.resolve("unrelated").writeText("private")
        lateinit var staged: LinuxFixture
        val failure = IllegalStateException("fixture failure")
        val thrown = assertThrows(IllegalStateException::class.java) {
            LinuxHost.withFixture("bubblewrap", source, System.getenv()) { fixture ->
                staged = fixture
                assertFalse(fixture.workload.startsWith(temporary))
                assertTrue(fixture.workload.isExecutable())
                assertEquals(-1L, Files.mismatch(source, fixture.workload))
                assertTrue(fixture.workload.resolveSibling("unrelated").notExists())
                assertFalse(fixture.sandbox.startsWith(fixture.workload.parent))
                fixture.sandbox.resolve("output").writeText("child output")
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertTrue(staged.sandbox.notExists())
        assertTrue(staged.workload.notExists())
        assertEquals("test workload", source.readText())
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
