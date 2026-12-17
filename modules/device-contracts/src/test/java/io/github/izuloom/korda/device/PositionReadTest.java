package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.internal.IntentDigest;
import io.github.izuloom.korda.device.internal.ReceiptRules;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-R04} and {@code DEV-R05}: {@link ReceiptInbox#positions} and
 * {@link ReceiptReplay} recovery hints without advancing durable state, duplicate exact receipt
 * Ack recovery, contradictory watermark rejection, disabled replay {@code UNSUPPORTED}, wrong
 * presenting connection rejection, and exhaustive 40320-permutation contiguous prefix oracle over
 * positions {@code 1..8}.
 */
final class PositionReadTest {
    /**
     * Verifies DEV-R04: {@code a=1, z=0} outbox with server {@code a=2, z=0}, Snapshot observation
     * never retiring outbox row 2, exact duplicate resend eliciting Ack through 2, contradictory
     * watermarks failing with {@code RESYNC_REQUIRED}, 65-stream overflow, unavailable refresh and
     * disabled host {@code UNSUPPORTED}.
     */
    @Test
    void enforcesReceiptReplayReconciliationAndServerPositionsContract() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Principal sender = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        auth.authorizeReceiptStream("a");
        auth.authorizeReceiptStream("z");
        Lease lease7 = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();

        Receipt a1 = receipt("a", 1L, "ra-1", 1L, "{\"n\":1}");
        Receipt a2 = receipt("a", 2L, "ra-2", 1L, "{\"n\":2}");
        auth.accept(sender, lease7, a1).toCompletableFuture().join();
        Ack committedA2 = auth.accept(sender, lease7, a2).toCompletableFuture().join();
        assertEquals(new Ack("a", 2L), committedA2);

        // Sender confirmed a=1, z=0; offered a=2, z=0 (original Ack for a=2 was lost)
        auth.seedOutboxReceipt(ep, a2);
        auth.setOutboxWatermark(ep, "a", 1L, 2L);
        auth.setOutboxWatermark(ep, "z", 0L, 0L);

        List<Ack> pending = auth.pending(ep).toCompletableFuture().join();
        assertEquals(List.of(new Ack("a", 1L), new Ack("z", 0L)), pending);

        // Server positions returns sorted [a=2, z=0] even if requested unsorted
        List<Ack> serverPos = auth.positions(sender, lease7, List.of(new Ack("z", 0L), new Ack("a", 1L)))
                .toCompletableFuture().join();
        assertEquals(List.of(new Ack("a", 2L), new Ack("z", 0L)), serverPos);

        // Reconcile accepts observed [a=2, z=0] without prematurely advancing confirmedThrough
        auth.reconcile(lease7, serverPos, false).toCompletableFuture().join();
        assertEquals(1L, auth.outboxConfirmedThrough(ep, "a"));

        // Exact duplicate resend of a=2 recovers durable Ack(a, 2)
        assertEquals(2L, auth.prepare(lease7, a2).toCompletableFuture().join());
        assertEquals(new Ack("a", 2L), auth.accept(sender, lease7, a2).toCompletableFuture().join());

        // Contradictory observations: a=3 (> highestOffered), a=0 (< confirmed), missing z, duplicate a
        for (List<Ack> badObserved : List.of(
                List.of(new Ack("a", 3L), new Ack("z", 0L)),
                List.of(new Ack("a", 0L), new Ack("z", 0L)),
                List.of(new Ack("a", 2L)),
                List.of(new Ack("a", 2L), new Ack("a", 2L)))) {
            CompletionException ce = assertThrows(CompletionException.class,
                    () -> auth.reconcile(lease7, badObserved, false).toCompletableFuture().join());
            assertEquals("RESYNC_REQUIRED", ((DeviceException) ce.getCause()).problem().code());
        }

        // Unavailable refresh fails with RESYNC_REQUIRED
        auth.setRefreshAvailable(false);
        CompletionException refreshErr = assertThrows(CompletionException.class,
                () -> auth.reconcile(lease7, List.of(), true).toCompletableFuture().join());
        assertEquals("RESYNC_REQUIRED", ((DeviceException) refreshErr.getCause()).problem().code());

        // Wrong connection lease presenting valid sender is rejected with ACCESS_DENIED and zero commits
        Lease unrelatedLease = new Lease(ep, "n1", "wrong-conn", lease7.epoch(), lease7.expiresMs());
        CompletionException wrongConn = assertThrows(CompletionException.class,
                () -> auth.accept(sender, unrelatedLease, receipt("a", 3L, "ra-3", 1L, "{\"n\":3}"))
                        .toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) wrongConn.getCause()).problem().code());

        // 65 streams rejected in positions synchronously
        List<Ack> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooMany.add(new Ack("st-" + i, 0L));
        }
        assertThrows(IllegalArgumentException.class, () -> auth.positions(sender, lease7, tooMany));

        // Disabled host ReceiptReplay: empty pending, prepare -> UNSUPPORTED, reconcile accepts only empty non-refresh
        InMemoryAuthority disabled = new InMemoryAuthority(clock);
        disabled.setReceiptReplayEnabled(false);
        assertTrue(disabled.pending(ep).toCompletableFuture().join().isEmpty());
        CompletionException unsup = assertThrows(CompletionException.class,
                () -> disabled.prepare(lease7, a1).toCompletableFuture().join());
        assertEquals("UNSUPPORTED", ((DeviceException) unsup.getCause()).problem().code());
        disabled.reconcile(lease7, List.of(), false).toCompletableFuture().join();
        assertThrows(CompletionException.class,
                () -> disabled.reconcile(lease7, List.of(new Ack("a", 0L)), false).toCompletableFuture().join());
    }

    /**
     * Executes {@code DEV-R05} exhaustive contiguous prefix oracle across all {@code 8! = 40320}
     * delivery permutations of sequence positions {@code 1..8}, verifying incremental advancement
     * equals {@code min(missing positions including 9) - 1} at every single step.
     */
    @Test
    void verifiesContiguousPrefixAcrossAll40320PermutationsOf1Through8() {
        int[] perm = {1, 2, 3, 4, 5, 6, 7, 8};
        int count = 0;
        Set<Long> committed = new HashSet<>(16);
        do {
            count++;
            committed.clear();
            long through = 0L;
            for (int seq : perm) {
                committed.add((long) seq);
                through = ReceiptRules.advanceContiguous(through, committed);
                long expected = 9L;
                for (long candidate = 1L; candidate <= 8L; candidate++) {
                    if (!committed.contains(candidate)) {
                        expected = candidate;
                        break;
                    }
                }
                assertEquals(expected - 1L, through);
            }
            assertEquals(8L, through);
        } while (nextPermutation(perm));
        assertEquals(40_320, count);
        assertFalse(ReceiptRules.isAdmissibleAck(2L, 2L, 2L));
    }

    /**
     * Builds a validated {@link Receipt} with matching SHA-256 payload digest.
     *
     * @param streamId stream identifier
     * @param seq sequence number
     * @param receiptId stable receipt ID
     * @param revision positive revision
     * @param json JSON object string
     * @return validated receipt
     */
    private static Receipt receipt(String streamId, long seq, String receiptId, long revision, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return new Receipt(streamId, seq, receiptId, revision, IntentDigest.sha256Hex(bytes), bytes);
    }

    /**
     * Advances {@code a} to its next lexicographic permutation in place.
     *
     * @param a array to permute
     * @return {@code true} if a next permutation existed, else {@code false}
     */
    private static boolean nextPermutation(int[] a) {
        int i = a.length - 2;
        while (i >= 0 && a[i] >= a[i + 1]) {
            i--;
        }
        if (i < 0) {
            return false;
        }
        int j = a.length - 1;
        while (a[j] <= a[i]) {
            j--;
        }
        int tmp = a[i];
        a[i] = a[j];
        a[j] = tmp;
        for (int l = i + 1, r = a.length - 1; l < r; l++, r--) {
            int t = a[l];
            a[l] = a[r];
            a[r] = t;
        }
        return true;
    }
}
