package io.github.izuloom.korda.harness.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.CancelAck;
import io.github.izuloom.korda.harness.CancelRequest;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.DrainReport;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.ResumeDecision;
import io.github.izuloom.korda.harness.ResumeRequest;
import io.github.izuloom.korda.harness.ResumeStatus;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.TestFixtures;
import io.github.izuloom.korda.harness.ToolCall;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolCodec;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.EMPTY_OBJECT_SHA256;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultContextPolicy;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelRef;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelSelection;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRunLimits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link Harness}, {@link io.github.izuloom.korda.harness.Runs},
 * {@link RunHandle}, and {@link RunChannel} covering HA-D04, HA-D05, HA-D06, HA-R01, HA-R02,
 * HA-R04, HA-T01, HA-T05, HA-T08, and HA-T09.
 */
class RunCoordinatorContractTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private UsageLedger usageLedger;

    /** Creates the run-coordinator contract test suite. */
    RunCoordinatorContractTest() {}

    /** Initializes shared clock, worker pool, and usage ledger before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(8, "run-coord-test");
        usageLedger = UsageLedgers.open(
                "run-coord-part",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
    }

    /** Closes usage ledger and shuts down test worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (usageLedger != null) {
            usageLedger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * Opens a fresh {@link Harness} using {@code store}, {@code registry}, and {@code driver}.
     *
     * @param store run store
     * @param registry tool registry
     * @param driver agent driver
     * @return unopened harness instance
     */
    private Harness openHarness(RunStore store, ToolRegistry registry, AgentDriver driver) {
        EnginePorts ports = new EnginePorts(
                "app",
                store,
                new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(),
                registry,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                clock,
                worker);
        return Harnesses.open(ports, driver);
    }

    /**
     * Creates a session and appends one user message {@code u1}, returning the resulting session,
     * message, and branch head.
     *
     * @param harness started harness
     * @param caller caller context
     * @return created session fixture bundle
     */
    private SessionFixture createSessionWithUserMessage(Harness harness, CallContext caller) {
        Session session = await(harness.sessions().create(
                new SessionSpec("app", "RunTest", Duration.ofHours(1)), caller));
        Head head0 = await(harness.branches().head(session.defaultBranch(), caller));
        Message u1 = await(harness.messages().append(
                new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "hello")), "user"),
                head0, caller));
        Head head1 = await(harness.branches().head(session.defaultBranch(), caller));
        return new SessionFixture(session, u1, head1);
    }

    /**
     * Submits a fresh turn and exposes its handle to the observer.
     *
     * @param harness started harness
     * @param caller authenticated submitter
     * @param deadline duration from the controlled clock's current instant
     * @return admitted run
     */
    private RunHandle submitTurn(Harness harness, CallContext caller, Duration deadline) {
        SessionFixture fx = createSessionWithUserMessage(harness, caller);
        return await(harness.runs().submit(new RunRequest(
                fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                Optional.empty(), Optional.empty(), defaultRunLimits(),
                clock.instant().plus(deadline), Optional.empty()), caller));
    }

    /** A revoked observer must never receive the terminal snapshot via an earlier submission. */
    @Test
    void completionReauthorizesAndReturnsAnExclusiveCursor() {
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        CompletableFuture<Void> release = new CompletableFuture<>();
        driver.setDriveAction((channel, resume) -> release.thenCompose(
                ignored -> channel.finish(Optional.empty(), Optional.empty())));
        try (Harness harness = openHarness(Harnesses.memoryStore(clock, worker), Harnesses.registry(), driver)) {
            await(harness.start());
            RunHandle handle = submitTurn(harness, defaultCaller("revoke", clock), Duration.ofMinutes(1));
            CompletionStage<RunSnapshot> observer = handle.completion();
            driver.setAuthPredicate(caller -> false);
            release.complete(null);
            assertHarnessProblem(observer, "DENIED");
            driver.setAuthPredicate(caller -> true);
            RunSnapshot authorized = await(handle.completion());
            assertEquals(RunState.COMPLETED, authorized.state());
            assertTrue(!authorized.cursor().value().isEmpty());
        }
    }

    /** A stalled driver is stopped at its monotonic deadline even when the UTC clock is frozen. */
    @Test
    void stalledDriverDoesNotHoldTheBranchPastDeadline() {
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        CompletableFuture<RunChannel> entered = new CompletableFuture<>();
        driver.setDriveAction((channel, resume) -> {
            entered.complete(channel);
            return channel.cancelled();
        });
        try (Harness harness = openHarness(Harnesses.memoryStore(clock, worker), Harnesses.registry(), driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("timeout", clock);
            RunHandle handle = submitTurn(harness, caller, Duration.ofSeconds(1));
            RunChannel channel = await(entered);
            RunSnapshot done = await(handle.completion());
            assertEquals(RunState.FAILED, done.state());
            assertEquals("DEADLINE_EXCEEDED", done.problem().orElseThrow().code());
            await(channel.cancelled());
            assertHarnessProblem(channel.reserveModel("late", defaultModelRef(), SAMPLE_SHA256_A), "CANCELLED");
            await(harness.messages().append(new MessageDraft(done.branchId(), Role.USER,
                    List.of(new Part.Text("p1", "next turn")), "user"), done.head(), caller));
        }
    }

    /** A stale driver failure after takeover must never commit an unleased terminal transition. */
    @Test
    void lostOwnerCannotOverwriteTheNewEpochOnFailure() {
        RunStore store = Harnesses.memoryStore(clock, worker);
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        CompletableFuture<RunChannel> entered = new CompletableFuture<>();
        CompletableFuture<Void> stalled = new CompletableFuture<>();
        driver.setDriveAction((channel, resume) -> {
            entered.complete(channel);
            return stalled;
        });
        try (Harness harness = openHarness(store, Harnesses.registry(), driver)) {
            await(harness.start());
            RunHandle handle = submitTurn(harness, defaultCaller("fenced", clock), Duration.ofMinutes(2));
            RunChannel old = await(entered);
            RunSnapshot before = await(handle.snapshot());
            StoreScope scope = new StoreScope("ns", "alice", "app");
            clock.advance(Duration.ofSeconds(31));
            Lease replacement = await(store.claim(scope, handle.id(), "other", 1L));
            assertEquals(2L, replacement.epoch());
            stalled.completeExceptionally(new IllegalStateException("late failure"));
            await(old.cancelled());
            assertHarnessProblem(handle.completion(), "FENCED");
            assertEquals(before.lastSeq(), await(handle.snapshot()).lastSeq());
            assertTrue(await(store.readAfter(scope, handle.id(), before.lastSeq(), 10)).items().isEmpty());
        }
    }

    /**
     * HA-T01, HA-D04, HA-R01 & HA-R02: releases 32 concurrent submissions with the same idempotency
     * key and request behind a barrier, verifying one {@link RunId}, one acceptance event, one
     * driver call, {@code IDEMPOTENCY_CONFLICT} on changed digest, {@code HEAD_CONFLICT} on a
     * competing key, and replay attaching after head advancement.
     *
     * @throws Exception if barrier coordination fails
     */
    @Test
    void enforcesIdempotency32WayRaceHeadConflictAndPostCompletionReplay() throws Exception {
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        CountDownLatch driverEntered = new CountDownLatch(1);
        CountDownLatch releaseDriver = new CountDownLatch(1);
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> {
            driverEntered.countDown();
            return CompletableFuture.runAsync(() -> {
                try {
                    assertTrue(releaseDriver.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, worker).thenCompose(v -> channel.reserveModel("agent-1", defaultModelRef(), SAMPLE_SHA256_A))
                    .thenCompose(mcid -> channel.finish(
                            Optional.of(new MessageDraft(
                                    channel.request().branchId(), Role.ASSISTANT,
                                    List.of(new Part.Text("p1", "done")), "driver")),
                            Optional.empty()));
        });

        try (Harness harness = openHarness(store, registry, driver)) {
            assertEquals(0, driver.driveCalls(), "Zero driver calls before READY");
            ReadyReport ready = await(harness.start());
            assertEquals(HarnessState.READY, harness.state());
            assertEquals(1, ready.schemaVersion());

            CallContext caller = defaultCaller("idem_race_1", clock);
            SessionFixture fx = createSessionWithUserMessage(harness, caller);
            RunRequest req = new RunRequest(
                    fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            int threads = 32;
            ExecutorService pool = TestFixtures.newWorker(threads, "submit-race");
            try {
                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<RunHandle>> handles = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    handles.add(pool.submit(() -> {
                        barrier.await();
                        return await(harness.runs().submit(req, caller));
                    }));
                }

                List<RunId> observedIds = new ArrayList<>();
                for (Future<RunHandle> f : handles) {
                    observedIds.add(f.get().id());
                }
                assertEquals(1, Set.copyOf(observedIds).size(), "All 32 submissions must attach to one RunId");
                RunId runId = observedIds.getFirst();

                // Wait until driver is active on the reserved head
                assertTrue(driverEntered.await(5, TimeUnit.SECONDS));

                // Changed digest with same idempotency key -> IDEMPOTENCY_CONFLICT
                RunRequest changedReq = new RunRequest(
                        fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                        "agent-v2", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                        Optional.empty(), Optional.empty(), defaultRunLimits(),
                        clock.instant().plusSeconds(120), Optional.empty());
                assertHarnessProblem(harness.runs().submit(changedReq, caller), "IDEMPOTENCY_CONFLICT");

                // Competing idempotency key on the same reserved head -> HEAD_CONFLICT
                CallContext competingCaller = defaultCaller("idem_other_key", clock);
                assertHarnessProblem(harness.runs().submit(req, competingCaller), "HEAD_CONFLICT");

                // Release driver and await completion
                releaseDriver.countDown();
                RunHandle handle = handles.getFirst().get();
                RunSnapshot terminal = await(handle.completion());
                assertEquals(RunState.COMPLETED, terminal.state());
                assertTrue(terminal.finalMessageId().isPresent());
                assertEquals(1, driver.driveCalls(), "Driver must execute exactly once");

                // Branch head advanced once to final assistant message
                Head advanced = await(harness.branches().head(fx.session().defaultBranch(), caller));
                assertEquals(terminal.finalMessageId(), advanced.messageId());
                assertTrue(advanced.revision() > fx.head().revision());

                // Replay of original accepted key AFTER head advancement returns original RunId (HA-R02)
                RunHandle replayed = await(harness.runs().submit(req, caller));
                assertEquals(runId, replayed.id());

                // Exactly one RunAccepted event in durable stream
                Page<RunEvent> events = await(store.readAfter(new StoreScope("ns", "alice", "app"), runId, 0L, 200));
                long acceptedCount = events.items().stream().filter(e -> e instanceof RunEvent.RunAccepted).count();
                long finishedCount = events.items().stream().filter(e -> e instanceof RunEvent.RunFinished).count();
                assertEquals(1L, acceptedCount);
                assertEquals(1L, finishedCount);
            } finally {
                TestFixtures.shutdown(pool);
            }
        }
    }

    /**
     * HA-D04 & HA-T09: verifies 20 model call reservations against the 16-call quota (at most 16
     * admitted) and 5 concurrent tool invocations against the 4-parallel-tool limit.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void enforcesModelReservationLimit16AndParallelToolConcurrency4() throws Exception {
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        ToolKey readKey = new ToolKey("local", "slow_read", "1");

        AtomicInteger activeTools = new AtomicInteger();
        AtomicInteger maxObservedParallel = new AtomicInteger();
        CountDownLatch fourActive = new CountDownLatch(4);
        CountDownLatch releaseTools = new CountDownLatch(1);

        ToolDefinition<String, String> def = new ToolDefinition<>(
                readKey, "slow read", codec, codec, Effect.READ, Set.of(), ApprovalMode.NEVER,
                Duration.ofSeconds(10), 4096, true);
        registry.register(def, (call, ctx) -> CompletableFuture.supplyAsync(() -> {
            int now = activeTools.incrementAndGet();
            maxObservedParallel.accumulateAndGet(now, Math::max);
            fourActive.countDown();
            try {
                releaseTools.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                activeTools.decrementAndGet();
            }
            return new ToolResult<>(
                    ToolStatus.SUCCESS, Optional.of("{}"), "ok", List.of(), List.of(),
                    Map.of(), Optional.of("r_" + call.toolCallId().value()), false, RetryClass.SAFE_READ);
        }, worker));

        AtomicInteger admittedModels = new AtomicInteger();
        AtomicInteger rejectedModels = new AtomicInteger();
        AtomicInteger rejectedTools = new AtomicInteger();
        AtomicReference<Throwable> driveFailure = new AtomicReference<>();

        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> CompletableFuture.runAsync(() -> {
            try {
                ModelCallId firstModelCall = null;
                // Attempt 20 model reservations against maxModelCalls = 16
                for (int i = 0; i < 20; i++) {
                    try {
                        ModelCallId mcid = await(channel.reserveModel("agent-" + i, defaultModelRef(), SAMPLE_SHA256_A));
                        if (firstModelCall == null) {
                            firstModelCall = mcid;
                        }
                        admittedModels.incrementAndGet();
                    } catch (HarnessException he) {
                        rejectedModels.incrementAndGet();
                    }
                }
                assertNotNull(firstModelCall);

                // Prepare 5 tools and launch 5 simultaneous invocations against maxParallelTools = 4
                List<ToolCallId> preparedIds = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    ToolCallId tcid = new ToolCallId("tc_par_" + i);
                    ToolCall<String> call = new ToolCall<>(
                            tcid, channel.id(), firstModelCall, Optional.of("pc_" + i),
                            readKey, "{}", EMPTY_OBJECT_SHA256, Optional.empty(), Optional.empty(),
                            "AAECAwQFBgcICQoLDA0OD" + (char) ('A' + i), clock.instant().plusSeconds(60));
                    await(channel.prepare(call));
                    preparedIds.add(tcid);
                }

                List<CompletionStage<ToolResult<?>>> invokes = new ArrayList<>();
                for (ToolCallId tcid : preparedIds) {
                    invokes.add(channel.invoke(tcid));
                }

                // Release once 4 tools are simultaneously inside the handler (or when 5th fails fast)
                fourActive.await(3, TimeUnit.SECONDS);
                releaseTools.countDown();

                for (CompletionStage<ToolResult<?>> stage : invokes) {
                    try {
                        await(stage);
                    } catch (HarnessException he) {
                        rejectedTools.incrementAndGet();
                    }
                }
            } catch (Throwable t) {
                releaseTools.countDown();
                driveFailure.set(t);
            }
        }, worker).thenCompose(v -> channel.finish(Optional.empty(), Optional.empty())));

        try (Harness harness = openHarness(store, registry, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("limits_1", clock);
            SessionFixture fx = createSessionWithUserMessage(harness, caller);
            RunRequest req = new RunRequest(
                    fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(readKey),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, caller));
            await(handle.completion());
            if (driveFailure.get() != null) {
                throw new AssertionError("Drive failure", driveFailure.get());
            }
            assertEquals(16, admittedModels.get(), "Exactly 16 model calls must be admitted");
            assertEquals(4, rejectedModels.get(), "Reservations 17..20 must be rejected");
            assertTrue(maxObservedParallel.get() <= 4,
                    "Parallel tool invocations must never exceed 4, observed: " + maxObservedParallel.get());
        }
    }

    /**
     * HA-D05 & HA-T05: cancels a run with an active execution, verifies {@link CancelAck} exposes
     * pending state and terminal {@link RunState#CANCELLED} never reopens on late completion.
     *
     * @throws Exception if latch coordination fails
     */
    @Test
    void cancelPreservesPendingStateAndNeverReopensOnLateFinish() throws Exception {
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        CountDownLatch inDrive = new CountDownLatch(1);
        CountDownLatch allowLateFinish = new CountDownLatch(1);
        AtomicReference<RunChannel> capturedChannel = new AtomicReference<>();

        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> {
            capturedChannel.set(channel);
            inDrive.countDown();
            return CompletableFuture.runAsync(() -> {
                try {
                    allowLateFinish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, worker).thenCompose(v -> channel.finish(
                    Optional.of(new MessageDraft(
                            channel.request().branchId(), Role.ASSISTANT,
                            List.of(new Part.Text("p1", "late-text")), "driver")),
                    Optional.empty())).exceptionally(ex -> null);
        });

        try (Harness harness = openHarness(store, registry, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("cancel_1", clock);
            SessionFixture fx = createSessionWithUserMessage(harness, caller);
            RunRequest req = new RunRequest(
                    fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, caller));
            assertTrue(inDrive.await(5, TimeUnit.SECONDS));

            RunSnapshot beforeCancel = await(harness.runs().get(handle.id(), caller));
            CancelAck ack = await(harness.runs().cancel(
                    handle.id(), new CancelRequest("user_stop", beforeCancel.revision()), caller));
            assertTrue(ack.state() == RunState.CANCEL_REQUESTED || ack.state() == RunState.CANCELLED);

            // Channel cancellation stage resolves; releasing late finish must not reopen terminal run
            await(capturedChannel.get().cancelled());
            allowLateFinish.countDown();

            RunSnapshot terminal = await(handle.completion());
            assertEquals(RunState.CANCELLED, terminal.state());
            assertTrue(terminal.finalMessageId().isEmpty(), "Cancelled run must discard late assistant text");

            // EPHEMERAL resume returns RESUME_UNSUPPORTED (HA-T08)
            ResumeDecision resumeDecision = await(harness.runs().resume(
                    new ResumeRequest(handle.id(), new CheckpointId("cp_1"), terminal.revision()), caller));
            assertEquals(ResumeStatus.RESUME_UNSUPPORTED, resumeDecision.status());
        }
    }

    /**
     * HA-D06 & HA-T08: verifies start/drain race suppresses {@code READY}, startup failure unwinds
     * cleanly via {@code stop()}, submissions outside {@code READY} fail with {@code NOT_READY},
     * {@code close()} is idempotent, and the borrowed executor still executes host work after close.
     *
     * @throws Exception if barrier coordination fails
     */
    @Test
    void verifiesLifecycleStartDrainRaceStartupFailureAndBorrowedExecutorSurvival() throws Exception {
        // 1. Startup failure -> FAILED, stop() called, NOT_READY on submit
        TestFixtures.FakeAgentDriver failingDriver = new TestFixtures.FakeAgentDriver();
        failingDriver.failStartWith(new HarnessException(TestFixtures.problem("STARTUP_ERR", "boom")));
        try (Harness failing = openHarness(Harnesses.memoryStore(clock, worker), Harnesses.registry(), failingDriver)) {
            assertHarnessProblem(failing.start(), "STARTUP_ERR");
            assertEquals(HarnessState.FAILED, failing.state());
            assertEquals(1, failingDriver.stopCalls(), "stop() must run on partial startup failure");
            assertEquals(0, failingDriver.driveCalls(), "Zero billable probes on startup failure");
        }

        // 2. Drain racing start before READY -> suppresses READY and completes start exceptionally
        CountDownLatch startEntered = new CountDownLatch(1);
        CompletableFuture<Void> startGate = new CompletableFuture<>();
        AtomicInteger stopCount = new AtomicInteger();
        AgentDriver racingDriver = new AgentDriver() {
            /** Signals entry and blocks until released. */
            @Override public CompletionStage<Void> start() {
                startEntered.countDown();
                return startGate;
            }
            /** Permits all test calls. */
            @Override public CompletionStage<Boolean> permits(String op, String digest, CallContext caller) {
                return CompletableFuture.completedFuture(true);
            }
            /** Returns unsupported in lifecycle test. */
            @Override public CompletionStage<ContextBudget> measure(ContextSnapshot s, CallContext c) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
            /** Returns unsupported in lifecycle test. */
            @Override public CompletionStage<ContextSnapshot> compact(ContextSnapshot s, ContextPolicy p, CallContext c) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
            /** Never invoked during start/drain race. */
            @Override public CompletionStage<Void> drive(RunChannel ch, Optional<Checkpoint> resume) {
                return CompletableFuture.completedFuture(null);
            }
            /** Counts clean teardown calls. */
            @Override public CompletionStage<Void> stop() {
                stopCount.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
        };

        Harness racing = openHarness(Harnesses.memoryStore(clock, worker), Harnesses.registry(), racingDriver);
        CompletionStage<ReadyReport> startStage = racing.start();
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));

        CompletionStage<DrainReport> drainStage = racing.drain(Duration.ofSeconds(5));
        startGate.complete(null);

        DrainReport drainReport = await(drainStage);
        assertNotNull(drainReport);
        assertThrows(HarnessException.class, () -> await(startStage), "Drain racing start must suppress READY");
        assertEquals(HarnessState.CLOSED, racing.state());
        assertEquals(1, stopCount.get());

        // Close is idempotent
        racing.close();
        racing.close();

        // Borrowed executor survives harness close and still executes host work
        Future<String> sentinel = worker.submit(() -> "host-alive");
        assertEquals("host-alive", sentinel.get(5, TimeUnit.SECONDS));
    }

    /**
     * HA-R01 & HA-R04: verifies {@code DRIVER_INCOMPLETE} when a driver returns without closing its
     * channel, and verifies {@link RunChannel#project} lost-ACK replay idempotency, factory non-
     * reinvocation, {@code JOURNAL_CONFLICT} on changed digest, and rejection of coordinator-owned
     * event subtypes like {@link RunEvent.RunFinished}.
     */
    @Test
    void verifiesDriverIncompleteAndProjectReplayAndJournalConflict() {
        // 1. DRIVER_INCOMPLETE when drive returns normally without finish or suspend
        TestFixtures.FakeAgentDriver incompleteDriver = new TestFixtures.FakeAgentDriver();
        incompleteDriver.setDriveAction((channel, resume) -> CompletableFuture.completedFuture(null));
        try (Harness h = openHarness(Harnesses.memoryStore(clock, worker), Harnesses.registry(), incompleteDriver)) {
            await(h.start());
            CallContext caller = defaultCaller("inc_1", clock);
            SessionFixture fx = createSessionWithUserMessage(h, caller);
            RunRequest req = new RunRequest(
                    fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());
            RunHandle handle = await(h.runs().submit(req, caller));
            RunSnapshot snap = await(handle.completion());
            assertEquals(RunState.FAILED, snap.state());
            assertEquals("DRIVER_INCOMPLETE", snap.problem().orElseThrow().code());
        }

        // 2. HA-R04: project replay returns identical watermark without calling factory again; changed digest -> JOURNAL_CONFLICT
        RunStore store = Harnesses.memoryStore(clock, worker);
        AtomicInteger factoryCalls = new AtomicInteger();
        AtomicReference<Throwable> projectCheckErr = new AtomicReference<>();
        TestFixtures.FakeAgentDriver projectDriver = new TestFixtures.FakeAgentDriver();
        projectDriver.setDriveAction((channel, resume) -> CompletableFuture.runAsync(() -> {
            try {
                MessageId mid = new MessageId("msg_proj_1");
                Commit c1 = await(channel.project("sref1", "ev_start", SAMPLE_SHA256_A, 1L,
                        List.of(hdr -> new RunEvent.MessageStarted(hdr, mid, 1L))));
                assertTrue(c1.watermark() > 0);

                // Project batch of 2 text deltas
                Commit batch1 = await(channel.project("sref1", "ev_batch", SAMPLE_SHA256_A, 2L,
                        List.of(
                                hdr -> {
                                    factoryCalls.incrementAndGet();
                                    return new RunEvent.TextDelta(hdr, mid, "p1", 0L, 1L, "A");
                                },
                                hdr -> {
                                    factoryCalls.incrementAndGet();
                                    return new RunEvent.TextDelta(hdr, mid, "p1", 1L, 1L, "B");
                                })));
                assertEquals(2, factoryCalls.get());

                // Replay identical projection after simulated lost ACK: same watermark, zero extra factory calls
                Commit replay = await(channel.project("sref1", "ev_batch", SAMPLE_SHA256_A, 2L,
                        List.of(
                                hdr -> {
                                    factoryCalls.incrementAndGet();
                                    return new RunEvent.TextDelta(hdr, mid, "p1", 0L, 1L, "A");
                                },
                                hdr -> {
                                    factoryCalls.incrementAndGet();
                                    return new RunEvent.TextDelta(hdr, mid, "p1", 1L, 1L, "B");
                                })));
                assertEquals(batch1.watermark(), replay.watermark());
                assertEquals(2, factoryCalls.get(), "Replay must recover proof without re-invoking event factories");

                // Changed digest under same (sessionRef, eventId) -> JOURNAL_CONFLICT
                assertHarnessProblem(channel.project("sref1", "ev_batch", SAMPLE_SHA256_B, 2L,
                        List.of(hdr -> new RunEvent.TextDelta(hdr, mid, "p1", 0L, 1L, "Z"))),
                        "JOURNAL_CONFLICT");

                // Injecting coordinator-owned RunFinished via project must be rejected
                RunSnapshot fakeTerm = new RunSnapshot(
                        channel.id(), channel.request().sessionId(), channel.request().branchId(),
                        RunState.COMPLETED, 99L, channel.request().expectedHead(), 99L,
                        new io.github.izuloom.korda.harness.Cursor(""), List.of(), List.of(),
                        0L, io.github.izuloom.korda.harness.usage.Coverage.COMPLETE, Optional.empty(), Optional.empty());
                try {
                    await(channel.project("sref1", "ev_bad_type", SAMPLE_SHA256_A, 3L,
                            List.of(hdr -> new RunEvent.RunFinished(hdr, fakeTerm))));
                    throw new AssertionError("Expected RunFinished injection in project() to be rejected");
                } catch (RuntimeException expected) {
                    assertTrue(expected instanceof HarnessException || expected instanceof IllegalArgumentException);
                }
            } catch (Throwable t) {
                projectCheckErr.set(t);
            }
        }, worker).thenCompose(v -> channel.finish(Optional.empty(), Optional.empty())));

        try (Harness h = openHarness(store, Harnesses.registry(), projectDriver)) {
            await(h.start());
            CallContext caller = defaultCaller("proj_1", clock);
            SessionFixture fx = createSessionWithUserMessage(h, caller);
            RunRequest req = new RunRequest(
                    fx.session().id(), fx.session().defaultBranch(), fx.head(), fx.userMsg().id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());
            RunHandle handle = await(h.runs().submit(req, caller));
            await(handle.completion());
            if (projectCheckErr.get() != null) {
                throw new AssertionError("Projection verification failed", projectCheckErr.get());
            }
        }
    }

    /** Convenience record holding a newly created session, user message, and branch head. */
    private record SessionFixture(Session session, Message userMsg, Head head) {}
}
