package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.DurableInboxStore;
import io.github.izuloom.korda.device.internal.IntentDigest;
import io.github.izuloom.korda.device.internal.ReceiptRules;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract tests for {@code DEV-D09} and {@code DEV-W04}: real isolated subprocess forced
 * termination at the five crash cut points yielding exact durable pairs
 * {@code (0,0), (1,1), (1,2), (1,2), (3,3)}, tamper quarantine, Ack forgery rejection and sparse
 * window bounding.
 */
final class DevD09Test {
    /**
     * Executes the five DEV-D09 crash cuts in independent child JVM processes halting abruptly at
     * pre-commit and post-commit boundaries, reopening from disk after each cut and asserting the
     * exact durable {@code (through, uniqueRows)} sequence {@code (0,0), (1,1), (1,2), (1,2), (3,3)}.
     *
     * @param tempDir JUnit-managed isolated temporary directory
     * @throws Exception if subprocess execution or file inspection fails
     */
    @Test
    void preservesExactFiveCrashCutPrefixAndRowPairsAcrossChildProcessHalts(@TempDir Path tempDir)
            throws Exception {
        Path stateFile = tempDir.resolve("inbox.state");
        DurableInboxStore verifier = new DurableInboxStore(stateFile);

        // Cut 1: halt BEFORE commit of seq 1 -> (0, 0)
        assertEquals(99, runChild(stateFile, "s1", 1L, "rc-1", 1L, "{\"seq\":1}", "BEFORE_COMMIT"));
        DurableInboxStore.Snapshot s0 = verifier.readSnapshot();
        assertEquals(0L, s0.through("s1"));
        assertEquals(0, s0.uniqueRows("s1"));

        // Cut 2: halt AFTER commit of seq 1 (before Ack) -> (1, 1)
        assertEquals(98, runChild(stateFile, "s1", 1L, "rc-1", 1L, "{\"seq\":1}", "AFTER_COMMIT"));
        DurableInboxStore.Snapshot s1 = verifier.readSnapshot();
        assertEquals(1L, s1.through("s1"));
        assertEquals(1, s1.uniqueRows("s1"));

        // Cut 3: halt AFTER commit of sparse seq 3 -> (1, 2)
        assertEquals(98, runChild(stateFile, "s1", 3L, "rc-3", 1L, "{\"seq\":3}", "AFTER_COMMIT"));
        DurableInboxStore.Snapshot s2 = verifier.readSnapshot();
        assertEquals(1L, s2.through("s1"));
        assertEquals(2, s2.uniqueRows("s1"));

        // Cut 4: duplicate exact seq 3 -> still (1, 2)
        assertEquals(98, runChild(stateFile, "s1", 3L, "rc-3", 1L, "{\"seq\":3}", "AFTER_COMMIT"));
        DurableInboxStore.Snapshot s3 = verifier.readSnapshot();
        assertEquals(1L, s3.through("s1"));
        assertEquals(2, s3.uniqueRows("s1"));

        // Cut 5: commit seq 2 closing the gap -> (3, 3)
        assertEquals(98, runChild(stateFile, "s1", 2L, "rc-2", 1L, "{\"seq\":2}", "AFTER_COMMIT"));
        DurableInboxStore.Snapshot s4 = verifier.readSnapshot();
        assertEquals(3L, s4.through("s1"));
        assertEquals(3, s4.uniqueRows("s1"));

        // Tamper payload under existing seq 2 / rc-2 -> IDEMPOTENCY_CONFLICT + stream quarantine
        byte[] tampered = "{\"seq\":2,\"tampered\":true}".getBytes(StandardCharsets.UTF_8);
        Receipt conflict = new Receipt("s1", 2L, "rc-2", 1L, IntentDigest.sha256Hex(tampered), tampered);
        DeviceException ex = assertThrows(DeviceException.class, () -> verifier.accept(conflict, "NONE"));
        assertEquals("IDEMPOTENCY_CONFLICT", ex.problem().code());
        assertTrue(verifier.readSnapshot().quarantined("s1"));
        assertEquals(3L, verifier.readSnapshot().through("s1"));
        assertEquals(3, verifier.readSnapshot().uniqueRows("s1"));
    }

    /**
     * Verifies Ack high-watermark forgery rejection (ignoring Ack beyond highest offered) and
     * sparse gap window rejection beyond 1024 missing positions.
     *
     * @param tempDir JUnit-managed isolated temporary directory
     */
    @Test
    void rejectsForgedHighAckAndSparseGapOverflow(@TempDir Path tempDir) {
        assertFalse(ReceiptRules.isAdmissibleAck(1L, 3L, 1L)); // stale
        assertTrue(ReceiptRules.isAdmissibleAck(1L, 3L, 2L));  // valid
        assertTrue(ReceiptRules.isAdmissibleAck(1L, 3L, 3L));  // valid at upper bound
        assertFalse(ReceiptRules.isAdmissibleAck(1L, 3L, 4L)); // forged beyond highest offered

        DurableInboxStore store = new DurableInboxStore(tempDir.resolve("sparse.state"));
        byte[] body = "{\"k\":\"v\"}".getBytes(StandardCharsets.UTF_8);
        String dig = IntentDigest.sha256Hex(body);
        // Gap of 1025 missing positions (through=0, seq=1026 -> 1025 missing) rejected with BUSY
        Receipt tooFar = new Receipt("sp", 1_026L, "r-far", 1L, dig, body);
        DeviceException ex = assertThrows(DeviceException.class, () -> store.accept(tooFar, "NONE"));
        assertEquals("BUSY", ex.problem().code());
        assertTrue(ex.problem().retryable());
    }

    /**
     * Spawns an isolated child JVM invoking {@link DurableInboxStore#main(String[])} and returns
     * its exit code.
     *
     * @param stateFile durable inbox file path
     * @param streamId stream identifier
     * @param seq sequence number
     * @param receiptId receipt identifier
     * @param revision receipt revision
     * @param jsonPayload JSON payload string
     * @param crashMode crash injection mode
     * @return child process exit code
     * @throws Exception if spawning or waiting fails
     */
    private static int runChild(
            Path stateFile,
            String streamId,
            long seq,
            String receiptId,
            long revision,
            String jsonPayload,
            String crashMode)
            throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(jsonPayload.getBytes(StandardCharsets.UTF_8));
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-cp",
                cp,
                DurableInboxStore.class.getName(),
                stateFile.toAbsolutePath().toString(),
                streamId,
                Long.toString(seq),
                receiptId,
                Long.toString(revision),
                b64,
                crashMode);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        if (code != 0 && code != 98 && code != 99) {
            throw new AssertionError("Unexpected child exit " + code + ": " + output);
        }
        return code;
    }
}
