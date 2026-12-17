package io.github.izuloom.korda.harness.store;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.Snapshot;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.sha256Hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link RunStore} covering HA-D01, HA-D02, HA-R03, and HA-R04: partition
 * digests, 32-writer CAS races, idempotency replay and conflict detection, lease claim/renewal/
 * expiry/takeover, snapshot watermark isolation across tombstones, proof lookup, and partition
 * paging.
 */
class RunStoreContractTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private RunStore store;

    /** Creates the {@link RunStore} contract test suite. */
    RunStoreContractTest() {}

    /** Initializes a fresh deterministic clock, bounded worker pool, and memory {@link RunStore}. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(8, "run-store-test");
        store = Harnesses.memoryStore(clock, worker);
    }

    /** Shuts down the test worker pool after each test case. */
    @AfterEach
    void tearDown() {
        TestFixtures.shutdown(worker);
    }

    /**
     * HA-D01 & HA-R01: verifies exact partition digests for {@code ["ns","alice","app"]} and
     * {@code ["n","u","worker"]}, partition isolation across subjects, and stable paging via
     * {@link RunStore#partitions(String, Cursor, int)}.
     */
    @Test
    void verifiesPartitionDigestsIsolationAndPaging() {
        assertEquals("5a66c87216fc8917a7d8de5d866ad14ada91e615faeb0577e957c9c12442c787",
                sha256Hex("[\"ns\",\"alice\",\"app\"]"));
        assertEquals("2b53bc48213f16eb269425e6d83629340d9b2547afdc7bfac26296c0669ed850",
                sha256Hex("[\"n\",\"u\",\"worker\"]"));
        assertEquals(1, store.schemaVersion());
        assertEquals(Durability.EPHEMERAL, store.durability());

        StoreScope alice = new StoreScope("ns", "alice", "app");
        StoreScope bob = new StoreScope("ns", "bob", "app");
        StoreScope otherApp = new StoreScope("n", "u", "worker");

        RowKey key = new RowKey(Table.SESSION, "sess_shared_id");
        await(store.transact(alice, new Mutation(
                "m_alice", SAMPLE_SHA256_A, Map.of(key, 0L), Optional.empty(),
                List.of(new Row(key, 1L, 1, Optional.of("{\"owner\":\"alice\"}"))), List.of())));
        await(store.transact(bob, new Mutation(
                "m_bob", SAMPLE_SHA256_B, Map.of(key, 0L), Optional.empty(),
                List.of(new Row(key, 1L, 1, Optional.of("{\"owner\":\"bob\"}"))), List.of())));
        await(store.transact(otherApp, new Mutation(
                "m_worker", SAMPLE_SHA256_A, Map.of(key, 0L), Optional.empty(),
                List.of(new Row(key, 1L, 1, Optional.of("{\"owner\":\"u\"}"))), List.of())));

        // Cross-scope isolation: alice cannot observe bob's row
        Snapshot aliceSnap = await(store.snapshot(alice, new Selector(Table.SESSION, "", Optional.empty(), 0L, 50)));
        assertEquals(1, aliceSnap.rows().size());
        assertEquals("{\"owner\":\"alice\"}", aliceSnap.rows().getFirst().canonicalJson().orElseThrow());

        // Partition paging with page size 1 for app="app" returns alice and bob in stable hash order
        Page<StoreScope> p1 = await(store.partitions("app", new Cursor(""), 1));
        assertEquals(1, p1.items().size());
        assertTrue(p1.next().isPresent(), "Expected continuation cursor for second partition");

        Page<StoreScope> p2 = await(store.partitions("app", p1.next().orElseThrow(), 1));
        assertEquals(1, p2.items().size());
        assertTrue(p2.next().isEmpty(), "No third partition exists for app");
        assertEquals(Set.of(alice, bob), Set.of(p1.items().getFirst(), p2.items().getFirst()));
    }

    /**
     * HA-D02: races 32 concurrent writers contending for expected revision 0 behind a
     * {@link CyclicBarrier}; requires exactly 1 winner at revision 1, 31 {@code CONFLICT}
     * rejections, 1 committed history row, and 1 committed event.
     *
     * @throws Exception if the barrier coordination fails
     */
    @Test
    void races32WritersAtRevisionZeroYieldingSingleWinner() throws Exception {
        StoreScope scope = new StoreScope("ns", "alice", "app");
        RowKey key = new RowKey(Table.RUN, "run_race");
        RunId runId = new RunId("run_race");
        int writers = 32;

        ExecutorService contenders = TestFixtures.newWorker(writers, "cas-contender");
        try {
            CyclicBarrier barrier = new CyclicBarrier(writers);
            AtomicInteger winners = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            List<Future<Void>> futures = new ArrayList<>();

            for (int i = 0; i < writers; i++) {
                final int idx = i;
                Callable<Void> task = () -> {
                    barrier.await();
                    RunEvent ev = new RunEvent.RunAccepted(
                            TestFixtures.eventHeader(runId, 1L, "ev_" + idx, clock.instant()),
                            new SessionId("s1"), new BranchId("b1"), 1L);
                    Mutation mut = new Mutation(
                            "mut_" + idx,
                            sha256Hex("writer-" + idx),
                            Map.of(key, 0L),
                            Optional.empty(),
                            List.of(new Row(key, 1L, 1, Optional.of("{\"w\":" + idx + "}"))),
                            List.of(ev));
                    try {
                        Commit commit = await(store.transact(scope, mut));
                        assertEquals(1L, commit.revisions().get(key));
                        winners.incrementAndGet();
                    } catch (HarnessException he) {
                        assertEquals("CONFLICT", he.problem().code());
                        conflicts.incrementAndGet();
                    }
                    return null;
                };
                futures.add(contenders.submit(task));
            }

            for (Future<Void> f : futures) {
                f.get();
            }

            assertEquals(1, winners.get(), "Exactly one writer must win expected revision 0");
            assertEquals(writers - 1, conflicts.get(), "Remaining 31 writers must observe CONFLICT");

            Snapshot snap = await(store.snapshot(scope, new Selector(Table.RUN, "run_race", Optional.empty(), 0L, 50)));
            assertEquals(1, snap.rows().size());
            assertEquals(1L, snap.rows().getFirst().revision());

            Page<RunEvent> events = await(store.readAfter(scope, runId, 0L, 50));
            assertEquals(1, events.items().size());
            assertEquals(1L, events.items().getFirst().header().seq());
        } finally {
            TestFixtures.shutdown(contenders);
        }
    }

    /**
     * HA-D02 & HA-R04: verifies lost-ACK replay returns the original {@link Commit} watermark,
     * mutated digest under the same mutation ID fails with {@code IDEMPOTENCY_CONFLICT}, and
     * {@link RunStore#proof(StoreScope, String)} inspects committed mutations without mutating state.
     */
    @Test
    void verifiesIdempotentReplayConflictAndProofLookup() {
        StoreScope scope = new StoreScope("ns", "alice", "app");
        RowKey key = new RowKey(Table.MESSAGE, "msg_1");
        Mutation first = new Mutation(
                "mut_idem_1",
                SAMPLE_SHA256_A,
                Map.of(key, 0L),
                Optional.empty(),
                List.of(new Row(key, 1L, 1, Optional.of("{\"text\":\"ok\"}"))),
                List.of());

        assertTrue(await(store.proof(scope, "mut_idem_1")).isEmpty());

        Commit c1 = await(store.transact(scope, first));
        Commit replay = await(store.transact(scope, first));
        assertEquals(c1.watermark(), replay.watermark());
        assertEquals(c1.revisions(), replay.revisions());

        Optional<Commit> proof = await(store.proof(scope, "mut_idem_1"));
        assertTrue(proof.isPresent());
        assertEquals(c1.watermark(), proof.orElseThrow().watermark());

        // Mutating the digest under the same mutation ID must fail IDEMPOTENCY_CONFLICT
        Mutation tampered = new Mutation(
                "mut_idem_1",
                SAMPLE_SHA256_B,
                Map.of(key, 0L),
                Optional.empty(),
                List.of(new Row(key, 1L, 1, Optional.of("{\"text\":\"changed\"}"))),
                List.of());
        assertHarnessProblem(store.transact(scope, tampered), "IDEMPOTENCY_CONFLICT");
    }

    /**
     * HA-D02 & HA-R03: verifies lease claim (epoch 0 to 1), renewal at 10 s, expiry at 30 s,
     * refusal at 29,999 ms, single-winner takeover at 30,000 ms (including epoch 7 to 8), stale
     * epoch mutation rejection, and {@link RunStore#currentLease(StoreScope, RunId)}.
     *
     * @throws Exception if concurrent takeover barrier fails
     */
    @Test
    void verifiesLeaseClaimRenewalExpiryTakeoverAndStaleEpochFencing() throws Exception {
        StoreScope scope = new StoreScope("ns", "alice", "app");
        RunId runId = new RunId("run_lease");
        RowKey runKey = new RowKey(Table.RUN, "run_lease");

        assertTrue(await(store.currentLease(scope, runId)).isEmpty());

        // Epoch 0 -> 1 with 30 s TTL
        Lease leaseA = await(store.claim(scope, runId, "owner-A", 0L));
        assertEquals(1L, leaseA.epoch());
        assertEquals("owner-A", leaseA.owner());
        assertEquals(clock.instant().plusSeconds(30), leaseA.expiresAt());

        // Renewal at +10 s extends TTL to +40 s while preserving epoch 1
        clock.advance(Duration.ofSeconds(10));
        Lease renewedA = await(store.renew(scope, leaseA));
        assertEquals(1L, renewedA.epoch());
        assertEquals(clock.instant().plusSeconds(30), renewedA.expiresAt());

        // At +39.999 s (1 ms before expiry), takeover by owner-B must be refused
        clock.advance(Duration.ofMillis(29_999));
        assertHarnessProblem(store.claim(scope, runId, "owner-B", 1L), "CONFLICT");

        // At exact expiry (+40.000 s), owner-B claims epoch 2
        clock.advance(Duration.ofMillis(1));
        Lease leaseB = await(store.claim(scope, runId, "owner-B", 1L));
        assertEquals(2L, leaseB.epoch());
        assertEquals("owner-B", leaseB.owner());

        // Stale mutation using owner-A's epoch 1 must be rejected
        Mutation staleMut = new Mutation(
                "mut_stale_a", SAMPLE_SHA256_A, Map.of(runKey, 0L), Optional.of(renewedA),
                List.of(new Row(runKey, 1L, 1, Optional.of("{\"state\":\"RUNNING\"}"))), List.of());
        try {
            await(store.transact(scope, staleMut));
            throw new AssertionError("Expected stale lease rejection");
        } catch (HarnessException he) {
            assertTrue(Set.of("FENCED", "CONFLICT").contains(he.problem().code()),
                    "Expected FENCED or CONFLICT for stale epoch, got: " + he.problem().code());
        }

        // Advance through epochs 3..7 to test HA-R03 exact epoch 7 -> 8 concurrent takeover at 30000 ms
        Lease current = leaseB;
        for (long expected = 2L; expected < 7L; expected++) {
            clock.set(current.expiresAt());
            current = await(store.claim(scope, runId, "owner-" + (expected + 1), expected));
            assertEquals(expected + 1, current.epoch());
        }
        assertEquals(7L, current.epoch());
        Instant epoch7Expiry = current.expiresAt();

        // At expiry - 1 ms, currentLease still shows epoch 7 and takeover fails
        clock.set(epoch7Expiry.minusMillis(1));
        assertEquals(7L, await(store.currentLease(scope, runId)).orElseThrow().epoch());
        assertHarnessProblem(store.claim(scope, runId, "contender-0", 7L), "CONFLICT");

        // At exact expiry (30000 ms), two writers race claim(7): exactly one wins epoch 8
        clock.set(epoch7Expiry);
        assertEquals(7L, await(store.currentLease(scope, runId)).orElseThrow().epoch());

        ExecutorService racePool = TestFixtures.newWorker(2, "lease-takeover");
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            AtomicInteger won = new AtomicInteger();
            AtomicInteger lost = new AtomicInteger();
            List<Future<Void>> futs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String owner = "takeover-" + i;
                futs.add(racePool.submit(() -> {
                    barrier.await();
                    try {
                        Lease l = await(store.claim(scope, runId, owner, 7L));
                        assertEquals(8L, l.epoch());
                        won.incrementAndGet();
                    } catch (HarnessException he) {
                        assertEquals("CONFLICT", he.problem().code());
                        lost.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futs) {
                f.get();
            }
            assertEquals(1, won.get());
            assertEquals(1, lost.get());
            assertEquals(8L, await(store.currentLease(scope, runId)).orElseThrow().epoch());
        } finally {
            TestFixtures.shutdown(racePool);
        }
    }

    /**
     * HA-D02: verifies MVCC snapshot watermark isolation across tombstones and concurrent inserts,
     * plus {@link RunStore#flush(StoreScope, long)} and transaction size bounds.
     */
    @Test
    void preservesSnapshotWatermarkAcrossTombstonesAndEnforcesTransactionLimits() {
        StoreScope scope = new StoreScope("ns", "alice", "app");
        RowKey k1 = new RowKey(Table.MEMORY, "m_1");
        RowKey k2 = new RowKey(Table.MEMORY, "m_2");
        RowKey k3 = new RowKey(Table.MEMORY, "m_3");

        Commit init = await(store.transact(scope, new Mutation(
                "mut_init", SAMPLE_SHA256_A, Map.of(k1, 0L, k2, 0L), Optional.empty(),
                List.of(
                        new Row(k1, 1L, 1, Optional.of("{\"v\":1}")),
                        new Row(k2, 1L, 1, Optional.of("{\"v\":2}"))),
                List.of())));
        await(store.flush(scope, init.watermark()));

        // Read page 1 (limit 1) capturing watermark W
        Snapshot page1 = await(store.snapshot(scope, new Selector(Table.MEMORY, "m_", Optional.empty(), 0L, 1)));
        assertEquals(init.watermark(), page1.watermark());
        assertEquals(1, page1.rows().size());
        assertEquals("m_1", page1.rows().getFirst().key().key());
        assertTrue(page1.nextKey().isPresent());

        // Tombstone k2 and insert k3 at a newer watermark
        await(store.transact(scope, new Mutation(
                "mut_del_ins", SAMPLE_SHA256_B, Map.of(k2, 1L, k3, 0L), Optional.empty(),
                List.of(
                        new Row(k2, 2L, 1, Optional.empty()),
                        new Row(k3, 1L, 1, Optional.of("{\"v\":3}"))),
                List.of())));

        // Page 2 at original watermark W must still see k2 and MUST NOT see k3
        Snapshot page2 = await(store.snapshot(scope, new Selector(
                Table.MEMORY, "m_", page1.nextKey(), page1.watermark(), 10)));
        assertEquals(1, page2.rows().size());
        assertEquals("m_2", page2.rows().getFirst().key().key());
        assertTrue(page2.rows().getFirst().canonicalJson().isPresent());

        // Fresh snapshot at watermark 0 confirms k2 is deleted and k3 is visible
        Snapshot current = await(store.snapshot(scope, new Selector(Table.MEMORY, "m_", Optional.empty(), 0L, 10)));
        assertEquals(List.of("m_1", "m_3"),
                current.rows().stream().map(r -> r.key().key()).toList());

        // Exceeding 256 writes in a single transaction must fail with LIMIT
        Map<RowKey, Long> tooManyExpected = new LinkedHashMap<>();
        List<Row> tooManyWrites = new ArrayList<>();
        for (int i = 0; i < 257; i++) {
            RowKey rk = new RowKey(Table.OUTBOX, String.format("k_%03d", i));
            tooManyExpected.put(rk, 0L);
            tooManyWrites.add(new Row(rk, 1L, 1, Optional.of("{}")));
        }
        assertHarnessProblem(store.transact(scope, new Mutation(
                "mut_limit", SAMPLE_SHA256_A, tooManyExpected, Optional.empty(), tooManyWrites, List.of())),
                "LIMIT");
    }
}
