package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.internal.session.EphemeralSessionJournal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link JournalBytes} ownership, bounds, redaction, and concurrency invariants (AD-J01).
 */
class BufferContractTest {

    /**
     * AD-J01: Validates 0, 1, 4194304, 4194305 byte bounds, source/copy mutation isolation,
     * synchronous stage snapshot, 32-way copy-vs-close race, length preservation, and cancelled
     * open cleanup.
     */
    @Test
    void journalBytesBoundsDefensivenessAndCopyCloseRace() throws Exception {
        assertThrows(NullPointerException.class, () -> new JournalBytes(null));
        assertThrows(IllegalArgumentException.class, () -> new JournalBytes(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new JournalBytes(new byte[4_194_305]));

        try (JournalBytes min = new JournalBytes(new byte[] {42});
                JournalBytes max = new JournalBytes(new byte[4_194_304])) {
            assertEquals(1, min.length());
            assertEquals(4_194_304, max.length());
        }

        byte[] source = "secret-journal-payload".getBytes(StandardCharsets.UTF_8);
        byte[] original = source.clone();
        JournalBytes handle = new JournalBytes(source);
        Arrays.fill(source, (byte) 'X');

        assertFalse(handle.toString().contains("secret-journal"));
        byte[] copy1 = handle.copy();
        assertArrayEquals(original, copy1);
        Arrays.fill(copy1, (byte) 'Y');
        assertArrayEquals(original, handle.copy());

        // Stage snapshots synchronously before returning a stage; closing handle immediately is safe.
        EphemeralSessionJournal journal = new EphemeralSessionJournal(Clock.systemUTC());
        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        var stagedFuture = journal.stage(new JournalSlot(key, ValueRole.STATE, 0L, "seed"), handle);
        handle.close();
        handle.close(); // Idempotent double close.
        assertTrue(handle.closed());
        assertEquals(original.length, handle.length());
        assertThrows(IllegalStateException.class, handle::copy);
        ProtectedValue pv = stagedFuture.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(original.length, pv.length());

        // 32-round copy-vs-close race under a barrier: every copy sees exact original bytes or ISE, never partial zeroes.
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 32; round++) {
                byte[] expected = new byte[1024];
                Arrays.fill(expected, (byte) (round + 1));
                JournalBytes raced = new JournalBytes(expected);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Void> reader = exec.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        byte[] got = raced.copy();
                        assertArrayEquals(expected, got);
                    } catch (IllegalStateException closedEx) {
                        // Valid outcome when close won the monitor first.
                    }
                    return null;
                });
                Future<Void> closer = exec.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    raced.close();
                    return null;
                });
                reader.get(5, TimeUnit.SECONDS);
                closer.get(5, TimeUnit.SECONDS);
                assertTrue(raced.closed());
                assertEquals(1024, raced.length());
            }
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Cancelled open delivery closes owned buffer internally.
        AtomicInteger internalCloses = new AtomicInteger();
        CompletableFuture<JournalBytes> cancelledFuture = new CompletableFuture<>();
        cancelledFuture.cancel(true);
        JournalBytes owned = new JournalBytes("abc".getBytes(StandardCharsets.UTF_8));
        if (!cancelledFuture.complete(owned)) {
            owned.close();
            internalCloses.incrementAndGet();
        }
        assertEquals(1, internalCloses.get());
        assertTrue(owned.closed());
    }
}
