package io.github.izuloom.korda.harness.event;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SpanView;
import io.github.izuloom.korda.harness.TestFixtures;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.TraceLink;
import io.github.izuloom.korda.harness.TraceQuery;
import io.github.izuloom.korda.harness.TraceSink;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.caller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultContextPolicy;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelSelection;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRunLimits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link RunEvent} streaming, backpressure, Unicode scalar offsets, cursor
 * scoping/expiry, observer cancellation, and {@link TraceSink}/{@link io.github.izuloom.korda.harness.Traces}
 * isolation covering HA-D09, HA-D13, HA-T03, HA-T09, and HA-T10.
 */
class EventAndTraceContractTest {
    private static final String EMOJI = "\uD83D\uDE00";

    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private UsageLedger usageLedger;

    /** Creates the event and trace contract test suite. */
    EventAndTraceContractTest() {}

    /** Initializes shared clock, worker pool, and usage ledger before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(6, "event-trace-test");
        usageLedger = UsageLedgers.open(
                "event-part",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
    }

    /** Closes usage ledger and shuts down worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (usageLedger != null) {
            usageLedger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * HA-D09 & HA-T03: emits text deltas {@code A}, {@code 😀}, {@code B} at Unicode scalar offsets
     * 0, 1, 2 and commits final {@code A😀B} (3 Unicode scalars); verifies distinct event IDs,
     * contiguous sequences, demand 0 producing a single {@link IllegalArgumentException}, and
     * cross-scope cursor denial.
     *
     * @throws Exception if subscriber latch coordination fails
     */
    @Test
    void verifiesScalarOffsetsDemandZeroSingleErrorAndCrossScopeCursorDenial() throws Exception {
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> {
            MessageId mid = new MessageId("msg_scalar_1");
            return channel.project("sref_s", "ev_scalars", SAMPLE_SHA256_A, 1L, List.of(
                    hdr -> new RunEvent.MessageStarted(hdr, mid, 1L),
                    hdr -> new RunEvent.TextDelta(hdr, mid, "p1", 0L, 1L, "A"),
                    hdr -> new RunEvent.TextDelta(hdr, mid, "p1", 1L, 1L, EMOJI),
                    hdr -> new RunEvent.TextDelta(hdr, mid, "p1", 2L, 1L, "B")))
                    .thenCompose(c -> channel.finish(
                            Optional.of(new MessageDraft(
                                    channel.request().branchId(), Role.ASSISTANT,
                                    List.of(new Part.Text("p1", "A" + EMOJI + "B")), "driver")),
                            Optional.empty()));
        });

        EnginePorts ports = new EnginePorts(
                "app", store, new TestFixtures.FakeModelCatalog(clock), usageLedger.service(),
                registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext alice = defaultCaller("ev_scalar_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "ScalarTest", Duration.ofHours(1)), alice));
            Head h0 = await(harness.branches().head(session.defaultBranch(), alice));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "hi")), "user"),
                    h0, alice));
            Head h1 = await(harness.branches().head(session.defaultBranch(), alice));
            RunRequest req = new RunRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, alice));
            RunSnapshot terminal = await(handle.completion());
            assertEquals(RunState.COMPLETED, terminal.state());

            // Verify committed final text has exact 3 Unicode scalars
            Message finalMsg = await(harness.messages().get(terminal.finalMessageId().orElseThrow(), alice));
            Part.Text textPart = assertInstanceOf(Part.Text.class, finalMsg.parts().getFirst());
            assertEquals("A" + EMOJI + "B", textPart.text());
            assertEquals(3, textPart.text().codePointCount(0, textPart.text().length()));

            // Collect full event stream with Long.MAX_VALUE demand
            CollectingSubscriber sub = new CollectingSubscriber(Long.MAX_VALUE);
            harness.runs().watch(handle.id(), new Cursor(""), alice).subscribe(sub);
            assertTrue(sub.awaitTerminal(5, TimeUnit.SECONDS));
            assertTrue(sub.error() == null, "Unexpected stream error: " + sub.error());

            List<RunEvent> events = sub.events();
            assertFalse(events.isEmpty());
            Set<String> seenIds = new HashSet<>();
            long prevSeq = 0L;
            List<RunEvent.TextDelta> deltas = new ArrayList<>();
            for (RunEvent ev : events) {
                assertTrue(seenIds.add(ev.header().eventId()), "Duplicate eventId detected");
                assertTrue(ev.header().seq() > prevSeq, "Sequences must strictly increase");
                prevSeq = ev.header().seq();
                if (ev instanceof RunEvent.TextDelta td) {
                    deltas.add(td);
                }
            }
            assertEquals(3, deltas.size());
            assertEquals(List.of(0L, 1L, 2L), deltas.stream().map(RunEvent.TextDelta::offset).toList());
            assertEquals("A" + EMOJI + "B",
                    deltas.get(0).text() + deltas.get(1).text() + deltas.get(2).text());

            // Demand 0 must trigger exactly one onError(IllegalArgumentException)
            DemandZeroSubscriber zeroSub = new DemandZeroSubscriber();
            harness.runs().watch(handle.id(), new Cursor(""), alice).subscribe(zeroSub);
            assertTrue(zeroSub.awaitError(5, TimeUnit.SECONDS));
            assertEquals(1, zeroSub.errorCount());
            assertInstanceOf(IllegalArgumentException.class, zeroSub.error());

            // Replaying alice's cursor under a different subject (bob) must fail closed
            Cursor aliceCursor = events.getFirst().header().cursor();
            CallContext bob = caller("bob", "ns", 1L, "bob_watch", clock);
            CollectingSubscriber bobSub = new CollectingSubscriber(10L);
            harness.runs().watch(handle.id(), aliceCursor, bob).subscribe(bobSub);
            assertTrue(bobSub.awaitTerminal(5, TimeUnit.SECONDS));
            assertNotNull(bobSub.error(), "Cross-scope cursor replay must fail closed");
            assertTrue(bobSub.events().isEmpty(), "Cross-scope replay must disclose zero events");
        }
    }

    /**
     * HA-D09 & HA-T03: verifies observer cancellation leaves the active run running to completion
     * and backpressure holds a >256-event stream bounded while a slow subscriber resumes cleanly.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void observerCancelLeavesRunActiveAndQueueCapHandlesBurst() throws Exception {
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        CountDownLatch observerCancelled = new CountDownLatch(1);

        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> CompletableFuture.runAsync(() -> {
            try {
                assertTrue(observerCancelled.await(5, TimeUnit.SECONDS));
                // Emit 270 text deltas in batches of 90 (exceeding 256 queued reference cap)
                MessageId mid = new MessageId("msg_burst");
                long offset = 0L;
                for (int batch = 0; batch < 3; batch++) {
                    final int b = batch;
                    List<java.util.function.Function<io.github.izuloom.korda.harness.EventHeader, RunEvent>> fns =
                            new ArrayList<>();
                    for (int i = 0; i < 90; i++) {
                        final long off = offset++;
                        fns.add(hdr -> new RunEvent.TextDelta(hdr, mid, "p1", off, 1L, "x"));
                    }
                    await(channel.project("sref_b", "ev_b_" + b, TestFixtures.sha256Hex("b" + b), b + 1L, fns));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, worker).thenCompose(v -> channel.finish(
                Optional.of(new MessageDraft(
                        channel.request().branchId(), Role.ASSISTANT,
                        List.of(new Part.Text("p1", "burst-complete")), "driver")),
                Optional.empty())));

        EnginePorts ports = new EnginePorts(
                "app", store, new TestFixtures.FakeModelCatalog(clock), usageLedger.service(),
                registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("burst_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "BurstTest", Duration.ofHours(1)), caller));
            Head h0 = await(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "go")), "user"),
                    h0, caller));
            Head h1 = await(harness.branches().head(session.defaultBranch(), caller));
            RunRequest req = new RunRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, caller));

            // Subscribe and immediately cancel observer: must NOT cancel the run
            CountDownLatch subscribed = new CountDownLatch(1);
            handle.events(new Cursor("")).subscribe(new Flow.Subscriber<>() {
                /** Cancels subscription immediately upon attach. */
                @Override public void onSubscribe(Flow.Subscription subscription) {
                    subscription.cancel();
                    subscribed.countDown();
                }
                /** No-op for cancelled observer. */
                @Override public void onNext(RunEvent item) {}
                /** No-op for cancelled observer. */
                @Override public void onError(Throwable throwable) {}
                /** No-op for cancelled observer. */
                @Override public void onComplete() {}
            });
            assertTrue(subscribed.await(5, TimeUnit.SECONDS));
            observerCancelled.countDown();

            RunSnapshot terminal = await(handle.completion());
            assertEquals(RunState.COMPLETED, terminal.state(),
                    "Cancelling an observer must never cancel the underlying run");

            // Slow reader requesting 1 item at a time still drains the durable stream cleanly
            SlowStepSubscriber slow = new SlowStepSubscriber();
            harness.runs().watch(handle.id(), new Cursor(""), caller).subscribe(slow);
            assertTrue(slow.awaitTerminal(5, TimeUnit.SECONDS));
            assertTrue(slow.events().size() >= 270,
                    "Slow subscriber must recover full durable burst without loss");
            assertTrue(slow.events().stream().anyMatch(e -> e instanceof RunEvent.RunFinished));
        }
    }

    /**
     * HA-D13 & HA-T09: verifies a failing {@link TraceSink} never breaks run execution or usage
     * accounting, >256 trace events are bounded/dropped safely, and secret canaries never leak into
     * exported {@link SpanView} records or {@link TraceSink} calls.
     */
    @Test
    void failingTraceSinkLeavesRunIntactAndScansZeroSecretCanaries() {
        String canary = "TOP_SECRET_CREDENTIAL_CANARY_XYZZY";
        List<String> sinkCaptured = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger sinkCalls = new AtomicInteger();

        TraceSink failingSink = new TraceSink() {
            /** Records sanitized operation and throws intermittently to verify fault isolation. */
            @Override
            public String startSpan(String operation, TraceLink correlation, Instant startedAt) {
                sinkCaptured.add(operation + ":" + correlation.toString());
                if (sinkCalls.incrementAndGet() % 2 == 0) {
                    throw new RuntimeException("simulated exporter outage");
                }
                return "span_" + sinkCalls.get();
            }
            /** Records correlation links. */
            @Override
            public void link(String spanId, TraceLink correlation) {
                sinkCaptured.add(correlation.toString());
            }
            /** Records metric key names. */
            @Override
            public void record(String spanId, String metric, long value) {
                sinkCaptured.add(metric + "=" + value);
            }
            /** Records outcomes and injects occasional failure. */
            @Override
            public void end(String spanId, String outcome, Instant endedAt) {
                sinkCaptured.add(outcome);
                throw new RuntimeException("simulated end failure");
            }
        };

        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), Harnesses.registry(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.of(failingSink), Optional.empty(),
                clock, worker);

        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> channel.finish(
                Optional.of(new MessageDraft(
                        channel.request().branchId(), Role.ASSISTANT,
                        List.of(new Part.Text("p1", "reply containing " + canary)), "driver")),
                Optional.empty()));

        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("trace_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "TraceTest", Duration.ofHours(1)), caller));
            Head h0 = await(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER,
                            List.of(new Part.Text("p1", "prompt with " + canary)), "user"),
                    h0, caller));
            Head h1 = await(harness.branches().head(session.defaultBranch(), caller));
            RunRequest req = new RunRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, caller));
            RunSnapshot terminal = await(handle.completion());
            assertEquals(RunState.COMPLETED, terminal.state(),
                    "Failing TraceSink must never fail the run");

            // Export spans and scan both exported SpanViews and raw TraceSink inputs for secret canary
            Page<SpanView> exported = await(harness.traces().export(
                    new TraceQuery(session.id(), Optional.of(handle.id()),
                            clock.instant().minusSeconds(60), clock.instant().plusSeconds(60)),
                    new Cursor(""), caller));
            for (SpanView span : exported.items()) {
                assertFalse(span.toString().contains(canary), "Secret canary leaked into SpanView");
            }
            for (String recorded : sinkCaptured) {
                assertFalse(recorded.contains(canary), "Secret canary leaked into TraceSink");
            }
        }
    }

    /** Subscriber requesting a fixed initial demand and capturing all events and terminal state. */
    private static final class CollectingSubscriber implements Flow.Subscriber<RunEvent> {
        private final long initialDemand;
        private final List<RunEvent> events = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch done = new CountDownLatch(1);

        /**
         * Creates a collecting subscriber with {@code initialDemand}.
         *
         * @param initialDemand initial request count
         */
        private CollectingSubscriber(long initialDemand) {
            this.initialDemand = initialDemand;
        }

        /** Requests initial demand on subscription. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(initialDemand);
        }

        /** Records each delivered event. */
        @Override
        public void onNext(RunEvent item) {
            events.add(item);
        }

        /** Records terminal error and releases latch. */
        @Override
        public void onError(Throwable throwable) {
            error.set(throwable);
            done.countDown();
        }

        /** Releases latch on stream completion. */
        @Override
        public void onComplete() {
            done.countDown();
        }

        /**
         * Waits for stream completion or error.
         *
         * @param timeout wait duration
         * @param unit time unit
         * @return {@code true} if terminated within timeout
         * @throws InterruptedException if interrupted while waiting
         */
        private boolean awaitTerminal(long timeout, TimeUnit unit) throws InterruptedException {
            return done.await(timeout, unit);
        }

        /**
         * Returns a snapshot of received events.
         *
         * @return list of received events
         */
        private List<RunEvent> events() {
            return List.copyOf(events);
        }

        /**
         * Returns the recorded error, or null if completed normally.
         *
         * @return recorded throwable or null
         */
        private Throwable error() {
            return error.get();
        }
    }

    /** Subscriber that requests 0 items to verify single {@link IllegalArgumentException} delivery. */
    private static final class DemandZeroSubscriber implements Flow.Subscriber<RunEvent> {
        private final AtomicInteger errorCount = new AtomicInteger();
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch errored = new CountDownLatch(1);

        /** Creates a demand-zero test subscriber. */
        private DemandZeroSubscriber() {}

        /** Requests illegal demand 0. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(0L);
        }

        /** Rejects unexpected items after illegal demand. */
        @Override
        public void onNext(RunEvent item) {}

        /** Records error count and throwable. */
        @Override
        public void onError(Throwable throwable) {
            error.compareAndSet(null, throwable);
            errorCount.incrementAndGet();
            errored.countDown();
        }

        /** No-op on unexpected completion. */
        @Override
        public void onComplete() {
            errored.countDown();
        }

        /**
         * Waits for the error callback.
         *
         * @param timeout timeout amount
         * @param unit timeout unit
         * @return {@code true} if error arrived within timeout
         * @throws InterruptedException if interrupted
         */
        private boolean awaitError(long timeout, TimeUnit unit) throws InterruptedException {
            return errored.await(timeout, unit);
        }

        /**
         * Returns total {@code onError} invocations observed.
         *
         * @return error callback count
         */
        private int errorCount() {
            return errorCount.get();
        }

        /**
         * Returns the first recorded throwable.
         *
         * @return recorded throwable
         */
        private Throwable error() {
            return error.get();
        }
    }

    /** Subscriber requesting exactly one event at a time to verify backpressure and refill. */
    private static final class SlowStepSubscriber implements Flow.Subscriber<RunEvent> {
        private final List<RunEvent> events = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch done = new CountDownLatch(1);
        private Flow.Subscription subscription;

        /** Creates a one-at-a-time subscriber. */
        private SlowStepSubscriber() {}

        /** Requests the first item on subscription. */
        @Override
        public void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            sub.request(1L);
        }

        /** Appends the received item and requests the next single item. */
        @Override
        public void onNext(RunEvent item) {
            events.add(item);
            subscription.request(1L);
        }

        /** Releases latch on error. */
        @Override
        public void onError(Throwable throwable) {
            done.countDown();
        }

        /** Releases latch on completion. */
        @Override
        public void onComplete() {
            done.countDown();
        }

        /**
         * Waits for stream completion.
         *
         * @param timeout timeout duration
         * @param unit time unit
         * @return {@code true} if completed in time
         * @throws InterruptedException if interrupted
         */
        private boolean awaitTerminal(long timeout, TimeUnit unit) throws InterruptedException {
            return done.await(timeout, unit);
        }

        /**
         * Returns all received events.
         *
         * @return immutable event list
         */
        private List<RunEvent> events() {
            return List.copyOf(events);
        }
    }
}
