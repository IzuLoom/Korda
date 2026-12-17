package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies SK-D04, SK-T04, and SK-T05 concurrency races, per-scope atomic revision CAS, mid-read
 * revocation, bounded 16-read concurrency, streaming overflow protection, cancellation, and
 * idempotent close preserving borrowed host executors.
 */
final class CatalogConcurrencyAndLifecycleTest {
    /** Creates the concurrency and lifecycle test suite. */
    CatalogConcurrencyAndLifecycleTest() {}

    /**
     * Verifies SK-D04: 32 concurrent activation attempts from revision 0 behind a latch yield
     * exactly 1 revision-1 winner and 31 {@link SkillError#CONFLICT} losers across repeated trials,
     * and handles cannot cross catalog instances.
     *
     * @throws InterruptedException if interrupted while awaiting race completion
     */
    @Test
    void concurrentActivationRaceProducesSingleWinnerAcrossRepeatedTrials() throws InterruptedException {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-race");
        ExecutorService io = Executors.newFixedThreadPool(16);
        try {
            for (int trial = 0; trial < 20; trial++) {
                SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));
                try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io);
                        SkillCatalog otherCatalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
                    ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                            SkillFixtures.MATH_A_ID, manifest.digest(), SkillFixtures.DEFAULT_SCOPE));
                    int contenders = 32;
                    CountDownLatch ready = new CountDownLatch(contenders);
                    CountDownLatch go = new CountDownLatch(1);
                    AtomicInteger winners = new AtomicInteger(0);
                    AtomicInteger conflicts = new AtomicInteger(0);
                    Activation[] winningHandle = new Activation[1];
                    List<Thread> threads = new ArrayList<>(contenders);

                    for (int i = 0; i < contenders; i++) {
                        Thread t = new Thread(() -> {
                            ready.countDown();
                            try {
                                go.await(5, TimeUnit.SECONDS);
                                Activation a = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
                                assertEquals(1L, a.revision());
                                winningHandle[0] = a;
                                winners.incrementAndGet();
                            } catch (SkillException e) {
                                if (e.code() == SkillError.CONFLICT) {
                                    conflicts.incrementAndGet();
                                } else {
                                    throw e;
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        });
                        threads.add(t);
                        t.start();
                    }
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    go.countDown();
                    for (Thread t : threads) {
                        t.join(10_000);
                    }
                    assertEquals(1, winners.get());
                    assertEquals(31, conflicts.get());

                    // Handle issued by catalog must be rejected by a separate catalog instance.
                    SkillFixtures.expectSkillError(
                            otherCatalog.read(winningHandle[0], "SKILL.md", SkillFixtures.DEFAULT_SCOPE),
                            SkillError.DENIED);
                    source.assertEveryStreamClosedOnce();
                }
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-T04 and SK-D03: disabling while a read is held before its final delivery check
     * releases zero bytes, and reactivating at revision 2 never revives the old handle.
     *
     * @throws InterruptedException if interrupted while coordinating latches
     */
    @Test
    void disableBeforeFinalDeliveryReleasesZeroBytesAndOldHandleNeverRevives() throws InterruptedException {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-t04");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));

        CountDownLatch enteredFinalReadCheck = new CountDownLatch(1);
        CountDownLatch releaseFinalReadCheck = new CountDownLatch(1);
        AtomicInteger readPolicyCalls = new AtomicInteger(0);

        TrustPolicy pausingPolicy = (m, s, op) -> {
            if (op == SkillOperation.READ && readPolicyCalls.incrementAndGet() == 2) {
                enteredFinalReadCheck.countDown();
                try {
                    releaseFinalReadCheck.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        };

        ExecutorService io = Executors.newFixedThreadPool(4);
        try (SkillCatalog catalog = SkillCatalogs.open(source, pausingPolicy, io)) {
            ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                    SkillFixtures.MATH_A_ID, manifest.digest(), SkillFixtures.DEFAULT_SCOPE));
            Activation act1 = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(1L, act1.revision());

            CompletionStage<ByteBuffer> heldRead = catalog.read(act1, "SKILL.md", SkillFixtures.DEFAULT_SCOPE);
            assertTrue(enteredFinalReadCheck.await(5, TimeUnit.SECONDS));

            long disabledRev = SkillFixtures.await(catalog.disable(SkillFixtures.MATH_A_ID, 1L, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(2L, disabledRev);

            releaseFinalReadCheck.countDown();
            SkillFixtures.expectSkillError(heldRead, SkillError.DENIED);

            // Reactivate at revision 2 -> revision 3; old act1 handle must still be rejected.
            Activation act3 = SkillFixtures.await(catalog.activate(resolved, 2L, SkillFixtures.DEFAULT_SCOPE));
            assertEquals(3L, act3.revision());
            SkillFixtures.expectSkillError(catalog.read(act1, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.DENIED);

            // Fresh handle act3 works cleanly.
            readPolicyCalls.set(100);
            ByteBuffer ok = SkillFixtures.await(catalog.read(act3, "SKILL.md", SkillFixtures.DEFAULT_SCOPE));
            assertEquals(63, ok.remaining());
            source.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-D04 and SK-T05: 16 concurrent blocked reads occupy all permits, the 17th fails
     * with {@link SkillError#LIMIT}, cancelling a blocked read closes its stream once, closing the
     * catalog twice is idempotent and rejects future operations with {@link SkillError#CLOSED}, and
     * the borrowed executor still accepts host work.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void enforces16ReadConcurrencyLimitCancellationIdempotentCloseAndBorrowedExecutor() throws Exception {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-limit");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));

        ExecutorService io = Executors.newFixedThreadPool(20);
        try {
            SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io);
            ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                    SkillFixtures.MATH_A_ID, manifest.digest(), SkillFixtures.DEFAULT_SCOPE));
            Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, SkillFixtures.DEFAULT_SCOPE));

            CountDownLatch allSixteenBlocked = new CountDownLatch(16);
            CountDownLatch releaseBlocked = new CountDownLatch(1);
            source.setCustomStreamFactory(path -> new BlockingStream(skillMd, allSixteenBlocked, releaseBlocked));

            List<CompletableFuture<ByteBuffer>> inFlight = new ArrayList<>(16);
            for (int i = 0; i < 16; i++) {
                inFlight.add(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE).toCompletableFuture());
            }
            assertTrue(allSixteenBlocked.await(5, TimeUnit.SECONDS));

            // 17th concurrent read must fail with LIMIT before opening a stream.
            int opensBefore17th = source.openCount();
            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.LIMIT);
            assertEquals(opensBefore17th, source.openCount());

            // Cancel one blocked read and verify cancellation closes its owned stream without deadlocking.
            assertTrue(inFlight.get(0).cancel(true));

            // Release remaining reads, then close catalog twice (idempotent).
            releaseBlocked.countDown();
            for (int i = 1; i < 16; i++) {
                ByteBuffer buf = SkillFixtures.await(inFlight.get(i));
                assertEquals(63, buf.remaining());
            }

            catalog.close();
            catalog.close();

            SkillFixtures.expectSkillError(catalog.discover(SkillFixtures.DEFAULT_SCOPE), SkillError.CLOSED);
            SkillFixtures.expectSkillError(catalog.read(act, "SKILL.md", SkillFixtures.DEFAULT_SCOPE), SkillError.CLOSED);

            // Borrowed host executor must remain open and accept new sentinel work.
            CompletableFuture<String> sentinel = CompletableFuture.supplyAsync(() -> "host-alive", io);
            assertEquals("host-alive", sentinel.get(5, TimeUnit.SECONDS));

            // Give cancelled worker a brief moment to complete its finally close before checking counts.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (source.openCount() != source.closeCount() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            source.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-T05 streaming overflow defense: a mutable source that streams more bytes than
     * declared fails with {@link SkillError#DIGEST_CHANGED} without unbounded allocation and closes
     * its stream exactly once.
     */
    @Test
    void rejectsOverflowingStreamWithoutUnboundedAllocation() {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-overflow");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));

        AtomicInteger bytesProduced = new AtomicInteger(0);
        source.setCustomStreamFactory(path -> new InputStream() {
            private int idx = 0;

            /**
             * Streams the valid bytes followed by endless overflow bytes to prove bounded reads.
             *
             * @return next byte value
             */
            @Override
            public int read() {
                bytesProduced.incrementAndGet();
                if (idx < skillMd.length) {
                    return skillMd[idx++] & 0xFF;
                }
                return 'Z';
            }
        });

        ExecutorService io = Executors.newFixedThreadPool(2);
        try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
            SkillFixtures.expectSkillError(catalog.verify(SkillFixtures.MATH_A_ID, SkillFixtures.DEFAULT_SCOPE), SkillError.DIGEST_CHANGED);
            assertTrue(bytesProduced.get() <= skillMd.length + 1, "Read exceeded declared length + 1: " + bytesProduced.get());
            source.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Input stream that blocks on first read until released or closed/interrupted, used to hold
     * concurrent read permits deterministically.
     */
    private static final class BlockingStream extends InputStream {
        private final byte[] payload;
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final AtomicInteger pos = new AtomicInteger(0);
        private volatile boolean closed;

        /**
         * Creates a blocking stream backed by {@code payload}.
         *
         * @param payload bytes to deliver once released
         * @param entered latch decremented when the first read starts
         * @param release latch waited on before yielding bytes
         */
        BlockingStream(byte[] payload, CountDownLatch entered, CountDownLatch release) {
            this.payload = payload;
            this.entered = entered;
            this.release = release;
        }

        /**
         * Blocks before the first byte until {@code release} opens, the stream closes, or the
         * worker thread is interrupted.
         *
         * @return next byte or {@code -1} at EOF
         * @throws IOException if closed or interrupted while blocked
         */
        @Override
        public int read() throws IOException {
            if (pos.get() == 0) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting for release");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while blocked", e);
                }
            }
            if (closed) {
                throw new IOException("Stream closed");
            }
            int i = pos.getAndIncrement();
            return i < payload.length ? (payload[i] & 0xFF) : -1;
        }

        /**
         * Marks this stream closed so subsequent reads fail immediately.
         */
        @Override
        public void close() {
            closed = true;
        }
    }
}
