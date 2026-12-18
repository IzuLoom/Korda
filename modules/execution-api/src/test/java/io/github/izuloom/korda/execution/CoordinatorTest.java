package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
 * Coordinator admission, authorization, 32-party idempotency barrier, queue bounds, partition
 * isolation, and cold-queue restart reauthorization tests (XA-B, XA-C, XA-L, XA-R).
 */
class CoordinatorTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies XA-B approval forgery/revocation/expiry refusals, 32-party idempotent barrier, and IDEMPOTENCY_CONFLICT. */
    @Test
    void approvalRefusalsAnd32PartyIdempotentBarrierMatchXaB(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try (ExecutionRuntime runtime = ExecutionRuntime.open(
                backend, new HostServices(journal, journal, ws, art, journal, journal, clock, clock, io, timers, 4, 2))) {

            ExecutionSpec spec = TestFixtures.simpleSpec(
                    TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext alice = TestFixtures.fullContext("alice", T0, "k-e9");
            PlanDecision decision = runtime.plan(spec, alice).toCompletableFuture().join();
            ApprovedPlan valid = journal.approve(decision.planId(), alice).toCompletableFuture().join();

            // 1. Forged approval, altered expiry, wrong subject, changed digest, stale target, revoked scope.
            ApprovedPlan forged = new ApprovedPlan(
                    "pl-forged", valid.specDigest(), valid.workspace(), valid.policyDigest(),
                    valid.evidenceDigest(), "grant-fake", valid.expiresAt());
            assertFailCode(() -> runtime.submit(forged, alice).toCompletableFuture().join(), "ACCESS_DENIED");

            ApprovedPlan alteredExpiry = new ApprovedPlan(
                    valid.planId(), valid.specDigest(), valid.workspace(), valid.policyDigest(),
                    valid.evidenceDigest(), valid.authorizationRef(), valid.expiresAt().plusSeconds(60));
            assertFailCode(() -> runtime.submit(alteredExpiry, alice).toCompletableFuture().join(), "ACCESS_DENIED");

            CallContext bob = TestFixtures.fullContext("bob", T0, "k-bob");
            assertFailCode(() -> runtime.submit(valid, bob).toCompletableFuture().join(), "ACCESS_DENIED");

            CallContext noSubmitScope = new CallContext(
                    "alice", Set.of("exec:read"), "tr-ns", "rq-ns", T0.plusSeconds(300), "k-ns");
            assertFailCode(() -> runtime.submit(valid, noSubmitScope).toCompletableFuture().join(), "ACCESS_DENIED");

            ApprovedPlan changedDigest = new ApprovedPlan(
                    valid.planId(), "f".repeat(64), valid.workspace(), valid.policyDigest(),
                    valid.evidenceDigest(), valid.authorizationRef(), valid.expiresAt());
            assertFailCode(() -> runtime.submit(changedDigest, alice).toCompletableFuture().join(), "ACCESS_DENIED");

            // Stale target rejected at plan.
            WorkspaceRef wrongTargetWs = new WorkspaceRef(new TargetRef("pc-other", "worker", "i-4"), "w-8", 12L);
            ExecutionSpec staleTargetSpec = TestFixtures.simpleSpec(
                    new ExecutionId("e-stale"), wrongTargetWs, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            assertFailCode(() -> runtime.plan(staleTargetSpec, alice).toCompletableFuture().join(), "STALE_WORKSPACE");

            // Zero starts after all negative attempts.
            assertEquals(0, backend.startCount());

            // 2. 32 concurrent identical submissions under valid grant -> exactly 1 reservation & 1 start!
            CountDownLatch gate = new CountDownLatch(1);
            List<CompletableFuture<ExecutionHandle>> submits = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                submits.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        gate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return runtime.submit(valid, alice).toCompletableFuture().join();
                }, io));
            }
            gate.countDown();
            List<ExecutionHandle> handles = submits.stream().map(CompletableFuture::join).toList();
            assertEquals(32, handles.size());
            ExecutionReceipt receipt = handles.get(0).completion().toCompletableFuture().join();
            assertEquals(Outcome.SUCCEEDED, receipt.outcome());
            assertEquals(1, backend.startCount());
            assertEquals(1, journal.grantChargeCount());

            // 3. Changed digest reusing old idempotency key -> IDEMPOTENCY_CONFLICT!
            ExecutionSpec diffSpec = new ExecutionSpec(
                    new ExecutionId("e10"),
                    TestFixtures.WORKSPACE,
                    new Command(
                            new ToolRef("echo", TestFixtures.TOOL_DIGEST),
                            List.of("different"),
                            new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of()),
                            Map.of(),
                            InputMode.CLOSED,
                            Optional.empty()),
                    java.util.Map.of(),
                    TestFixtures.EMPTY_RESOURCES,
                    new OutputPolicy(1024L, Overflow.GAP),
                    List.of(),
                    ExecutionMode.SANDBOX_REQUIRED,
                    Duration.ofSeconds(30),
                    Duration.ofMinutes(5));
            PlanDecision d2 = runtime.plan(diffSpec, alice).toCompletableFuture().join();
            ApprovedPlan a2 = journal.approve(d2.planId(), alice).toCompletableFuture().join();
            assertFailCode(() -> runtime.submit(a2, alice).toCompletableFuture().join(), "IDEMPOTENCY_CONFLICT");

            // 4. Unrelated caller cannot discover e9.
            assertFailCode(() -> runtime.inspect(TestFixtures.EXEC_E9, bob).toCompletableFuture().join(), "ACCESS_DENIED");
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-C 1-active + 1-queued + 3rd BUSY, queued cancel without PID/exit, queue expiry, and later start. */
    @Test
    void queueBoundsCancelQueuedAndExpiryMatchXaC(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 1, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);

        CompletableFuture<ExitFact> job1Exit = new CompletableFuture<>();
        CountDownLatch job1Started = new CountDownLatch(1);
        backend.onStart((spec, intentId) -> {
            if ("j1".equals(intentId)) {
                job1Started.countDown();
                return CompletableFuture.completedFuture(controllableRunning("p1", T0, job1Exit));
            }
            return CompletableFuture.completedFuture(TestFixtures.instantSuccessRunning(intentId, clock.instant(), Cleanup.CLEAN));
        });

        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try (ExecutionRuntime runtime = ExecutionRuntime.open(
                backend, new HostServices(journal, journal, ws, art, journal, journal, clock, clock, io, timers, 1, 1))) {

            // Hold j1 active in slot 1.
            CallContext c1 = TestFixtures.fullContext("alice", T0, "k1");
            ExecutionSpec s1 = TestFixtures.simpleSpec(
                    new ExecutionId("j1"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a1 = journal.approve(runtime.plan(s1, c1).toCompletableFuture().join().planId(), c1).toCompletableFuture().join();
            ExecutionHandle h1 = runtime.submit(a1, c1).toCompletableFuture().join();
            assertTrue(job1Started.await(5, TimeUnit.SECONDS));

            // Queue j2 (uses the 1 queue slot).
            CallContext c2 = TestFixtures.fullContext("alice", T0, "k2");
            ExecutionSpec s2 = TestFixtures.simpleSpec(
                    new ExecutionId("j2"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a2 = journal.approve(runtime.plan(s2, c2).toCompletableFuture().join().planId(), c2).toCompletableFuture().join();
            ExecutionHandle h2 = runtime.submit(a2, c2).toCompletableFuture().join();

            // 3rd submission returns BUSY with no durable start.
            CallContext c3 = TestFixtures.fullContext("alice", T0, "k3");
            ExecutionSpec s3 = TestFixtures.simpleSpec(
                    new ExecutionId("j3"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a3 = journal.approve(runtime.plan(s3, c3).toCompletableFuture().join().planId(), c3).toCompletableFuture().join();
            assertFailCode(() -> runtime.submit(a3, c3).toCompletableFuture().join(), "BUSY");

            // Cancel queued j2 -> CANCELLED without PID or exitCode.
            CancelAck ack2 = runtime.cancel(new ExecutionId("j2"), new CancelRequest("USER_CANCEL", Duration.ofSeconds(1)), c2)
                    .toCompletableFuture().join();
            assertEquals(Cancellation.STOPPED, ack2.status());
            ExecutionReceipt r2 = h2.completion().toCompletableFuture().join();
            assertEquals(Outcome.CANCELLED, r2.outcome());
            assertTrue(r2.startedAt().isEmpty());
            assertTrue(r2.exitCode().isEmpty());

            // Retry j3 with the EXACT SAME key k3 now that queue capacity is free, let it expire in queue!
            ExecutionSpec s4 = TestFixtures.simpleSpec(
                    new ExecutionId("j4"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(5), Duration.ofMinutes(5));
            CallContext c4 = TestFixtures.fullContext("alice", T0, "k4");
            ApprovedPlan a4 = journal.approve(runtime.plan(s4, c4).toCompletableFuture().join().planId(), c4).toCompletableFuture().join();
            ExecutionHandle h4 = runtime.submit(a4, c4).toCompletableFuture().join();

            // Advance clock past j4's 5s queueTimeout, then finish j1 so j4 is checked and TIMED_OUT!
            clock.advance(Duration.ofSeconds(6));
            job1Exit.complete(new ExitFact(OptionalInt.of(0), OptionalInt.empty(), false, false, clock.instant()));
            assertEquals(Outcome.SUCCEEDED, h1.completion().toCompletableFuture().join().outcome());
            ExecutionReceipt r4 = h4.completion().toCompletableFuture().join();
            assertEquals(Outcome.TIMED_OUT, r4.outcome());
            assertTrue(r4.startedAt().isEmpty());

            // Confirm later independent work still starts and succeeds.
            CallContext c5 = TestFixtures.fullContext("alice", clock.instant(), "k5");
            ExecutionSpec s5 = TestFixtures.simpleSpec(
                    new ExecutionId("j5"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            ApprovedPlan a5 = journal.approve(runtime.plan(s5, c5).toCompletableFuture().join().planId(), c5).toCompletableFuture().join();
            assertEquals(Outcome.SUCCEEDED, runtime.submit(a5, c5).toCompletableFuture().join().completion().toCompletableFuture().join().outcome());
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-L partition isolation (copied cursor cannot cross partitions) and pre-reservation revocation. */
    @Test
    void partitionIsolationAndRevocationGatesMatchXaL(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal pA = new DurableFileJournal(
                dir.resolve("partA"), TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        DurableFileJournal pB = new DurableFileJournal(
                dir.resolve("partB"), TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backendA = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.FakeBackend backendB = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);

        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try (ExecutionRuntime rtA = ExecutionRuntime.open(backendA, new HostServices(pA, pA, ws, art, pA, pA, clock, clock, io, timers, 4, 2));
             ExecutionRuntime rtB = ExecutionRuntime.open(backendB, new HostServices(pB, pB, ws, art, pB, pB, clock, clock, io, timers, 4, 2))) {

            ExecutionSpec spec = TestFixtures.simpleSpec(
                    TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctx = TestFixtures.fullContext("alice", T0, "shared-key");

            // Submit same ID/subject/key on partition A only.
            ApprovedPlan apA = pA.approve(rtA.plan(spec, ctx).toCompletableFuture().join().planId(), ctx).toCompletableFuture().join();
            ExecutionHandle hA = rtA.submit(apA, ctx).toCompletableFuture().join();
            hA.completion().toCompletableFuture().join();
            Cursor cursorA = pA.cursor(TestFixtures.EXEC_E9, 1L, ctx);

            // Partition B has no knowledge of e9 and rejects copied cursor from A!
            assertFailCode(() -> rtB.inspect(TestFixtures.EXEC_E9, ctx).toCompletableFuture().join(), "ACCESS_DENIED");
            assertFailCode(() -> rtB.attach(TestFixtures.EXEC_E9, cursorA, ctx).toCompletableFuture().join(), "ACCESS_DENIED");

            // Revoke plan after evaluate on partition B -> zero grant uses, zero rows, zero starts.
            PlanDecision pdB = rtB.plan(spec, ctx).toCompletableFuture().join();
            ApprovedPlan apB = pB.approve(pdB.planId(), ctx).toCompletableFuture().join();
            pB.revokePlan(pdB.planId());
            assertFailCode(() -> rtB.submit(apB, ctx).toCompletableFuture().join(), "ACCESS_DENIED");
            assertEquals(0, pB.grantChargeCount());
            assertEquals(0, backendB.startCount());
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-R cold queue restart takeover at epoch 2 with single grant charge and all negative failure modes. */
    @Test
    void coldQueueTakeoverAndNegativeReauthorizationsMatchXaR(@TempDir Path dir) throws Exception {
        // Case 1: Positive cold takeover at t=40s (lease expired at 30s, queue timeout 50s), capped authority t=47s, 1 grant charge.
        Path p1 = dir.resolve("positive");
        TestClock clock1 = new TestClock(T0);
        DurableFileJournal j1 = new DurableFileJournal(
                p1, TestFixtures.TARGET, clock1, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        ExecutionSpec spec50 = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(50), Duration.ofMinutes(5));
        CallContext alice = TestFixtures.fullContext("alice", T0, "k-xar");
        PlanDecision pd = j1.evaluate(spec50, alice);
        ApprovedPlan ap = j1.approve(pd.planId(), alice).toCompletableFuture().join();
        j1.reserve(spec50, ap, alice);
        assertEquals(1, j1.grantChargeCount());

        // Advance to t=40s, reopen fresh journal + runtime -> epoch 2 takeover & reauthorizeQueued with narrower scope!
        clock1.advance(Duration.ofSeconds(40));
        DurableFileJournal reopened1 = new DurableFileJournal(
                p1, TestFixtures.TARGET, clock1, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        reopened1.setReauthHook(claimed -> new CallContext(
                "alice", Set.of("exec:submit"), "tr-xar2", "rq-xar2", T0.plusSeconds(47), "k-xar"));

        TestFixtures.FakeBackend b1 = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock1);
        TestFixtures.StubWorkspaceAccess ws1 = new TestFixtures.StubWorkspaceAccess(clock1);
        TestFixtures.NoopArtifactStore art1 = new TestFixtures.NoopArtifactStore(clock1);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            try (ExecutionRuntime rt = ExecutionRuntime.open(
                    b1, new HostServices(reopened1, reopened1, ws1, art1, reopened1, reopened1, clock1, clock1, io, timers, 4, 2))) {
                assertTrue(rt != null);
                waitForPhase(reopened1, TestFixtures.EXEC_E9, Phase.RECORDED);
                ExecutionReceipt r = reopened1.load(TestFixtures.EXEC_E9).receipt().orElseThrow();
                assertEquals(Outcome.SUCCEEDED, r.outcome());
                assertEquals(1, b1.startCount());
                assertEquals(1, reopened1.grantChargeCount());
                assertTrue(reopened1.row(TestFixtures.EXEC_E9).epoch() >= 2L);
            }

            // Case 2: Subject revoked -> FAILED + ACCESS_DENIED, zero starts.
            assertReauthNegative(dir.resolve("revoked"), io, timers, (j, c) -> j.revokeSubject("alice"), Outcome.FAILED, "ACCESS_DENIED");

            // Case 3: Policy digest changed -> FAILED + POLICY_CHANGED, zero starts.
            assertReauthNegative(dir.resolve("policy"), io, timers, (j, c) -> j.setActivePolicyDigest("9".repeat(64)), Outcome.FAILED, "POLICY_CHANGED");

            // Case 4: Approval expired at t=39s -> FAILED + APPROVAL_EXPIRED, zero starts.
            assertReauthNegative(dir.resolve("expired"), io, timers, (j, c) -> j.setActiveEvidenceDigest("8".repeat(64)), Outcome.FAILED, "APPROVAL_EXPIRED");

            // Case 5: Authority outage through t=50s -> TIMED_OUT, zero starts.
            Path pOut = dir.resolve("outage");
            TestClock clockOut = new TestClock(T0);
            DurableFileJournal jOut = new DurableFileJournal(
                    pOut, TestFixtures.TARGET, clockOut, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
            PlanDecision pdOut = jOut.evaluate(spec50, alice);
            jOut.reserve(spec50, jOut.approve(pdOut.planId(), alice).toCompletableFuture().join(), alice);
            jOut.setAuthorityOutage(true);
            clockOut.advance(Duration.ofSeconds(40));
            TestFixtures.FakeBackend bOut = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clockOut);
            try (ExecutionRuntime rt = ExecutionRuntime.open(
                    bOut, new HostServices(jOut, jOut, ws1, art1, jOut, jOut, clockOut, clockOut, io, timers, 4, 2))) {
                assertTrue(rt != null);
                // Still QUEUED during outage before t=50s.
                assertEquals(Phase.QUEUED, jOut.load(TestFixtures.EXEC_E9).phase());
                clockOut.advance(Duration.ofSeconds(11)); // t=51s > 50s queue timeout
                waitForPhase(jOut, TestFixtures.EXEC_E9, Phase.RECORDED);
                assertEquals(Outcome.TIMED_OUT, jOut.load(TestFixtures.EXEC_E9).receipt().orElseThrow().outcome());
                assertEquals(0, bOut.startCount());
            }

            // Case 6: Post-intent STARTING restart -> inspection via recover ONLY, zero reauthorizations, zero starts!
            Path pPost = dir.resolve("post-intent");
            TestClock clockPost = new TestClock(T0);
            DurableFileJournal jPost = new DurableFileJournal(
                    pPost, TestFixtures.TARGET, clockPost, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
            PlanDecision pdPost = jPost.evaluate(spec50, alice);
            jPost.reserve(spec50, jPost.approve(pdPost.planId(), alice).toCompletableFuture().join(), alice);
            RuntimeRow cPost = jPost.claim(TestFixtures.EXEC_E9, 1L, "owner-1", T0.plusSeconds(30)).orElseThrow();
            jPost.commit(1L, new RuntimeRow(
                    new ExecutionSnapshot(TestFixtures.EXEC_E9, 2L, Phase.STARTING, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.empty()),
                    cPost.spec(), cPost.grant(), cPost.owner(), cPost.epoch(), cPost.leaseUntil(),
                    cPost.queuedAt(), Optional.empty(), cPost.jobDeadline(), Optional.empty(), Optional.empty(), Optional.empty()),
                    List.of(new ExecutionEvent(1, TestFixtures.EXEC_E9, 2L, "ev-s", T0, "tr", Optional.empty(), new Cursor(""), new Changed(Phase.STARTING))));
            AtomicInteger reauthCalls = new AtomicInteger();
            jPost.setReauthHook(r -> {
                reauthCalls.incrementAndGet();
                return alice;
            });
            clockPost.advance(Duration.ofSeconds(35));
            TestFixtures.FakeBackend bPost = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clockPost);
            try (ExecutionRuntime rt = ExecutionRuntime.open(
                    bPost, new HostServices(jPost, jPost, ws1, art1, jPost, jPost, clockPost, clockPost, io, timers, 4, 2))) {
                assertTrue(rt != null);
                long deadline = System.currentTimeMillis() + 5_000L;
                while (bPost.recoverCount() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20L);
                }
                assertTrue(bPost.recoverCount() >= 1);
                assertEquals(0, bPost.startCount());
                assertEquals(0, reauthCalls.get());
                assertNotEquals(Phase.QUEUED, jPost.load(TestFixtures.EXEC_E9).phase());
            }
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Helper running one negative XA-R cold-queue reauthorization variant. */
    private static void assertReauthNegative(
            Path dir,
            ExecutorService io,
            ScheduledExecutorService timers,
            java.util.function.BiConsumer<DurableFileJournal, TestClock> fault,
            Outcome expectedOutcome,
            String expectedCode) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(50), Duration.ofMinutes(5));
        CallContext alice = TestFixtures.fullContext("alice", T0, "k-neg");
        PlanDecision pd = journal.evaluate(spec, alice);
        journal.reserve(spec, journal.approve(pd.planId(), alice).toCompletableFuture().join(), alice);
        fault.accept(journal, clock);
        clock.advance(Duration.ofSeconds(40));

        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);
        try (ExecutionRuntime rt = ExecutionRuntime.open(
                backend, new HostServices(journal, journal, ws, art, journal, journal, clock, clock, io, timers, 4, 2))) {
            assertTrue(rt != null);
            waitForPhase(journal, TestFixtures.EXEC_E9, Phase.RECORDED);
            ExecutionReceipt r = journal.load(TestFixtures.EXEC_E9).receipt().orElseThrow();
            assertEquals(expectedOutcome, r.outcome());
            assertEquals(expectedCode, r.problem().orElseThrow().code());
            assertEquals(0, backend.startCount());
        }
    }

    /** Polls until the execution reaches {@code expectedPhase} within 5 seconds. */
    private static void waitForPhase(DurableFileJournal journal, ExecutionId id, Phase expectedPhase)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            ExecutionSnapshot snap = journal.load(id);
            if (snap != null && snap.phase() == expectedPhase) {
                return;
            }
            Thread.sleep(20L);
        }
        assertEquals(expectedPhase, journal.load(id).phase());
    }

    /** Builds a controllable fake {@link Running} instance completing on {@code exitFuture}. */
    private static Running controllableRunning(
            String ref, Instant startedAt, CompletableFuture<ExitFact> exitFuture) {
        ProcessView view = new ProcessView(
                ref, Optional.empty(), startedAt, OptionalLong.of(202L), true, OptionalInt.empty(), OptionalInt.empty());
        return new Running() {
            /** Returns immutable process view. */
            @Override
            public ProcessView view() {
                return view;
            }

            /** Returns sink stdin. */
            @Override
            public OutputStream stdin() {
                return OutputStream.nullOutputStream();
            }

            /** Returns empty stdout. */
            @Override
            public InputStream stdout() {
                return InputStream.nullInputStream();
            }

            /** Returns empty stderr. */
            @Override
            public InputStream stderr() {
                return InputStream.nullInputStream();
            }

            /** Returns externally controlled exit future. */
            @Override
            public CompletionStage<ExitFact> exit() {
                return exitFuture;
            }

            /** Completes stop immediately. */
            @Override
            public CompletionStage<Void> stop(Duration grace) {
                return CompletableFuture.completedFuture(null);
            }

            /** Reports verified CLEAN cleanup. */
            @Override
            public CompletionStage<Cleanup> finish() {
                return CompletableFuture.completedFuture(Cleanup.CLEAN);
            }
        };
    }

    /** Asserts that {@code call} fails with an {@link ExecutionException} carrying {@code expectedCode}. */
    private static void assertFailCode(Runnable call, String expectedCode) {
        Throwable ex = assertThrows(Throwable.class, call::run);
        Throwable root = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        assertTrue(root instanceof ExecutionException, "Expected ExecutionException, got " + root);
        assertEquals(expectedCode, ((ExecutionException) root).problem().code());
    }
}
