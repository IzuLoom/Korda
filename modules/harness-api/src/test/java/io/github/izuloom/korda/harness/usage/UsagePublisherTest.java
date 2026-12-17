package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.caller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.simpleTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.vectorA;
import static io.github.izuloom.korda.harness.TestFixtures.vectorB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link UsageService#watch(UsageScope, Cursor, CallContext)} and
 * {@link UsageService#raw(UsageFactId, CallContext)} covering US-D05 and US-T10: empty/resume
 * cursors, eventless corroboration skipping, demand 0 error, 300-change bounded backpressure,
 * revocation termination, cross-tenant cursor denial, and viewer vs auditor vs expired raw access.
 */
class UsagePublisherTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private TestFixtures.InMemoryUsageStore store;
    private TestFixtures.FakeUsageAccess access;
    private UsageLedger ledger;

    /** Creates the usage-publisher contract test suite. */
    UsagePublisherTest() {}

    /** Initializes store, access policy, and recovered ledger before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "usage-pub-test");
        store = new TestFixtures.InMemoryUsageStore(1, false);
        access = new TestFixtures.FakeUsageAccess(clock);
        ledger = UsageLedgers.open("unit", store, access, clock, worker);
        await(ledger.recover());
    }

    /** Closes ledger and shuts down worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (ledger != null) {
            ledger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * US-D05: verifies empty-cursor watch, eventless corroboration skipping, resuming from the
     * first issued cursor receives only subsequent events, observer never advances store ACK,
     * demand 0 produces a single {@link IllegalArgumentException}, and 300 buffered changes remain
     * bounded without losing durable records.
     *
     * @throws Exception if latch coordination fails
     */
    @Test
    void verifiesWatchCursorsEventlessSkippingDemandZeroAnd300ChangeBackpressure() throws Exception {
        CallContext alice = defaultCaller("pub_1", clock);
        SessionId sid = new SessionId("s_pub");
        RunId rid = new RunId("r_pub");
        UsageScope runScope = new UsageScope(sid, Optional.of(rid), Optional.empty(), "ns");

        // Record A (event 1), eventless corroboration echo of A, then B (event 2)
        ModelCallId mcA = new ModelCallId("mc_a");
        ModelCallId mcB = new ModelCallId("mc_b");
        UsageScope scopeA = new UsageScope(sid, Optional.of(rid), Optional.of(mcA), "ns");
        UsageScope scopeB = new UsageScope(sid, Optional.of(rid), Optional.of(mcB), "ns");

        AttemptUsage attA = TestFixtures.attemptUsage(scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, vectorA(BASE_TIME), BASE_TIME, Optional.empty());
        AttemptUsage attB = TestFixtures.attemptUsage(scopeB, new AttemptId("b"), Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, vectorB(BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());

        await(ledger.sink().record(TestFixtures.observation("obs_a", scopeA, List.of(), "cloud", attA, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));
        // Eventless corroboration (different source, identical confirmed counts)
        await(ledger.sink().record(TestFixtures.observation("obs_a_corrob", scopeA, List.of(), "cloud", attA, "adk-echo", 1L, StreamMode.SINGLE, BASE_TIME.plusMillis(1), true, false)));
        await(ledger.sink().record(TestFixtures.observation("obs_b", scopeB, List.of(), "cloud", attB, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true)));

        // Watch from empty cursor requesting 2 events -> receives A and B, skipping eventless corroboration
        BoundedUsageSubscriber sub1 = new BoundedUsageSubscriber(2);
        ledger.service().watch(runScope, new Cursor(""), alice).subscribe(sub1);
        assertTrue(sub1.awaitCount(2, 5, TimeUnit.SECONDS), "Expected 2 visible events");
        sub1.cancel();

        List<UsageEvent> firstTwo = sub1.events();
        assertEquals(2, firstTwo.size());
        assertFalse(firstTwo.get(0).cursor().value().isEmpty(), "Delivered UsageEvent must carry a fresh non-empty cursor");
        assertTrue(firstTwo.get(1).seq() > firstTwo.get(0).seq());

        // Observer must NEVER advance UsageStore.acknowledged
        assertEquals(0L, await(store.head("unit")).acknowledged(),
                "Watch subscribers must never advance durable store acknowledgment");

        // Resume with first issued cursor -> must deliver ONLY the second event (B)
        Cursor afterFirst = firstTwo.get(0).cursor();
        BoundedUsageSubscriber resumed = new BoundedUsageSubscriber(1);
        ledger.service().watch(runScope, afterFirst, alice).subscribe(resumed);
        assertTrue(resumed.awaitCount(1, 5, TimeUnit.SECONDS));
        resumed.cancel();
        assertEquals(firstTwo.get(1).eventId(), resumed.events().getFirst().eventId());

        // Demand 0 -> single onError(IllegalArgumentException)
        DemandZeroUsageSubscriber zeroSub = new DemandZeroUsageSubscriber();
        ledger.service().watch(runScope, new Cursor(""), alice).subscribe(zeroSub);
        assertTrue(zeroSub.awaitError(5, TimeUnit.SECONDS));
        assertEquals(1, zeroSub.errorCount());
        assertInstanceOf(IllegalArgumentException.class, zeroSub.error());

        // Hold a subscriber with 0 initial demand while recording 300 new changes
        SessionId sidBurst = new SessionId("s_burst");
        RunId ridBurst = new RunId("r_burst");
        UsageScope burstScope = new UsageScope(sidBurst, Optional.of(ridBurst), Optional.empty(), "ns");
        BoundedUsageSubscriber heldSub = new BoundedUsageSubscriber(0);
        ledger.service().watch(burstScope, new Cursor(""), alice).subscribe(heldSub);
        assertTrue(heldSub.awaitSubscribed(5, TimeUnit.SECONDS));

        for (int i = 0; i < 300; i++) {
            ModelCallId mcid = new ModelCallId("mc_burst_" + i);
            UsageScope cScope = new UsageScope(sidBurst, Optional.of(ridBurst), Optional.of(mcid), "ns");
            AttemptUsage att = TestFixtures.attemptUsage(
                    cScope, new AttemptId("att_b_" + i), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.SUCCEEDED, simpleTotalVector(1, BASE_TIME), BASE_TIME.plusMillis(i), Optional.empty());
            await(ledger.sink().record(TestFixtures.observation(
                    "obs_burst_" + i, cScope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusMillis(i), true, true)));
        }
        assertEquals(0, heldSub.events().size(), "Zero demand must deliver zero items");

        // Release demand for all 300 items -> all 300 durable changes delivered cleanly
        heldSub.request(300L);
        assertTrue(heldSub.awaitCount(300, 5, TimeUnit.SECONDS), "All 300 durable events must be delivered after demand");
        heldSub.cancel();
        assertEquals(300, heldSub.events().size());
        assertEquals(0L, await(store.head("unit")).acknowledged());
    }

    /**
     * US-D05 & US-T10: verifies access revocation terminates active watch, cross-tenant cursor
     * replay fails closed, viewer is denied raw lookup without leaking existence, auditor reads
     * valid raw reference, and expired raw object returns {@code GONE} to an authorized auditor.
     *
     * @throws Exception if latch coordination fails
     */
    @Test
    void enforcesRevocationCrossTenantDenialAndViewerAuditorExpiredRawAccess() throws Exception {
        CallContext viewer = new CallContext(
                "alice", "ns", Set.of("usage:read"), 1L, "r_v", "t_v", clock.instant().plusSeconds(300), "k_v");
        CallContext auditor = new CallContext(
                "auditor1", "ns", Set.of("usage:read", "usage:raw"), 1L, "r_a", "t_a", clock.instant().plusSeconds(300), "k_a");
        CallContext otherTenant = caller("mallory", "other-ns", 1L, "k_m", clock);

        SessionId sid = new SessionId("s_raw");
        RunId rid = new RunId("r_raw");
        ModelCallId mcid = new ModelCallId("mc_raw");
        UsageScope callScope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        UsageScope runScope = new UsageScope(sid, Optional.of(rid), Optional.empty(), "ns");

        RawUsageRef rawRef = new RawUsageRef(
                "genai", "2.7.0", "v1", "wire", CaptureKind.WIRE_USAGE,
                "raw_obj_1", SAMPLE_SHA256_A, "auditor-only", BASE_TIME.plusSeconds(60));
        AttemptUsage att = TestFixtures.attemptUsage(
                callScope, new AttemptId("a_raw"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, vectorA(BASE_TIME), BASE_TIME, Optional.of(rawRef));
        IngestResult recorded = await(ledger.sink().record(TestFixtures.observation(
                "obs_raw", callScope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

        // Viewer can read summary, but is DENIED raw lookup
        UsageSummary viewerSummary = await(ledger.service().run(rid, TestFixtures.defaultRollup(), viewer));
        assertEquals(1300L, viewerSummary.knownTotals().fields().get("providerTotal").value().orElseThrow());
        assertHarnessProblem(ledger.service().raw(recorded.factId(), viewer), "DENIED");

        // Auditor can read valid raw reference before expiry
        RawUsageRef loaded = await(ledger.service().raw(recorded.factId(), auditor));
        assertEquals("raw_obj_1", loaded.objectId());
        assertEquals(SAMPLE_SHA256_A, loaded.sha256());

        // Advance clock past raw expiry -> authorized auditor receives GONE; viewer still DENIED
        clock.advance(Duration.ofSeconds(61));
        assertHarnessProblem(ledger.service().raw(recorded.factId(), auditor), "GONE");
        assertHarnessProblem(ledger.service().raw(recorded.factId(), viewer), "DENIED");

        // Capture a valid cursor under ns, then replay under otherTenant -> denied before disclosure
        BoundedUsageSubscriber legit = new BoundedUsageSubscriber(1);
        ledger.service().watch(runScope, new Cursor(""), viewer).subscribe(legit);
        assertTrue(legit.awaitCount(1, 5, TimeUnit.SECONDS));
        Cursor aliceCursor = legit.events().getFirst().cursor();
        legit.cancel();

        BoundedUsageSubscriber crossTenant = new BoundedUsageSubscriber(5);
        ledger.service().watch(runScope, aliceCursor, otherTenant).subscribe(crossTenant);
        assertTrue(crossTenant.awaitError(5, TimeUnit.SECONDS));
        assertTrue(crossTenant.events().isEmpty(), "Cross-tenant cursor replay must disclose zero events");

        // Dynamic revocation terminates watch on next batch
        AtomicBoolean permitted = new AtomicBoolean(true);
        access.setPolicy((scope, raw, c) -> permitted.get() && scope.namespace().equals(c.namespace()));
        BoundedUsageSubscriber liveWatch = new BoundedUsageSubscriber(1);
        ledger.service().watch(runScope, new Cursor(""), viewer).subscribe(liveWatch);
        assertTrue(liveWatch.awaitCount(1, 5, TimeUnit.SECONDS));

        permitted.set(false);
        // Trigger a new event and request next item -> revoked subscriber must terminate with error
        ModelCallId mc2 = new ModelCallId("mc_raw2");
        UsageScope scope2 = new UsageScope(sid, Optional.of(rid), Optional.of(mc2), "ns");
        AttemptUsage att2 = TestFixtures.attemptUsage(
                scope2, new AttemptId("a_raw2"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, simpleTotalVector(10, clock.instant()), clock.instant(), Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_raw2", scope2, List.of(), "cloud", att2, "wire", 1L, StreamMode.SINGLE, clock.instant(), true, true)));
        liveWatch.request(1L);
        assertTrue(liveWatch.awaitError(5, TimeUnit.SECONDS), "Revoked watcher must terminate with error");
        assertNotNull(liveWatch.error());
    }

    /** Controllable {@link Flow.Subscriber} for {@link UsageEvent} demand and cursor tests. */
    private static final class BoundedUsageSubscriber implements Flow.Subscriber<UsageEvent> {
        private final long initialDemand;
        private final List<UsageEvent> received = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        private final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        private final CountDownLatch subscribedLatch = new CountDownLatch(1);
        private final CountDownLatch errorLatch = new CountDownLatch(1);
        private final Object countLock = new Object();

        /**
         * Creates a subscriber requesting {@code initialDemand} on subscription.
         *
         * @param initialDemand initial request count (0 holds demand)
         */
        private BoundedUsageSubscriber(long initialDemand) {
            this.initialDemand = initialDemand;
        }

        /** Stores subscription and requests {@code initialDemand} if positive. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subRef.set(subscription);
            subscribedLatch.countDown();
            if (initialDemand > 0) {
                subscription.request(initialDemand);
            }
        }

        /** Records each delivered event and wakes waiters. */
        @Override
        public void onNext(UsageEvent item) {
            synchronized (countLock) {
                received.add(item);
                countLock.notifyAll();
            }
        }

        /** Records terminal error and wakes waiters. */
        @Override
        public void onError(Throwable throwable) {
            errorRef.set(throwable);
            errorLatch.countDown();
            synchronized (countLock) {
                countLock.notifyAll();
            }
        }

        /** Wakes waiters on completion. */
        @Override
        public void onComplete() {
            synchronized (countLock) {
                countLock.notifyAll();
            }
        }

        /**
         * Issues additional demand on the active subscription.
         *
         * @param n demand count
         */
        private void request(long n) {
            Flow.Subscription s = subRef.get();
            if (s != null) {
                s.request(n);
            }
        }

        /** Cancels the active subscription if present. */
        private void cancel() {
            Flow.Subscription s = subRef.get();
            if (s != null) {
                s.cancel();
            }
        }

        /**
         * Awaits {@link #onSubscribe(Flow.Subscription)}.
         *
         * @param timeout wait duration
         * @param unit wait unit
         * @return {@code true} if subscribed in time
         * @throws InterruptedException if interrupted
         */
        private boolean awaitSubscribed(long timeout, TimeUnit unit) throws InterruptedException {
            return subscribedLatch.await(timeout, unit);
        }

        /**
         * Awaits arrival of at least {@code target} events.
         *
         * @param target minimum event count
         * @param timeout wait duration
         * @param unit wait unit
         * @return {@code true} if target reached before timeout
         * @throws InterruptedException if interrupted
         */
        private boolean awaitCount(int target, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (countLock) {
                while (received.size() < target && errorRef.get() == null) {
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0) {
                        return false;
                    }
                    countLock.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
                }
                return received.size() >= target;
            }
        }

        /**
         * Awaits terminal error notification.
         *
         * @param timeout wait duration
         * @param unit wait unit
         * @return {@code true} if error received before timeout
         * @throws InterruptedException if interrupted
         */
        private boolean awaitError(long timeout, TimeUnit unit) throws InterruptedException {
            return errorLatch.await(timeout, unit);
        }

        /**
         * Returns a snapshot of received events.
         *
         * @return immutable list of events
         */
        private List<UsageEvent> events() {
            synchronized (countLock) {
                return List.copyOf(received);
            }
        }

        /**
         * Returns the recorded error, or null if none.
         *
         * @return error or null
         */
        private Throwable error() {
            return errorRef.get();
        }
    }

    /** Subscriber requesting 0 demand to verify single {@link IllegalArgumentException}. */
    private static final class DemandZeroUsageSubscriber implements Flow.Subscriber<UsageEvent> {
        private final AtomicInteger errorCount = new AtomicInteger();
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch errored = new CountDownLatch(1);

        /** Creates a demand-zero usage subscriber. */
        private DemandZeroUsageSubscriber() {}

        /** Requests invalid demand 0. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(0L);
        }

        /** Ignores unexpected items. */
        @Override
        public void onNext(UsageEvent item) {}

        /** Records error count and throwable. */
        @Override
        public void onError(Throwable throwable) {
            error.compareAndSet(null, throwable);
            errorCount.incrementAndGet();
            errored.countDown();
        }

        /** Releases latch on unexpected completion. */
        @Override
        public void onComplete() {
            errored.countDown();
        }

        /**
         * Awaits error callback.
         *
         * @param timeout duration
         * @param unit time unit
         * @return {@code true} if error arrived
         * @throws InterruptedException if interrupted
         */
        private boolean awaitError(long timeout, TimeUnit unit) throws InterruptedException {
            return errored.await(timeout, unit);
        }

        /**
         * Returns total {@code onError} calls.
         *
         * @return error count
         */
        private int errorCount() {
            return errorCount.get();
        }

        /**
         * Returns the first recorded throwable.
         *
         * @return throwable
         */
        private Throwable error() {
            return error.get();
        }
    }
}
