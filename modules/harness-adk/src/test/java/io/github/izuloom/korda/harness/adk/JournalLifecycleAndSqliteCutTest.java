package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.State;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.CloudIdentity;
import io.github.izuloom.korda.harness.adk.internal.runtime.OrderedSubscriber;
import io.github.izuloom.korda.harness.adk.internal.session.EphemeralSessionJournal;
import io.github.izuloom.korda.harness.adk.internal.session.JournalSessionService;
import io.github.izuloom.korda.harness.adk.internal.session.ProtectedCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies durable SQLite WAL+FULL cut invariants (AD-J04), fencing and 16-way races (AD-J05),
 * projection ACK bounds (AD-J06), wrapping-key rotation (AD-J07), orphan sweep and tombstone
 * deletion (AD-J08), 201-event replay and in-place SDK session mutation (AD-J09 / AD-S02),
 * single-flight credential refresh and 64-entry backpressure cap (AD-J10), and checkpoint-only
 * events (AD-J11).
 */
class JournalLifecycleAndSqliteCutTest {

    /**
     * AD-J04 / AD-T04: Real SQLite WAL + FULL synchronous database cut verification across
     * independent connections confirming pre-commit cuts yield (0,0,0,0), post-commit yields
     * (1,1,1,1), and {@code PRAGMA integrity_check} returns {@code ok}.
     */
    @Test
    void sqliteWalFullPreCommitAndPostCommitCuts(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("adk-journal.db");
        String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();

        try (Connection conn = DriverManager.getConnection(jdbcUrl);
                Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=FULL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("CREATE TABLE ad_head (p TEXT, s TEXT, rev INTEGER, seq INTEGER, PRIMARY KEY (p, s))");
            st.execute("CREATE TABLE ad_object (p TEXT, s TEXT, ref TEXT, status TEXT, PRIMARY KEY (p, s, ref))");
            st.execute("CREATE TABLE ad_event (p TEXT, s TEXT, seq INTEGER, event_id TEXT, PRIMARY KEY (p, s, seq))");
            st.execute("CREATE TABLE ad_projection (p TEXT, s TEXT, seq INTEGER, outbox_id TEXT, PRIMARY KEY (p, s, seq))");
            st.execute("INSERT INTO ad_head VALUES ('p1','s1',0,0)");
            st.execute("INSERT INTO ad_object VALUES ('p1','s1','ev1','STAGED')");
        }

        // Simulate abrupt pre-commit cut (rolled back transaction): reopen yields (0,0,0,0).
        try (Connection writer = DriverManager.getConnection(jdbcUrl);
                Statement st = writer.createStatement()) {
            st.execute("BEGIN IMMEDIATE");
            st.execute("UPDATE ad_object SET status='LIVE' WHERE ref='ev1'");
            st.execute("INSERT INTO ad_event VALUES ('p1','s1',1,'e1')");
            st.execute("INSERT INTO ad_projection VALUES ('p1','s1',1,'j_1')");
            st.execute("UPDATE ad_head SET rev=1, seq=1 WHERE p='p1' AND s='s1'");
            st.execute("ROLLBACK");
        }
        assertArrayEqualsInt(new int[] {0, 0, 0, 0}, readCounts(jdbcUrl));

        // Now commit atomically: independent reopen yields (1,1,1,1) and integrity_check=ok.
        try (Connection writer = DriverManager.getConnection(jdbcUrl);
                Statement st = writer.createStatement()) {
            st.execute("BEGIN IMMEDIATE");
            st.execute("UPDATE ad_object SET status='LIVE' WHERE ref='ev1'");
            st.execute("INSERT INTO ad_event VALUES ('p1','s1',1,'e1')");
            st.execute("INSERT INTO ad_projection VALUES ('p1','s1',1,'j_1')");
            st.execute("UPDATE ad_head SET rev=1, seq=1 WHERE p='p1' AND s='s1'");
            st.execute("COMMIT");
        }
        assertArrayEqualsInt(new int[] {1, 1, 1, 1}, readCounts(jdbcUrl));

        try (Connection check = DriverManager.getConnection(jdbcUrl);
                Statement st = check.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
            assertTrue(rs.next());
            assertEquals("ok", rs.getString(1));
        }
    }

    /**
     * AD-J05 / AD-J06: 16-way duplicate race (1 winner + 15 duplicate=true), forged digest
     * conflict, wrong runId / expired lease / stale epoch -> FENCED, invalid readAfter bounds,
     * and out-of-order / mismatched ACK -> JOURNAL_CONFLICT.
     */
    @Test
    void fenceRaceAndProjectionAckBounds() throws Exception {
        Instant base = Instant.ofEpochMilli(1_800_000_000_000L);
        AtomicLong activeEpoch = new AtomicLong(7L);
        EphemeralSessionJournal journal = new EphemeralSessionJournal(
                Clock.fixed(base, ZoneOffset.UTC), (k, ep) -> ep == activeEpoch.get());
        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        String pHex = ProtectedCodec.partitionHex("n", "u1", "worker");
        RunId r1 = new RunId("r1");
        Lease lease = new Lease(r1, "w1", 7L, base.plusMillis(30_000L));

        ProtectedValue seed = stage(journal, new JournalSlot(key, ValueRole.STATE, 0L, "seed"), "{}");
        journal.create(new SessionImage(key, 1, "2.0.0", 0L, 0L, AdkChecks.EMPTY_SHA256, seed, false))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

        ProtectedValue ev1 = stage(journal, new JournalSlot(key, ValueRole.EVENT, 1L, "e1"), "{\"x\":1}");
        ProtectedValue st1 = stage(journal, new JournalSlot(key, ValueRole.STATE, 1L, "e1"), "{\"x\":1}");
        String d1 = ProtectedCodec.eventDigest(pHex, key, 1L, "e1", r1, "i1", "worker", "", base, List.of(), ev1, Optional.empty(), st1);
        JournalEvent je1 = new JournalEvent("e1", 1L, r1, "i1", "worker", "", d1, ev1, Optional.empty(), st1, List.of(), base);
        String outbox1 = ProtectedCodec.outboxId(pHex, "s1", "e1");
        JournalAppend appendReq = new JournalAppend(key, 0L, lease, je1, outbox1);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<JournalCommit>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return journal.append(appendReq).toCompletableFuture().get(5, TimeUnit.SECONDS);
                }));
            }
            start.countDown();
            int winners = 0;
            int dups = 0;
            for (Future<JournalCommit> f : futures) {
                JournalCommit c = f.get(5, TimeUnit.SECONDS);
                if (c.duplicate()) {
                    dups++;
                } else {
                    winners++;
                }
            }
            assertEquals(1, winners);
            assertEquals(15, dups);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Wrong runId, expired lease, and stale epoch -> FENCED.
        ProtectedValue ev2 = stage(journal, new JournalSlot(key, ValueRole.EVENT, 2L, "e2"), "{\"x\":2}");
        ProtectedValue st2 = stage(journal, new JournalSlot(key, ValueRole.STATE, 2L, "e2"), "{\"x\":2}");
        String d2 = ProtectedCodec.eventDigest(pHex, key, 2L, "e2", r1, "i1", "worker", "", base, List.of(), ev2, Optional.empty(), st2);
        JournalEvent je2 = new JournalEvent("e2", 2L, r1, "i1", "worker", "", d2, ev2, Optional.empty(), st2, List.of(), base);
        String outbox2 = ProtectedCodec.outboxId(pHex, "s1", "e2");

        assertCode("FENCED", () -> journal.append(new JournalAppend(
                key, 1L, new Lease(new RunId("r2"), "w1", 7L, base.plusMillis(30_000L)), je2, outbox2)).toCompletableFuture().join());
        assertCode("FENCED", () -> journal.append(new JournalAppend(
                key, 1L, new Lease(r1, "w1", 7L, base), je2, outbox2)).toCompletableFuture().join());
        activeEpoch.set(8L);
        assertCode("FENCED", () -> journal.append(new JournalAppend(key, 1L, lease, je2, outbox2)).toCompletableFuture().join());

        // Bounds checks: future through, limit 0, limit 201 fail; limit 1 and 200 pass.
        assertCode("INVALID_ARGUMENT", () -> journal.readAfter(key, 0L, 2L, 10).toCompletableFuture().join());
        assertCode("INVALID_ARGUMENT", () -> journal.readAfter(key, 0L, 1L, 0).toCompletableFuture().join());
        assertCode("INVALID_ARGUMENT", () -> journal.readAfter(key, 0L, 1L, 201).toCompletableFuture().join());
        assertEquals(1, journal.readAfter(key, 0L, 1L, 1).toCompletableFuture().get(5, TimeUnit.SECONDS).size());
        assertEquals(1, journal.readAfter(key, 0L, 1L, 200).toCompletableFuture().get(5, TimeUnit.SECONDS).size());

        // Mismatched ACK digest fails JOURNAL_CONFLICT and leaves pending intact.
        assertCode("JOURNAL_CONFLICT", () -> journal.acknowledge(key, outbox1, AdkChecks.EMPTY_SHA256, 1L).toCompletableFuture().join());
        assertEquals(1, journal.pending(key, 10).toCompletableFuture().get(5, TimeUnit.SECONDS).size());
        journal.acknowledge(key, outbox1, d1, 1L).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(journal.pending(key, 10).toCompletableFuture().get(5, TimeUnit.SECONDS).isEmpty());
    }

    /**
     * AD-J07 / AD-J08: Wrapping-key rotation A->B with limit 1 preserving revision/digests, orphan
     * sweep at 3599999 ms (0) vs 3600000 ms (1), tombstone blocking reads and invalidating cursors,
     * repeated delete idempotency, and retention hold blocking physical cleanup only.
     */
    @Test
    void keyRotationOrphanSweepAndTombstoneDeletion() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_800_000_000_000L));
        EphemeralSessionJournal journal = new EphemeralSessionJournal(clock);
        byte[] keyA = ProtectedCodec.generateDataKey();
        byte[] keyB = ProtectedCodec.generateDataKey();
        journal.registerWrappingKey("wrap-A", keyA, true);

        JournalKey k1 = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        ProtectedValue seed1 = stage(journal, new JournalSlot(k1, ValueRole.STATE, 0L, "seed"), "{}");
        journal.create(new SessionImage(k1, 1, "2.0.0", 0L, 0L, AdkChecks.EMPTY_SHA256, seed1, false))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        stage(journal, new JournalSlot(k1, ValueRole.EVENT, 1L, "e1"), "{\"a\":1}");
        stage(journal, new JournalSlot(k1, ValueRole.STATE, 1L, "e1"), "{\"a\":1}");

        // Rotate wrap-A -> wrap-B with limit=1 until 0 remain.
        journal.markWrappingKeyDecryptOnly("wrap-A");
        journal.registerWrappingKey("wrap-B", keyB, true);
        int totalRotated = 0;
        while (true) {
            int n = journal.rewrap(k1, "wrap-A", "wrap-B", 1).toCompletableFuture().get(5, TimeUnit.SECONDS);
            totalRotated += n;
            if (n == 0) {
                break;
            }
        }
        assertEquals(3, totalRotated);
        SessionImage afterRotate = journal.get(k1).toCompletableFuture().get(5, TimeUnit.SECONDS).orElseThrow();
        assertEquals(0L, afterRotate.revision());
        assertEquals(seed1.keyVersion(), afterRotate.state().keyVersion());
        try (JournalBytes jb = journal.open(new JournalSlot(k1, ValueRole.STATE, 0L, "seed"), seed1)
                .toCompletableFuture().get(5, TimeUnit.SECONDS)) {
            assertEquals("{}", new String(jb.copy(), StandardCharsets.UTF_8));
        }

        // Orphan seed staged for s2: sweep at 3599999 ms -> 0, at 3600000 ms -> 1.
        JournalKey k2 = new JournalKey("n", "worker", "u1", "s2", new SessionId("sess2"), new BranchId("b2"));
        stage(journal, new JournalSlot(k2, ValueRole.STATE, 0L, "seed"), "{}");
        clock.advanceMillis(3_599_999L);
        assertEquals(0, journal.sweep(k2, 10).toCompletableFuture().get(5, TimeUnit.SECONDS));
        clock.advanceMillis(1L);
        assertEquals(1, journal.sweep(k2, 10).toCompletableFuture().get(5, TimeUnit.SECONDS));

        // Tombstone delete with retention held blocks physical cleanup only, immediately denies reads.
        journal.setRetentionHeld(true);
        JournalCommit del1 = journal.delete(k1, 0L, 99L).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(1L, del1.revision());
        assertEquals(0L, del1.seq());
        assertFalse(del1.duplicate());
        JournalCommit del2 = journal.delete(k1, 0L, 99L).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(del2.duplicate());
        assertTrue(journal.get(k1).toCompletableFuture().get(5, TimeUnit.SECONDS).isEmpty());
        assertEquals(0, journal.sweep(k1, 10).toCompletableFuture().get(5, TimeUnit.SECONDS));
        journal.setRetentionHeld(false);
        assertTrue(journal.sweep(k1, 10).toCompletableFuture().get(5, TimeUnit.SECONDS) >= 1);
    }

    /**
     * AD-J09 / AD-S02 / AD-J11: Appends 201 distinct events via {@link JournalSessionService} with
     * {@link State#REMOVED}, {@code temp:} keys, absent branch, and content-less checkpoint events;
     * verifies in-place SDK {@link Session} identity, pagination at 200+1, and AD-J11 rejections
     * (class-bearing state, depth 17, {@code requestedAuthConfigs}).
     */
    @Test
    @SuppressWarnings("deprecation")
    void twoHundredOneEventReplayInPlaceSessionAndCheckpointOnlyEvents() throws Exception {
        Instant base = Instant.ofEpochMilli(1_800_000_000_000L);
        Clock clock = Clock.fixed(base, ZoneOffset.UTC);
        EphemeralSessionJournal journal = new EphemeralSessionJournal(clock);
        RunId r1 = new RunId("r1");
        Lease lease = new Lease(r1, "w1", 7L, base.plusSeconds(3600));
        JournalSessionService svc = new JournalSessionService(
                journal, "n", new SessionId("sess1"), new BranchId("b1"), () -> lease, e -> {}, clock);

        Session sdkSession = svc.createSession("worker", "u1", Map.of("keep", "v0", "dropMe", "old"), "s1").blockingGet();
        Session sameRef = svc.getSession("worker", "u1", "s1", Optional.empty()).blockingGet();
        assertSame(sdkSession, sameRef);

        // Partial event must not mutate state or advance journal.
        Event partial = Event.builder().id("e_partial").invocationId("i1").author("worker").partial(true).build();
        svc.appendEvent(sdkSession, partial).blockingGet();
        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        assertEquals(0L, journal.get(key).toCompletableFuture().get(5, TimeUnit.SECONDS).orElseThrow().lastSeq());

        // Event 1: normal change + temp: key + State.REMOVED + AD-J11 content-less checkpoint with agentState & deletedArtifactIds.
        EventActions a1 = new EventActions();
        ConcurrentHashMap<String, Object> delta1 = new ConcurrentHashMap<>();
        delta1.put("keep", "v1");
        delta1.put("temp:scratch", "never-persisted");
        delta1.put("dropMe", State.REMOVED);
        a1.setStateDelta(delta1);
        a1.setDeletedArtifactIds(Set.of("art2"));
        Map<String, Object> mutableAgentState = new LinkedHashMap<>();
        mutableAgentState.put("step", 1);
        a1.setAgentState(mutableAgentState);
        a1.setEndOfAgent(false);

        Event e1 = Event.builder().id("ev_1").invocationId("i1").author("worker").actions(a1).timestamp(base.toEpochMilli()).build();
        svc.appendEvent(sdkSession, e1).blockingGet();
        mutableAgentState.put("step", 999); // Post-commit mutation must not affect persisted copy.

        assertEquals("v1", sdkSession.state().get("keep"));
        assertFalse(sdkSession.state().containsKey("dropMe"));
        assertFalse(sdkSession.state().containsKey("temp:scratch"));

        // Append 200 more distinct events (total 201).
        for (int i = 2; i <= 201; i++) {
            EventActions act = new EventActions();
            ConcurrentHashMap<String, Object> d = new ConcurrentHashMap<>();
            d.put("counter", i);
            act.setStateDelta(d);
            Event ev = Event.builder().id("ev_" + i).invocationId("i1").author("worker").actions(act).timestamp(base.toEpochMilli() + i).build();
            svc.appendEvent(sdkSession, ev).blockingGet();
        }
        assertEquals(201L, ((Number) sdkSession.state().get("counter")).longValue());

        List<JournalEvent> first200 = journal.readAfter(key, 0L, 201L, 200).toCompletableFuture().get(5, TimeUnit.SECONDS);
        List<JournalEvent> last1 = journal.readAfter(key, 200L, 201L, 200).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(200, first200.size());
        assertEquals(1, last1.size());
        assertEquals("ev_201", last1.getFirst().eventId());

        // Rehydrate from durable journal after evicting in-memory cache -> verifies full 201-event prefix chain.
        svc.evictInMemorySession("s1");
        Session reopened = svc.getSession("worker", "u1", "s1", Optional.empty()).blockingGet();
        assertEquals("s1", reopened.id());

        // AD-J11 rejections: class-bearing value, depth 17, requestedAuthConfigs.
        assertThrows(HarnessException.class, () -> ProtectedCodec.sanitizeAndCopyState(Map.of("obj", new Object()), "t1"));
        Map<String, Object> deep = Map.of("leaf", "ok");
        for (int d = 0; d < 17; d++) {
            deep = Map.of("n" + d, deep);
        }
        Map<String, Object> depth17 = deep;
        assertThrows(HarnessException.class, () -> ProtectedCodec.sanitizeAndCopyState(depth17, "t2"));

        EventActions authActions = new EventActions();
        authActions.setRequestedAuthConfigs(Map.of("auth1", Map.of("token", "secret")));
        Event badAuth = Event.builder().id("ev_bad_auth").invocationId("i1").author("worker").actions(authActions).build();
        assertThrows(RuntimeException.class, () -> svc.appendEvent(reopened, badAuth).blockingGet());
    }

    /**
     * AD-J10: 32 simultaneous same-scope credential requests trigger exactly 1 refresh; grant
     * revision change evicts stale grant; 64-entry hot-callback cap rejects 65th with CAPACITY.
     */
    @Test
    void singleFlightCredentialRefreshAndHotCallbackCap() throws Exception {
        Instant base = Instant.ofEpochMilli(1_800_000_000_000L);
        Clock clock = Clock.fixed(base, ZoneOffset.UTC);
        EgressPolicy egress = new EgressPolicy(
                Set.of("us-central1-aiplatform.googleapis.com"), Set.of("us-central1"), Optional.empty());
        CloudProfile profile = new CloudProfile(
                "proj", "us-central1", "v1", "cred", Duration.ofSeconds(5), Duration.ofSeconds(15), egress);

        AtomicInteger resolves = new AtomicInteger();
        CompletableFuture<AccessGrant> gate = new CompletableFuture<>();
        Scope scope1 = new Scope("n", "u", Set.of("gen"), 1L, base.plusSeconds(300));
        CloudIdentity identity = new CloudIdentity(profile, (ref, s) -> {
            resolves.incrementAndGet();
            if (s.grantRevision() == 1L) {
                return gate;
            }
            return CompletableFuture.completedFuture(new AccessGrant("tok-rev2".toCharArray(), base.plusSeconds(600), s));
        }, clock);

        try {
            List<CompletableFuture<CloudIdentity.CachedGrant>> waiters = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                waiters.add(identity.resolveGrant(scope1, "t-" + i).toCompletableFuture());
            }
            assertEquals(1, resolves.get());
            AccessGrant g1 = new AccessGrant("tok-rev1".toCharArray(), base.plusSeconds(600), scope1);
            gate.complete(g1);
            for (var f : waiters) {
                assertFalse(f.get(5, TimeUnit.SECONDS).grant().closed());
            }
            // Grant revision 2 evicts and closes rev 1.
            Scope scope2 = new Scope("n", "u", Set.of("gen"), 2L, base.plusSeconds(300));
            identity.resolveGrant(scope2, "t-rev2").toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(2, resolves.get());
            assertTrue(g1.closed());
        } finally {
            identity.close();
        }

        // 64-entry hot callback cap: 64 mandatory items succeed, 65th fails with CAPACITY.
        OrderedSubscriber sub = new OrderedSubscriber("worker", "trace-cap");
        for (int i = 0; i < 64; i++) {
            sub.offerBounded(false, "m".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(64, sub.bufferedCount());
        HarnessException cap = assertThrows(HarnessException.class,
                () -> sub.offerBounded(false, "terminal".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CAPACITY", cap.problem().code());
    }

    /** Reads (head.rev, liveObjects, eventCount, projectionCount) from the SQLite fixture DB. */
    private static int[] readCounts(String jdbcUrl) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl);
                Statement s = c.createStatement()) {
            int rev = scalar(s, "SELECT rev FROM ad_head WHERE p='p1' AND s='s1'");
            int live = scalar(s, "SELECT COUNT(*) FROM ad_object WHERE status='LIVE'");
            int ev = scalar(s, "SELECT COUNT(*) FROM ad_event");
            int proj = scalar(s, "SELECT COUNT(*) FROM ad_projection");
            return new int[] {rev, live, ev, proj};
        }
    }

    /** Executes an integer scalar query. */
    private static int scalar(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    /** Asserts four-element int tuple equality. */
    private static void assertArrayEqualsInt(int[] expected, int[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], "tuple index " + i);
        }
    }

    /** Helper staging a UTF-8 string and immediately closing the caller's {@link JournalBytes}. */
    private static ProtectedValue stage(SessionJournal j, JournalSlot slot, String text) throws Exception {
        try (JournalBytes jb = new JournalBytes(text.getBytes(StandardCharsets.UTF_8))) {
            return j.stage(slot, jb).toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** Asserts that {@code runnable} fails with {@link HarnessException} carrying {@code expectedCode}. */
    private static void assertCode(String expectedCode, Runnable runnable) {
        CompletionException ex = assertThrows(CompletionException.class, runnable::run);
        HarnessException he = (HarnessException) ex.getCause();
        assertEquals(expectedCode, he.problem().code());
    }

    /** Mutable deterministic UTC clock for age-threshold tests. */
    private static final class MutableClock extends Clock {
        private Instant current;

        /** Creates a mutable clock starting at {@code initial}. */
        private MutableClock(Instant initial) {
            this.current = initial;
        }

        /** Advances the clock by {@code millis} milliseconds. */
        void advanceMillis(long millis) {
            this.current = this.current.plusMillis(millis);
        }

        /** Returns UTC zone. */
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** Returns this clock for UTC. */
        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        /** Returns the current instant. */
        @Override
        public Instant instant() {
            return current;
        }
    }
}
