package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.SampleAccumulator;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for resource delta accumulation across resets and overflows, known-zero vs missing
 * separation, source splitting, epoch/ordinal fencing, starved control-lane startup refusal, and
 * idempotent drain/close lifecycle preserving borrowed services (XA-I, XA-Q, XA-U).
 */
class ResourceTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies XA-I counter reset (100->125->9->19 => 35), RSS 20->7 (last 7, peak 20), and absent GPU. */
    @Test
    void counterResetRssPeakAndAbsentGpuMatchXaI() {
        List<ResourceSample> ticks = List.of(
                SampleAccumulator.ofObserved("process", T0.plusSeconds(1), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 100L, "rssBytes", 20L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(2), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 125L, "rssBytes", 15L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(3), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 9L, "rssBytes", 10L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(4), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 19L, "rssBytes", 7L), "monitor"));

        // Verify reset boundary marks cpuTimeNanos missing on tick 3.
        ResourceSample resetBoundary = SampleAccumulator.markResetBoundary(ticks.get(1), ticks.get(2));
        assertTrue(resetBoundary.missing().contains("cpuTimeNanos"));

        List<ResourceSample> summary = SampleAccumulator.aggregate(ticks);
        assertEquals(1, summary.size());
        ResourceSample group = summary.get(0);
        assertEquals(Duration.ofSeconds(4), group.interval());
        assertEquals(35L, group.observations().get("cpuTimeNanos"));
        assertEquals(7L, group.observations().get("rssBytes"));
        assertEquals(20L, group.observations().get("peakBytes"));
        assertTrue(group.missing().contains("gpuTimeNanos"));
        assertEquals("process", group.scope());
        assertEquals("monitor", group.source());
    }

    /** Verifies exact XA-U 4-tick sequence, overflow exclusion, missing-operand recovery, and source split. */
    @Test
    void xaUExactFourTickSequenceOverflowMissingAndSourceSplit() {
        // 1. cpu [100,125,9,19], ioRead [4,4,4,4], rss [4,7,5,absent], peak [5,6,5,6], vram [2,8,3,1].
        List<ResourceSample> ticks = List.of(
                SampleAccumulator.ofObserved("process", T0.plusSeconds(1), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 100L, "ioRead", 4L, "rssBytes", 4L, "peakBytes", 5L, "vramBytes", 2L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(2), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 125L, "ioRead", 4L, "rssBytes", 7L, "peakBytes", 6L, "vramBytes", 8L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(3), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 9L, "ioRead", 4L, "rssBytes", 5L, "peakBytes", 5L, "vramBytes", 3L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(4), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 19L, "ioRead", 4L, "peakBytes", 6L, "vramBytes", 1L), "monitor"));

        List<ResourceSample> agg = SampleAccumulator.aggregate(ticks);
        assertEquals(1, agg.size());
        ResourceSample g = agg.get(0);
        assertEquals(Duration.ofMillis(4_000), g.interval());
        assertEquals(35L, g.observations().get("cpuTimeNanos"));
        assertEquals(0L, g.observations().get("ioRead"));
        assertEquals(7L, g.observations().get("peakBytes"));
        assertEquals(1L, g.observations().get("vramBytes"));
        assertEquals(5, g.missing().size());
        assertTrue(g.missing().containsAll(List.of("rssBytes", "ioWrite", "networkIn", "networkOut", "gpuTimeNanos")));

        // 2. Overflow: [0, Long.MAX_VALUE, 0, 1] => missing!
        List<ResourceSample> overflowTicks = List.of(
                SampleAccumulator.ofObserved("process", T0.plusSeconds(1), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 0L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(2), Duration.ofSeconds(1), Map.of("cpuTimeNanos", Long.MAX_VALUE), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(3), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 0L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(4), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 1L), "monitor"));
        ResourceSample ovGroup = SampleAccumulator.aggregate(overflowTicks).get(0);
        assertTrue(ovGroup.missing().contains("cpuTimeNanos"));

        // 3. Missing operand: [100, absent, 9, 19] => 10!
        List<ResourceSample> gapTicks = List.of(
                SampleAccumulator.ofObserved("process", T0.plusSeconds(1), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 100L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(2), Duration.ofSeconds(1), Map.of(), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(3), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 9L), "monitor"),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(4), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 19L), "monitor"));
        assertEquals(10L, SampleAccumulator.aggregate(gapTicks).get(0).observations().get("cpuTimeNanos"));

        // 4. Source split before last tick => two independent groups with zero delta across split!
        List<ResourceSample> splitTicks = List.of(
                ticks.get(0),
                ticks.get(1),
                ticks.get(2),
                SampleAccumulator.ofObserved("process", T0.plusSeconds(4), Duration.ofSeconds(1),
                        Map.of("cpuTimeNanos", 19L, "ioRead", 4L, "peakBytes", 6L, "vramBytes", 1L), "monitor-b"));
        List<ResourceSample> splitAgg = SampleAccumulator.aggregate(splitTicks);
        assertEquals(2, splitAgg.size());
        assertEquals("monitor", splitAgg.get(0).source());
        assertEquals(25L, splitAgg.get(0).observations().get("cpuTimeNanos"));
        assertEquals("monitor-b", splitAgg.get(1).source());
        assertTrue(splitAgg.get(1).missing().contains("cpuTimeNanos"));
    }

    /** Verifies epoch fencing, ordinal gap rejection, idempotent ordinal replay, and process binding (XA-U). */
    @Test
    void fencedResourceObserverEnforcesEpochOrdinalAndProcessIdentity(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext ctx = TestFixtures.fullContext("alice", T0, "k-res");
        PlanDecision pd = journal.evaluate(spec, ctx);
        ApprovedPlan ap = journal.approve(pd.planId(), ctx).toCompletableFuture().join();
        journal.reserve(spec, ap, ctx);

        // Advance epoch to 8.
        RuntimeRow row = journal.row(TestFixtures.EXEC_E9);
        for (int e = 2; e <= 8; e++) {
            row = journal.claim(TestFixtures.EXEC_E9, row.snapshot().revision(), "owner-" + e, T0.plusSeconds(30)).orElseThrow();
            clock.advance(Duration.ofSeconds(31));
        }
        assertEquals(8L, row.epoch());

        ProcessView p1 = new ProcessView("p1", Optional.empty(), T0, OptionalLong.of(50L), true, OptionalInt.empty(), OptionalInt.empty());
        ProcessView p2 = new ProcessView("p2", Optional.empty(), T0, OptionalLong.of(50L), true, OptionalInt.empty(), OptionalInt.empty());
        ResourceSample s1 = SampleAccumulator.ofObserved("process", T0.plusSeconds(1), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 10L), "monitor");
        ResourceSample s2 = SampleAccumulator.ofObserved("process", T0.plusSeconds(2), Duration.ofSeconds(1), Map.of("cpuTimeNanos", 20L), "monitor");
        journal.enqueueSamples(TestFixtures.EXEC_E9, List.of(s1, s2));

        assertEquals(s1, journal.sample(TestFixtures.EXEC_E9, 8L, 1L, p1));
        assertEquals(s2, journal.sample(TestFixtures.EXEC_E9, 8L, 2L, p1));
        // Idempotent replay of ordinal 2 returns identical sample without double-charging.
        assertEquals(s2, journal.sample(TestFixtures.EXEC_E9, 8L, 2L, p1));
        assertEquals(10L, journal.summary(TestFixtures.EXEC_E9).get(0).observations().get("cpuTimeNanos"));

        // Ordinal 4 before 3 rejected; stale epoch 7 rejected; different processRef rejected.
        assertThrows(ExecutionException.class, () -> journal.sample(TestFixtures.EXEC_E9, 8L, 4L, p1));
        assertThrows(ExecutionException.class, () -> journal.sample(TestFixtures.EXEC_E9, 7L, 3L, p1));
        assertThrows(ExecutionException.class, () -> journal.sample(TestFixtures.EXEC_E9, 8L, 3L, p2));
    }

    /** Verifies startup probe rejects a starved single-thread executor and drain/close preserves borrowed ports (XA-Q). */
    @Test
    void starvedExecutorRefusedAndBorrowedServicesSurviveDoubleDrainAndClose(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 4, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        TestFixtures.FakeBackend backend = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock);
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService starvedIo = Executors.newFixedThreadPool(1);
        ExecutorService healthyIo = Executors.newCachedThreadPool();
        try {
            // Starved single-thread executor must be rejected at open().
            HostServices starvedHost = new HostServices(
                    journal, journal, ws, art, journal, journal, clock, clock, starvedIo, timers, 4, 1);
            ExecutionException starvedEx = assertThrows(
                    ExecutionException.class, () -> ExecutionRuntime.open(backend, starvedHost));
            assertEquals("BUSY", starvedEx.problem().code());

            // Healthy executor opens, drains twice, closes twice, leaving borrowed services usable.
            HostServices healthyHost = new HostServices(
                    journal, journal, ws, art, journal, journal, clock, clock, healthyIo, timers, 4, 1);
            ExecutionRuntime runtime = ExecutionRuntime.open(backend, healthyHost);
            runtime.drain(Duration.ofMillis(100)).toCompletableFuture().join();
            runtime.drain(Duration.ofMillis(100)).toCompletableFuture().join();
            runtime.close();
            runtime.close();

            // Borrowed services remain open and usable.
            assertFalse(healthyIo.isShutdown());
            assertFalse(timers.isShutdown());
            assertEquals(T0, clock.instant());
        } finally {
            starvedIo.shutdownNow();
            healthyIo.shutdownNow();
            timers.shutdownNow();
        }
    }
}
