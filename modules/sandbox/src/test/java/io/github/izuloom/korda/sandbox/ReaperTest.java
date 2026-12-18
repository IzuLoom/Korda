package io.github.izuloom.korda.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * SB-C and SB-H tests for {@link Reaper} and {@link LeaseRecovery}: competing sweepers racing on
 * revision 4, single logical revocation, monotone receipts, quarantine on missing/unverifiable
 * group with zero process signals, unknown ID and live non-due errors, and 257-row bounded sweeps
 * without starvation.
 */
class ReaperTest {

    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final WorkspaceRef WS_REF = new WorkspaceRef(TARGET, "w-8", 12L);

    /** Creates the reaper test instance. */
    ReaperTest() {}

    /**
     * SB-C: two sweepers race on revision 4 of an expired lease; only the CAS winner commits
     * revision 5 and signals/revokes once; replaying reconcile after settlement returns the stored
     * terminal {@link Cleanup#CLEAN} receipt with no additional host signal or revocation.
     *
     * @throws Exception if executor synchronization fails
     */
    @Test
    void sbCCompetingSweepersRaceRevision4AndOnlyWinnerRevokesOnce() throws Exception {
        Instant now = Instant.parse("2030-01-01T00:01:00Z");
        InMemoryFencedJournal journal = new InMemoryFencedJournal();
        journal.putDirect(
                entry("sb-race", 4L, Phase.ACTIVE, "old-owner", "grp-race", now.minusSeconds(10), 0L),
                true);

        AtomicInteger terminates = new AtomicInteger();
        AtomicInteger revokes = new AtomicInteger();
        AtomicInteger quarantines = new AtomicInteger();
        HostControls controls =
                new StubControls() {
                    /** Reports group empty only after termination runs. */
                    @Override
                    public boolean empty(LeaseEntry entry) {
                        return terminates.get() > 0;
                    }

                    /** Records one matched group termination. */
                    @Override
                    public void terminate(LeaseEntry entry) {
                        terminates.incrementAndGet();
                    }

                    /** Records one logical authority revocation. */
                    @Override
                    public void revoke(LeaseEntry entry) {
                        revokes.incrementAndGet();
                    }

                    /** Records any unexpected quarantine. */
                    @Override
                    public void quarantine(LeaseEntry entry, String reason) {
                        quarantines.incrementAndGet();
                    }
                };

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Clock fixed = Clock.fixed(now, ZoneOffset.UTC);
            Reaper r1 = new Reaper(journal, controls, fixed, pool);
            Reaper r2 = new Reaper(journal, controls, fixed, pool);

            CountDownLatch start = new CountDownLatch(1);
            Future<List<CleanupReceipt>> f1 =
                    pool.submit(
                            () -> {
                                start.await();
                                return r1.sweep(10).toCompletableFuture().join();
                            });
            Future<List<CleanupReceipt>> f2 =
                    pool.submit(
                            () -> {
                                start.await();
                                return r2.sweep(10).toCompletableFuture().join();
                            });
            start.countDown();

            List<CleanupReceipt> res1 = f1.get();
            List<CleanupReceipt> res2 = f2.get();
            assertEquals(1, res1.size() + res2.size(), "Exactly one sweeper wins the claim");
            CleanupReceipt won = res1.isEmpty() ? res2.get(0) : res1.get(0);
            assertEquals(Cleanup.CLEAN, won.disposition());
            assertEquals(1L, won.revision());
            assertEquals(1, terminates.get());
            assertEquals(1, revokes.get());
            assertEquals(0, quarantines.get());

            // Revision advanced 4 -> 5 (claim) -> 6 (CLEAN/DESTROYED).
            LeaseEntry finalEntry = journal.get("sb-race").orElseThrow();
            assertEquals(Phase.DESTROYED, finalEntry.status().phase());
            assertEquals(6L, finalEntry.revision());
            assertTrue(finalEntry.launchIntentDigest().isPresent(), "Committed one-shot intent preserved");

            // Replaying reconcile returns the identical terminal receipt with zero extra host calls.
            CleanupReceipt replayed = r1.reconcile("sb-race").toCompletableFuture().join();
            assertEquals(won, replayed);
            assertEquals(1, terminates.get());
            assertEquals(1, revokes.get());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * SB-C / SB-H: unverified or missing group quarantines with zero terminate/revoke signals and
     * records a durable {@link Cleanup#CLEANUP_PENDING} receipt; subsequent recovery appends a
     * strictly higher monotone receipt revision ({@code 2}) once emptiness is proven.
     */
    @Test
    void sbCMissingOrUnverifiableGroupQuarantinesThenRecoversMonotonically() {
        Instant t0 = Instant.parse("2030-01-01T00:01:00Z");
        InMemoryFencedJournal journal = new InMemoryFencedJournal();
        journal.putDirect(entry("sb-q", 4L, Phase.PLANNED, "dead-owner", "grp-q", t0.minusSeconds(5), 0L), true);

        AtomicInteger terminates = new AtomicInteger();
        AtomicInteger revokes = new AtomicInteger();
        List<String> quarantined = new ArrayList<>();
        AtomicInteger failEmpty = new AtomicInteger(1);

        HostControls controls =
                new StubControls() {
                    /** Throws while group verification is faulted, then reports empty. */
                    @Override
                    public boolean empty(LeaseEntry entry) {
                        if (failEmpty.get() > 0) {
                            throw new IllegalStateException("group unverifiable");
                        }
                        return true;
                    }

                    /** Records matched group termination attempts. */
                    @Override
                    public void terminate(LeaseEntry entry) {
                        terminates.incrementAndGet();
                    }

                    /** Records authority revocation attempts. */
                    @Override
                    public void revoke(LeaseEntry entry) {
                        revokes.incrementAndGet();
                    }

                    /** Records quarantine reason codes. */
                    @Override
                    public void quarantine(LeaseEntry entry, String reason) {
                        quarantined.add(reason);
                    }
                };

        Reaper reaper = new Reaper(journal, controls, Clock.fixed(t0, ZoneOffset.UTC), Runnable::run);
        CleanupReceipt pending = reaper.reconcile("sb-q").toCompletableFuture().join();
        assertEquals(Cleanup.CLEANUP_PENDING, pending.disposition());
        assertEquals(1L, pending.revision());
        assertEquals(List.of("GROUP_PROOF"), pending.outstanding());
        assertEquals(0, terminates.get(), "Zero signals when group is unverifiable");
        assertEquals(0, revokes.get());
        assertFalse(quarantined.isEmpty());

        // Later recovery at t0 + 5s with verified empty group appends receipt revision 2 (CLEAN).
        failEmpty.set(0);
        Reaper later = new Reaper(journal, controls, Clock.fixed(t0.plusSeconds(5), ZoneOffset.UTC), Runnable::run);
        CleanupReceipt clean = later.reconcile("sb-q").toCompletableFuture().join();
        assertEquals(Cleanup.CLEAN, clean.disposition());
        assertEquals(2L, clean.revision());
        assertTrue(clean.outstanding().isEmpty());
        assertEquals(1, revokes.get());
    }

    /**
     * SB-H: seed 257 due ACTIVE rows with equal {@code nextCheckMs=0} and expiry numbered 1..257;
     * keep row 1's group unverifiable forever and fence all others; poll {@code sweep(1)} at tick
     * 5000 and every 5000 ms thereafter; verify the first 257 selected IDs follow exact expiry
     * order, 256 settle durably CLEAN, and only row 1 remains pending without starving rows 2..257.
     */
    @Test
    void sbH257DueRowsWithUnverifiableHeadNeverStarvesSweep() {
        InMemoryFencedJournal journal = new InMemoryFencedJournal();
        for (int i = 1; i <= 257; i++) {
            String id = String.format("sb-%03d", i);
            journal.putDirect(
                    entry(id, 1L, Phase.ACTIVE, "old-owner", "grp-" + id, Instant.ofEpochMilli(i), 0L),
                    true);
        }

        AtomicInteger signalsToRow1 = new AtomicInteger();
        HostControls controls =
                new StubControls() {
                    /** Fails verification permanently for row 1 while proving all others empty. */
                    @Override
                    public boolean empty(LeaseEntry entry) {
                        if ("sb-001".equals(entry.id())) {
                            throw new IllegalStateException("unverifiable group 1");
                        }
                        return true;
                    }

                    /** Tracks whether row 1 was ever signaled. */
                    @Override
                    public void terminate(LeaseEntry entry) {
                        if ("sb-001".equals(entry.id())) {
                            signalsToRow1.incrementAndGet();
                        }
                    }

                    /** No-op revocation for settled entries. */
                    @Override
                    public void revoke(LeaseEntry entry) {}

                    /** No-op quarantine recording for row 1. */
                    @Override
                    public void quarantine(LeaseEntry entry, String reason) {}
                };

        AtomicLong tickMs = new AtomicLong(5_000L);
        Clock steppingClock =
                new Clock() {
                    /** Returns UTC zone offset. */
                    @Override
                    public ZoneOffset getZone() {
                        return ZoneOffset.UTC;
                    }

                    /** Returns this stepping clock for any zone. */
                    @Override
                    public Clock withZone(java.time.ZoneId zone) {
                        return this;
                    }

                    /** Returns the current synthetic tick instant. */
                    @Override
                    public Instant instant() {
                        return Instant.ofEpochMilli(tickMs.get());
                    }
                };
        Reaper reaper = new Reaper(journal, controls, steppingClock, Runnable::run);

        List<String> selectedOrder = new ArrayList<>();
        int cleanCount = 0;
        int pendingCount = 0;
        for (int poll = 0; poll < 257; poll++) {
            List<CleanupReceipt> page = reaper.sweep(1).toCompletableFuture().join();
            assertEquals(1, page.size());
            CleanupReceipt r = page.get(0);
            selectedOrder.add(r.sandboxId());
            if (r.disposition() == Cleanup.CLEAN) {
                cleanCount++;
            } else {
                pendingCount++;
            }
            tickMs.addAndGet(5_000L);
        }

        assertEquals(257, selectedOrder.size());
        for (int i = 1; i <= 257; i++) {
            assertEquals(String.format("sb-%03d", i), selectedOrder.get(i - 1));
        }
        assertEquals(256, cleanCount);
        assertEquals(1, pendingCount);
        assertEquals(0, signalsToRow1.get());
        assertEquals(Cleanup.CLEANUP_PENDING, journal.get("sb-001").orElseThrow().receipt().orElseThrow().disposition());
    }

    /**
     * Verifies {@link Reaper#reconcile(String)} fails {@code INVALID_STATE} for unknown IDs, fails
     * {@code BUSY} for live non-due owners, and validates {@code sweep(limit)} bounds synchronously.
     */
    @Test
    void reconcileRejectsUnknownAndLiveNonDueAndSweepValidatesLimit() {
        Instant now = Instant.parse("2030-01-01T00:01:00Z");
        InMemoryFencedJournal journal = new InMemoryFencedJournal();
        journal.putDirect(entry("sb-live", 2L, Phase.ACTIVE, "live-owner", "grp-live", now.plusSeconds(30), now.plusSeconds(10).toEpochMilli()), false);

        Reaper reaper = new Reaper(journal, new StubControls(), Clock.fixed(now, ZoneOffset.UTC), Runnable::run);
        assertThrows(IllegalArgumentException.class, () -> reaper.sweep(0));
        assertThrows(IllegalArgumentException.class, () -> reaper.sweep(257));
        assertThrows(NullPointerException.class, () -> reaper.reconcile(null));

        CompletionException unknownEx =
                assertThrows(CompletionException.class, () -> reaper.reconcile("sb-missing").toCompletableFuture().join());
        assertEquals("INVALID_STATE", ((SandboxException) unknownEx.getCause()).code());

        CompletionException busyEx =
                assertThrows(CompletionException.class, () -> reaper.reconcile("sb-live").toCompletableFuture().join());
        assertEquals("BUSY", ((SandboxException) busyEx.getCause()).code());
    }

    /**
     * Helper constructing a test {@link LeaseEntry}.
     *
     * @param id sandbox ID
     * @param rev revision
     * @param phase lifecycle phase
     * @param owner owner nonce
     * @param group host group identity
     * @param expiry lease expiration instant
     * @param hbMs heartbeat epoch milliseconds
     * @return constructed entry
     */
    private static LeaseEntry entry(
            String id, long rev, Phase phase, String owner, String group, Instant expiry, long hbMs) {
        Status st = new Status(id, phase, WS_REF, expiry, Optional.empty(), Optional.empty(), List.of());
        return new LeaseEntry(
                id,
                rev,
                st,
                "linux-6-8",
                "1".repeat(64),
                owner,
                group,
                "2".repeat(64),
                Optional.of("3".repeat(64)),
                Instant.ofEpochMilli(hbMs),
                Optional.empty());
    }

    /** Thread-safe in-memory fenced journal fixture implementing due ordering and claim CAS. */
    private static final class InMemoryFencedJournal implements LeaseJournal {
        private record Row(LeaseEntry entry, long nextCheckMs, boolean claimable) {}

        private final Map<String, Row> rows = new ConcurrentHashMap<>();

        /** Creates an empty in-memory journal. */
        private InMemoryFencedJournal() {}

        /**
         * Seeds an entry directly for test setup.
         *
         * @param entry lease entry
         * @param claimable whether host fencing permits claim
         */
        synchronized void putDirect(LeaseEntry entry, boolean claimable) {
            rows.put(entry.id(), new Row(entry, entry.heartbeat().toEpochMilli(), claimable));
        }

        /** {@inheritDoc} */
        @Override
        public synchronized boolean record(long expectedRevision, LeaseEntry next) {
            Row cur = rows.get(next.id());
            if (expectedRevision == 0L) {
                if (cur != null || next.revision() != 1L) {
                    return false;
                }
                rows.put(next.id(), new Row(next, next.heartbeat().toEpochMilli(), true));
                return true;
            }
            if (cur == null
                    || cur.entry.revision() != expectedRevision
                    || next.revision() != expectedRevision + 1L
                    || !cur.entry.owner().equals(next.owner())) {
                return false;
            }
            long nextCheck =
                    next.status().phase() == Phase.DESTROYED
                            ? Long.MAX_VALUE
                            : next.heartbeat().toEpochMilli() + 5_000L;
            rows.put(next.id(), new Row(next, nextCheck, true));
            return true;
        }

        /** {@inheritDoc} */
        @Override
        public synchronized Optional<LeaseEntry> get(String id) {
            Row r = rows.get(id);
            return r == null ? Optional.empty() : Optional.of(r.entry);
        }

        /** {@inheritDoc} */
        @Override
        public synchronized List<LeaseEntry> listExpired(Instant now, int limit) {
            long nowMs = now.toEpochMilli();
            return rows.values().stream()
                    .filter(r -> r.entry.status().phase() != Phase.DESTROYED)
                    .filter(r -> r.nextCheckMs <= nowMs)
                    .sorted(
                            Comparator.comparingLong((Row r) -> r.nextCheckMs)
                                    .thenComparingLong(r -> r.entry.status().expiresAt().toEpochMilli())
                                    .thenComparing(r -> r.entry.id()))
                    .limit(limit)
                    .map(Row::entry)
                    .toList();
        }

        /** {@inheritDoc} */
        @Override
        public synchronized Optional<LeaseEntry> claimExpired(
                LeaseEntry observed, String newOwner, Instant now) {
            Row cur = rows.get(observed.id());
            if (cur == null || !cur.claimable || cur.entry.revision() != observed.revision()) {
                return Optional.empty();
            }
            if (cur.entry.status().phase() == Phase.DESTROYED || cur.nextCheckMs > now.toEpochMilli()) {
                return Optional.empty();
            }
            Phase nextPhase =
                    cur.entry.status().phase() == Phase.STOPPED ? Phase.STOPPED : Phase.STOPPING;
            Status st =
                    new Status(
                            cur.entry.id(),
                            nextPhase,
                            cur.entry.status().workspace(),
                            cur.entry.status().expiresAt(),
                            cur.entry.status().processRef(),
                            cur.entry.status().exit(),
                            cur.entry.status().warnings());
            LeaseEntry claimed =
                    new LeaseEntry(
                            cur.entry.id(),
                            cur.entry.revision() + 1L,
                            st,
                            cur.entry.hostBuild(),
                            cur.entry.decisionDigest(),
                            newOwner,
                            cur.entry.groupIdentity(),
                            cur.entry.creationFingerprint(),
                            cur.entry.launchIntentDigest(),
                            now,
                            cur.entry.receipt());
            rows.put(cur.entry.id(), new Row(claimed, now.toEpochMilli() + 5_000L, true));
            return Optional.of(claimed);
        }
    }

    /** Base stub {@link HostControls} for unit testing. */
    private static class StubControls implements HostControls {
        /** Creates a stub host controls double. */
        StubControls() {}

        /** {@inheritDoc} */
        @Override
        public CapabilityReport verify(TargetRef target, Optional<SandboxSpec> spec) {
            throw new UnsupportedOperationException();
        }

        /** {@inheritDoc} */
        @Override
        public String reserve(String id, SandboxSpec spec, Instant expiry) {
            return "grp-" + id;
        }

        /** {@inheritDoc} */
        @Override
        public boolean authorize(SandboxSpec spec, WorkspaceLease lease) {
            return true;
        }

        /** {@inheritDoc} */
        @Override
        public boolean empty(LeaseEntry entry) {
            return true;
        }

        /** {@inheritDoc} */
        @Override
        public void terminate(LeaseEntry entry) {}

        /** {@inheritDoc} */
        @Override
        public void revoke(LeaseEntry entry) {}

        /** {@inheritDoc} */
        @Override
        public void quarantine(LeaseEntry entry, String reason) {}
    }
}
