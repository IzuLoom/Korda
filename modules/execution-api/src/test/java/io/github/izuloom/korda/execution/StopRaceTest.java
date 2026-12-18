package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.Errors;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Concurrency and stop-race tests covering 100 pre-launch barrier cancellation races (XA-C),
 * natural exit 7 before cancellation, launch refusal without synthetic exit, stop escalation,
 * unproved ack vs CANCELLED, and SUCCEEDED with CLEANUP_PENDING (XA-D).
 */
class StopRaceTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies 100 cancellation races at the pre-launch barrier produce zero duplicate starts (XA-C). */
    @Test
    void hundredPreLaunchCancellationRacesProduceZeroDuplicateStarts(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 128, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);

        AtomicInteger[] startsPerJob = new AtomicInteger[100];
        for (int i = 0; i < 100; i++) {
            startsPerJob[i] = new AtomicInteger();
        }
        backend.onStart((spec, intentId) -> {
            int idx = Integer.parseInt(intentId.substring(5));
            startsPerJob[idx].incrementAndGet();
            return CompletableFuture.completedFuture(TestFixtures.instantSuccessRunning(intentId, clock.instant(), Cleanup.CLEAN));
        });

        try (ExecutionRuntime runtime = ExecutionRuntime.open(
                backend, new HostServices(journal, journal, ws, art, journal, journal, clock, clock, io, timers, 128, 4))) {
            for (int i = 0; i < 100; i++) {
                ExecutionId id = new ExecutionId("race-" + i);
                CallContext ctx = TestFixtures.fullContext("alice", T0, "k-race-" + i);
                ExecutionSpec spec = TestFixtures.simpleSpec(
                        id, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                        InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
                ApprovedPlan ap = journal.approve(runtime.plan(spec, ctx).toCompletableFuture().join().planId(), ctx)
                        .toCompletableFuture().join();
                ExecutionHandle handle = runtime.submit(ap, ctx).toCompletableFuture().join();
                runtime.cancel(id, new CancelRequest("RACE_STOP", Duration.ZERO), ctx).toCompletableFuture().join();
                ExecutionReceipt receipt = handle.completion().toCompletableFuture().join();
                assertTrue(receipt.outcome() == Outcome.CANCELLED || receipt.outcome() == Outcome.SUCCEEDED);
                assertTrue(startsPerJob[i].get() <= 1, "Duplicate start observed for " + id.value());
            }
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-D natural exit 7 before cancel, launch refusal, grace escalation, and SUCCEEDED+CLEANUP_PENDING. */
    @Test
    void naturalExitLaunchRefusalStopEscalationAndPendingCleanupMatchXaD(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 16, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);

        try (ExecutionRuntime runtime = ExecutionRuntime.open(
                backend, new HostServices(journal, journal, ws, art, journal, journal, clock, clock, io, timers, 16, 2))) {

            // 1. Natural exit 7 before cancellation => FAILED with exit 7, late cancel => ALREADY_FINISHED.
            backend.onStart((spec, intentId) -> CompletableFuture.completedFuture(
                    fixedExitRunning(intentId, T0, new ExitFact(OptionalInt.of(7), OptionalInt.empty(), false, false, T0.plusMillis(10)), Cleanup.CLEAN)));
            CallContext c1 = TestFixtures.fullContext("alice", T0, "k-exit7");
            ExecutionSpec s1 = TestFixtures.simpleSpec(
                    new ExecutionId("exit7"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a1 = journal.approve(runtime.plan(s1, c1).toCompletableFuture().join().planId(), c1).toCompletableFuture().join();
            ExecutionReceipt r1 = runtime.submit(a1, c1).toCompletableFuture().join().completion().toCompletableFuture().join();
            assertEquals(Outcome.FAILED, r1.outcome());
            assertEquals(OptionalInt.of(7), r1.exitCode());
            CancelAck late = runtime.cancel(new ExecutionId("exit7"), new CancelRequest("TOO_LATE", Duration.ZERO), c1)
                    .toCompletableFuture().join();
            assertEquals(Cancellation.ALREADY_FINISHED, late.status());

            // 2. Launch refusal => FAILED without synthetic exit code.
            backend.onStart((spec, intentId) -> CompletableFuture.failedFuture(Errors.of("START_FAILED", "tr-start")));
            CallContext c2 = TestFixtures.fullContext("alice", T0, "k-refuse");
            ExecutionSpec s2 = TestFixtures.simpleSpec(
                    new ExecutionId("refuse"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a2 = journal.approve(runtime.plan(s2, c2).toCompletableFuture().join().planId(), c2).toCompletableFuture().join();
            ExecutionReceipt r2 = runtime.submit(a2, c2).toCompletableFuture().join().completion().toCompletableFuture().join();
            assertEquals(Outcome.FAILED, r2.outcome());
            assertTrue(r2.startedAt().isEmpty());
            assertTrue(r2.exitCode().isEmpty());
            assertEquals("START_FAILED", r2.problem().orElseThrow().code());

            // 3. Ignore cooperative EOF, require 1 stop request; ack alone cannot publish CANCELLED until exit proves stop.
            CompletableFuture<ExitFact> stopExit = new CompletableFuture<>();
            CountDownLatch startedLatch = new CountDownLatch(1);
            AtomicInteger stopCalls = new AtomicInteger();
            backend.onStart((spec, intentId) -> {
                startedLatch.countDown();
                return CompletableFuture.completedFuture(new Running() {
                    private final ProcessView pv = new ProcessView(
                            "p-stop", Optional.empty(), T0, OptionalLong.of(33L), true, OptionalInt.empty(), OptionalInt.empty());
                    /** Returns process view. */
                    @Override public ProcessView view() { return pv; }
                    /** Returns sink stdin. */
                    @Override public OutputStream stdin() { return OutputStream.nullOutputStream(); }
                    /** Returns empty stdout. */
                    @Override public InputStream stdout() { return InputStream.nullInputStream(); }
                    /** Returns empty stderr. */
                    @Override public InputStream stderr() { return InputStream.nullInputStream(); }
                    /** Returns externally completed exit future. */
                    @Override public CompletionStage<ExitFact> exit() { return stopExit; }
                    /** Records single forced stop escalation. */
                    @Override public CompletionStage<Void> stop(Duration grace) {
                        stopCalls.incrementAndGet();
                        return CompletableFuture.completedFuture(null);
                    }
                    /** Reports CLEAN cleanup. */
                    @Override public CompletionStage<Cleanup> finish() { return CompletableFuture.completedFuture(Cleanup.CLEAN); }
                });
            });
            CallContext c3 = TestFixtures.fullContext("alice", T0, "k-stop");
            ExecutionSpec s3 = TestFixtures.simpleSpec(
                    new ExecutionId("stopjob"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.STREAM, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a3 = journal.approve(runtime.plan(s3, c3).toCompletableFuture().join().planId(), c3).toCompletableFuture().join();
            ExecutionHandle h3 = runtime.submit(a3, c3).toCompletableFuture().join();
            assertTrue(startedLatch.await(5, TimeUnit.SECONDS));

            // Wait until RUNNING is committed before sending cancel.
            long dl = System.currentTimeMillis() + 5_000L;
            while (journal.load(new ExecutionId("stopjob")).phase() != Phase.RUNNING && System.currentTimeMillis() < dl) {
                Thread.sleep(10L);
            }
            CancelAck ack3 = runtime.cancel(new ExecutionId("stopjob"), new CancelRequest("USER_STOP", Duration.ofMillis(50)), c3)
                    .toCompletableFuture().join();
            assertEquals(Cancellation.RECEIVED, ack3.status());
            assertEquals(1, stopCalls.get());
            // Acknowledged request alone MUST NOT publish CANCELLED!
            assertEquals(Phase.STOPPING, journal.load(new ExecutionId("stopjob")).phase());
            assertTrue(journal.load(new ExecutionId("stopjob")).receipt().isEmpty());

            // Now exit proves termination -> CANCELLED!
            stopExit.complete(new ExitFact(OptionalInt.empty(), OptionalInt.of(9), false, true, T0.plusSeconds(1)));
            ExecutionReceipt r3 = h3.completion().toCompletableFuture().join();
            assertEquals(Outcome.CANCELLED, r3.outcome());
            assertEquals(OptionalInt.of(9), r3.signal());

            // 4. Exit 0 with unproved cleanup and no required products => SUCCEEDED + CLEANUP_PENDING + sealed slot!
            backend.onStart((spec, intentId) -> CompletableFuture.completedFuture(
                    fixedExitRunning(intentId, T0, new ExitFact(OptionalInt.of(0), OptionalInt.empty(), false, false, T0.plusMillis(10)), Cleanup.CLEANUP_PENDING)));
            CallContext c4 = TestFixtures.fullContext("alice", T0, "k-cleanpend");
            ExecutionSpec s4 = TestFixtures.simpleSpec(
                    new ExecutionId("cleanpend"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a4 = journal.approve(runtime.plan(s4, c4).toCompletableFuture().join().planId(), c4).toCompletableFuture().join();
            ExecutionReceipt r4 = runtime.submit(a4, c4).toCompletableFuture().join().completion().toCompletableFuture().join();
            assertEquals(Outcome.SUCCEEDED, r4.outcome());
            assertEquals(Cleanup.CLEANUP_PENDING, r4.cleanup());
            Reconciliation rec4 = runtime.reconcile(new ExecutionId("cleanpend"), c4).toCompletableFuture().join();
            assertTrue(rec4.outstanding().contains("CLEANUP_PENDING"));
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Builds a {@link Running} stub finishing immediately with {@code fact} and {@code cleanup}. */
    private static Running fixedExitRunning(String ref, Instant startedAt, ExitFact fact, Cleanup cleanup) {
        ProcessView pv = new ProcessView(
                "p-" + ref, Optional.empty(), startedAt, OptionalLong.of(12L), true, OptionalInt.empty(), OptionalInt.empty());
        return new Running() {
            /** Returns process view. */
            @Override public ProcessView view() { return pv; }
            /** Returns sink stdin. */
            @Override public OutputStream stdin() { return OutputStream.nullOutputStream(); }
            /** Returns empty stdout. */
            @Override public InputStream stdout() { return InputStream.nullInputStream(); }
            /** Returns empty stderr. */
            @Override public InputStream stderr() { return InputStream.nullInputStream(); }
            /** Returns fixed exit fact. */
            @Override public CompletionStage<ExitFact> exit() { return CompletableFuture.completedFuture(fact); }
            /** Completes stop immediately. */
            @Override public CompletionStage<Void> stop(Duration grace) { return CompletableFuture.completedFuture(null); }
            /** Returns configured cleanup. */
            @Override public CompletionStage<Cleanup> finish() { return CompletableFuture.completedFuture(cleanup); }
        };
    }
}
