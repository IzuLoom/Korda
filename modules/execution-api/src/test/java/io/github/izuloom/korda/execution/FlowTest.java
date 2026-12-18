package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.EventSubscription;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Reactive Flow event subscription, backpressure demand, single-subscriber enforcement, attach
 * floor resolution, and hostile cursor rejection tests (XA-F, XA-N).
 */
class FlowTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies XA-N demand 1/63/0 error, 1/63/66 delivery of 1..130, Long.MAX_VALUE saturation, and competing subscriber rejection. */
    @Test
    void demandBackpressureSaturationAndSingleSubscriberMatchXaN(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext alice = TestFixtures.fullContext("alice", T0, "k-flow");
        journal.reserve(spec, journal.approve(journal.evaluate(spec, alice).planId(), alice).toCompletableFuture().join(), alice);

        // Append events 2..129 + terminal Recorded at 130 (event 1 already created by reserve).
        for (long seq = 2; seq <= 129; seq++) {
            journal.appendRawEvent(TestFixtures.EXEC_E9, new ExecutionEvent(
                    1, TestFixtures.EXEC_E9, seq, "ev-" + seq, T0.plusMillis(seq), "tr",
                    Optional.empty(), new Cursor(""), new OutputAvailable(Channel.STDOUT, seq - 2, seq - 1)));
        }
        ExecutionReceipt receipt = new ExecutionReceipt(
                "rcpt-flow", 1L, TestFixtures.EXEC_E9, ExecutionDigests.spec(spec), TestFixtures.WORKSPACE,
                TestFixtures.POLICY_DIGEST, Optional.of(T0), T0.plusSeconds(2), Outcome.SUCCEEDED,
                OptionalInt.of(0), OptionalInt.empty(), TestFixtures.emptyChannels(),
                List.of(), List.of(), Cleanup.CLEAN, Optional.empty(), TestFixtures.EVIDENCE_DIGEST);
        journal.appendRawEvent(TestFixtures.EXEC_E9, new ExecutionEvent(
                1, TestFixtures.EXEC_E9, 130L, "ev-130", T0.plusMillis(130), "tr",
                Optional.empty(), new Cursor(""), new Recorded(receipt)));

        // Intercept max page limit requested from journal.events.
        AtomicInteger maxRequestedLimit = new AtomicInteger();
        ExecutionJournal spyJournal = new DelegatingJournal(journal, maxRequestedLimit);

        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            // 1. Demand 1, 63, 0 -> exactly 64 delivered then single IllegalArgumentException!
            EventSubscription pubNeg = new EventSubscription(
                    TestFixtures.EXEC_E9, new Cursor(""), new Cursor(""), alice,
                    spyJournal, journal, clock, io, timers, r -> {}, r -> {});
            CountDownLatch negDone = new CountDownLatch(1);
            List<Long> negSeqs = new CopyOnWriteArrayList<>();
            AtomicReference<Throwable> negErr = new AtomicReference<>();
            pubNeg.subscribe(new Flow.Subscriber<>() {
                private Flow.Subscription sub;
                /** Requests initial 1 item. */
                @Override public void onSubscribe(Flow.Subscription s) { this.sub = s; s.request(1); }
                /** Requests 63 after item 1, then illegal 0 after item 64. */
                @Override public void onNext(ExecutionEvent item) {
                    negSeqs.add(item.seq());
                    if (negSeqs.size() == 1) {
                        sub.request(63);
                    } else if (negSeqs.size() == 64) {
                        sub.request(0);
                    }
                }
                /** Captures IllegalArgumentException on zero demand. */
                @Override public void onError(Throwable t) { negErr.set(t); negDone.countDown(); }
                /** Should not complete on negative demand. */
                @Override public void onComplete() { negDone.countDown(); }
            });
            assertTrue(negDone.await(5, TimeUnit.SECONDS));
            assertEquals(64, negSeqs.size());
            assertInstanceOf(IllegalArgumentException.class, negErr.get());

            // 2. Fresh observation: demand 1, 63, 66 -> 1..130 once, max internal page <= 64!
            EventSubscription pubPos = new EventSubscription(
                    TestFixtures.EXEC_E9, new Cursor(""), new Cursor(""), alice,
                    spyJournal, journal, clock, io, timers, r -> {}, r -> {});
            CountDownLatch posDone = new CountDownLatch(1);
            List<Long> posSeqs = new CopyOnWriteArrayList<>();
            pubPos.subscribe(new Flow.Subscriber<>() {
                private Flow.Subscription sub;
                /** Requests 1 item. */
                @Override public void onSubscribe(Flow.Subscription s) { this.sub = s; s.request(1); }
                /** Requests 63 after item 1, then 66 after item 64. */
                @Override public void onNext(ExecutionEvent item) {
                    posSeqs.add(item.seq());
                    if (posSeqs.size() == 1) {
                        sub.request(63);
                    } else if (posSeqs.size() == 64) {
                        sub.request(66);
                    }
                }
                /** Should not fail. */
                @Override public void onError(Throwable t) { posDone.countDown(); }
                /** Completes after item 130. */
                @Override public void onComplete() { posDone.countDown(); }
            });

            // Competing subscriber on pubPos gets onSubscribe then onError(IllegalStateException) without disturbing first!
            AtomicReference<Throwable> competeErr = new AtomicReference<>();
            AtomicInteger competeSubscribe = new AtomicInteger();
            pubPos.subscribe(new Flow.Subscriber<>() {
                /** Counts onSubscribe before rejection. */
                @Override public void onSubscribe(Flow.Subscription s) { competeSubscribe.incrementAndGet(); }
                /** Unused on rejected subscriber. */
                @Override public void onNext(ExecutionEvent item) {}
                /** Captures IllegalStateException. */
                @Override public void onError(Throwable t) { competeErr.set(t); }
                /** Unused on rejected subscriber. */
                @Override public void onComplete() {}
            });
            assertEquals(1, competeSubscribe.get());
            assertInstanceOf(IllegalStateException.class, competeErr.get());

            assertTrue(posDone.await(5, TimeUnit.SECONDS));
            assertEquals(130, posSeqs.size());
            assertEquals(1L, posSeqs.get(0));
            assertEquals(130L, posSeqs.get(129));
            assertTrue(maxRequestedLimit.get() <= 64, "Internal page exceeded 64: " + maxRequestedLimit.get());

            // 3. Long.MAX_VALUE twice -> no signed wraparound!
            EventSubscription pubSat = new EventSubscription(
                    TestFixtures.EXEC_E9, new Cursor(""), new Cursor(""), alice,
                    spyJournal, journal, clock, io, timers, r -> {}, r -> {});
            CountDownLatch satDone = new CountDownLatch(1);
            AtomicInteger satCount = new AtomicInteger();
            pubSat.subscribe(new Flow.Subscriber<>() {
                /** Requests Long.MAX_VALUE twice. */
                @Override public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                    s.request(Long.MAX_VALUE);
                }
                /** Counts delivered items. */
                @Override public void onNext(ExecutionEvent item) { satCount.incrementAndGet(); }
                /** Should not fail. */
                @Override public void onError(Throwable t) { satDone.countDown(); }
                /** Completes normally. */
                @Override public void onComplete() { satDone.countDown(); }
            });
            assertTrue(satDone.await(5, TimeUnit.SECONDS));
            assertEquals(130, satCount.get());
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-N authorized position pairs (32x0x00 at pos 50 vs 32x0x7f at pos 12), both input orders, 51/52 terminal, and hostile tokens. */
    @Test
    void authorizedCursorPairsLexicalInversionAndRevocationMatchXaN(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext alice = TestFixtures.fullContext("alice", T0, "k-pairs");
        journal.reserve(spec, journal.approve(journal.evaluate(spec, alice).planId(), alice).toCompletableFuture().join(), alice);

        for (long seq = 2; seq <= 50; seq++) {
            journal.appendRawEvent(TestFixtures.EXEC_E9, new ExecutionEvent(
                    1, TestFixtures.EXEC_E9, seq, "ev-" + seq, T0.plusMillis(seq), "tr",
                    Optional.empty(), new Cursor(""), new OutputAvailable(Channel.STDOUT, seq - 2, seq - 1)));
        }

        byte[] zeros32 = new byte[32];
        byte[] sevens32 = new byte[32];
        Arrays.fill(sevens32, (byte) 0x7f);
        Cursor cur50 = journal.registerDeterministicCursor(TestFixtures.EXEC_E9, 50L, alice, zeros32, T0.plusSeconds(300));
        Cursor cur12 = journal.registerDeterministicCursor(TestFixtures.EXEC_E9, 12L, alice, sevens32, T0.plusSeconds(300));
        assertTrue(cur50.value().compareTo(cur12.value()) < 0, "Position 50 token must be lexically smaller");

        // Resolve BOTH input orders with 50-event live log -> resolved=50, 0 events, next=cur50, more=false, complete=false!
        EventPage pOrder1 = journal.events(TestFixtures.EXEC_E9, cur50, cur12, 10, alice);
        EventPage pOrder2 = journal.events(TestFixtures.EXEC_E9, cur12, cur50, 10, alice);
        for (EventPage p : List.of(pOrder1, pOrder2)) {
            assertEquals(50L, p.resolved());
            assertTrue(p.events().isEmpty());
            assertEquals(cur50, p.next());
            assertFalse(p.more());
            assertFalse(p.complete());
        }

        // Append 51 and terminal 52 -> read 1 at a time: 51 (more=true), 52 (complete=true), resume 52 (empty, complete=true)!
        journal.appendRawEvent(TestFixtures.EXEC_E9, new ExecutionEvent(
                1, TestFixtures.EXEC_E9, 51L, "ev-51", T0.plusMillis(51), "tr",
                Optional.empty(), new Cursor(""), new OutputAvailable(Channel.STDOUT, 50, 51)));
        ExecutionReceipt receipt = new ExecutionReceipt(
                "rcpt-52", 1L, TestFixtures.EXEC_E9, ExecutionDigests.spec(spec), TestFixtures.WORKSPACE,
                TestFixtures.POLICY_DIGEST, Optional.of(T0), T0.plusSeconds(2), Outcome.SUCCEEDED,
                OptionalInt.of(0), OptionalInt.empty(), TestFixtures.emptyChannels(),
                List.of(), List.of(), Cleanup.CLEAN, Optional.empty(), TestFixtures.EVIDENCE_DIGEST);
        journal.appendRawEvent(TestFixtures.EXEC_E9, new ExecutionEvent(
                1, TestFixtures.EXEC_E9, 52L, "ev-52", T0.plusMillis(52), "tr",
                Optional.empty(), new Cursor(""), new Recorded(receipt)));

        EventPage p51 = journal.events(TestFixtures.EXEC_E9, cur50, cur12, 1, alice);
        assertEquals(1, p51.events().size());
        assertEquals(51L, p51.events().get(0).seq());
        assertTrue(p51.more());
        assertFalse(p51.complete());

        EventPage p52 = journal.events(TestFixtures.EXEC_E9, cur50, p51.next(), 1, alice);
        assertEquals(1, p52.events().size());
        assertEquals(52L, p52.events().get(0).seq());
        assertFalse(p52.more());
        assertTrue(p52.complete());

        EventPage pTail = journal.events(TestFixtures.EXEC_E9, cur50, p52.next(), 1, alice);
        assertTrue(pTail.events().isEmpty());
        assertFalse(pTail.more());
        assertTrue(pTail.complete());

        // Tampered token, foreign subject, revoked older token, and pruned token ALL fail explicitly!
        Cursor tampered = new Cursor("B" + cur50.value().substring(1));
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> journal.events(TestFixtures.EXEC_E9, cur50, tampered, 1, alice)).problem().code());

        CallContext bob = TestFixtures.fullContext("bob", T0, "k-bob");
        assertEquals("ACCESS_DENIED",
                assertThrows(ExecutionException.class, () -> journal.events(TestFixtures.EXEC_E9, cur50, cur12, 1, bob)).problem().code());

        // Revoke OLDER token cur12 -> fails even though cur50 is newer!
        journal.revokeCursor(cur12);
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> journal.events(TestFixtures.EXEC_E9, cur50, cur12, 1, alice)).problem().code());

        // Prune history -> empty origin cursor fails CURSOR_EXPIRED!
        journal.pruneEventsThrough(TestFixtures.EXEC_E9, 5L);
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> journal.events(TestFixtures.EXEC_E9, new Cursor(""), new Cursor(""), 1, alice)).problem().code());
    }

    /** Spy journal wrapper recording maximum {@code events(..., limit, ...)} page limit requested. */
    private static final class DelegatingJournal implements ExecutionJournal {
        private final ExecutionJournal delegate;
        private final AtomicInteger maxLimit;

        /** Wraps {@code delegate} recording max event page limit. */
        private DelegatingJournal(ExecutionJournal delegate, AtomicInteger maxLimit) {
            this.delegate = delegate;
            this.maxLimit = maxLimit;
        }

        /** Delegates reserve. */
        @Override public Reservation reserve(ExecutionSpec spec, ApprovedPlan plan, CallContext ctx) { return delegate.reserve(spec, plan, ctx); }
        /** Delegates load. */
        @Override public ExecutionSnapshot load(ExecutionId id) { return delegate.load(id); }
        /** Delegates initialReceipt. */
        @Override public Optional<ExecutionReceipt> initialReceipt(ExecutionId id, CallContext ctx) { return delegate.initialReceipt(id, ctx); }
        /** Delegates commit. */
        @Override public boolean commit(long expectedRevision, RuntimeRow next, List<ExecutionEvent> events) { return delegate.commit(expectedRevision, next, events); }
        /** Delegates pending. */
        @Override public JournalPage<ExecutionSnapshot> pending(Optional<String> continuation, int limit) { return delegate.pending(continuation, limit); }
        /** Records requested limit and delegates events. */
        @Override public EventPage events(ExecutionId id, Cursor floor, Cursor after, int limit, CallContext ctx) {
            maxLimit.accumulateAndGet(limit, Math::max);
            return delegate.events(id, floor, after, limit, ctx);
        }
        /** Delegates outbox. */
        @Override public JournalPage<ReceiptAttempt> outbox(Optional<String> continuation, int limit) { return delegate.outbox(continuation, limit); }
        /** Delegates defer. */
        @Override public boolean defer(String receiptId, long revision, long expectedAttempts, Duration delay) { return delegate.defer(receiptId, revision, expectedAttempts, delay); }
        /** Delegates ack. */
        @Override public void ack(String receiptId, long revision) { delegate.ack(receiptId, revision); }
        /** Delegates row. */
        @Override public RuntimeRow row(ExecutionId id) { return delegate.row(id); }
        /** Delegates claim. */
        @Override public Optional<RuntimeRow> claim(ExecutionId id, long expectedRevision, String owner, Instant until) { return delegate.claim(id, expectedRevision, owner, until); }
        /** Delegates cursor. */
        @Override public Cursor cursor(ExecutionId id, long seq, CallContext ctx) { return delegate.cursor(id, seq, ctx); }
    }
}
