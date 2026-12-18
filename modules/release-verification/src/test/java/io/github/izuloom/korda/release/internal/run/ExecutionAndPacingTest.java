package io.github.izuloom.korda.release.internal.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Replay;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.WorkerInput;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.plan.FloorValidator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies R02 (paced execution), R03, R04, R05, R06, R22 (TerminalRaceTest), R23
 * (RateBoundaryTest), and R35 (SlotAndTraceTest).
 */
final class ExecutionAndPacingTest {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_E = "e".repeat(64);

    /** Creates a Policy, ReleasePlan, and Identity for a single scenario with the given Settings. */
    private static TestBundle bundle(ScenarioKey key, Settings settings, int maxWorkers) {
        Settings normalized = FloorValidator.normalize(settings);
        Policy raw = new Policy("0".repeat(64), Set.of(key), Map.of(key, normalized),
                Set.of("scenario"), Duration.ofMinutes(5), maxWorkers);
        String pDigest = CanonicalDigest.policyDigest(raw);
        Policy policy = new Policy(pDigest, Set.of(key), Map.of(key, normalized),
                Set.of("scenario"), Duration.ofMinutes(5), maxWorkers);
        ReleasePlan plan = ReleasePlan.resolve(policy, normalized, Map.of(), Map.of(), Map.of());
        Identity id = new Identity("rel1", COMMIT, "tag1", "p1", "j1", 1, SHA_A, pDigest, plan.planDigest());
        return new TestBundle(policy, plan, id);
    }

    /** Verifies R03: exact deterministic seeds across 4 workers and 1 worker over 50,000 unique indices. */
    @Test
    void verifiesR03DeterministicSeedsAcrossSchedules(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
        assertEquals(-8222312744659368422L, CanonicalDigest.operationSeed(key, 0L, 0L));
        assertEquals(-6768895540768714820L, CanonicalDigest.operationSeed(key, 0L, 1L));
        assertEquals(4584092223501195950L, CanonicalDigest.operationSeed(key, 0L, 49_999L));

        for (int workers : new int[] {4, 1}) {
            Settings settings = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.of(50_000), Optional.empty(),
                    workers, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
            TestBundle tb = bundle(key, settings, workers);
            Path fix = Files.createDirectories(tempDir.resolve("r03-fix-" + workers));
            Path out = Files.createDirectories(tempDir.resolve("r03-out-" + workers));
            Map<Long, Long> observedSpecial = new ConcurrentHashMap<>();
            AtomicInteger seenCount = new AtomicInteger(0);
            List<Evidence> evs = new ArrayList<>();
            try (ScenarioRunner runner = ScenarioRunner.create(
                    tb.policy, tb.plan, tb.id, new WorkerInput(fix, out, SHA_E, "runner-1"), evs::add);
                    ReleaseContext ctx = runner.open(key)) {
                ctx.verifyEach(op -> {
                    seenCount.incrementAndGet();
                    if (op.index() == 0L || op.index() == 1L || op.index() == 49_999L) {
                        observedSpecial.put(op.index(), op.seed());
                    }
                });
            }
            assertEquals(50_000, seenCount.get());
            assertEquals(-8222312744659368422L, observedSpecial.get(0L));
            assertEquals(-6768895540768714820L, observedSpecial.get(1L));
            assertEquals(4584092223501195950L, observedSpecial.get(49_999L));
            assertEquals(Verdict.PASS, evs.get(0).verdict());
            assertEquals(50_000L, evs.get(0).counts().succeeded());
        }
    }

    /** Verifies R23 and R35: exact integer slot math, bucket boundaries, tolerance, spillover, and preflight cap. */
    @Test
    void verifiesR23AndR35ExactIntegerPacingAndSlotBoundaries() {
        // R23: 60/s slots 0, 16666666, 33333333; bucket boundary 999999999 -> 0, 1000000000 -> 1.
        assertEquals(0L, BucketClock.slotStartNanos(0, 60));
        assertEquals(16_666_666L, BucketClock.slotStartNanos(1, 60));
        assertEquals(33_333_333L, BucketClock.slotStartNanos(2, 60));
        assertEquals(0, BucketClock.bucketSecond(999_999_999L));
        assertEquals(1, BucketClock.bucketSecond(1_000_000_000L));

        // 20,000 ppm at 60/s: 59/60 passes, 58/60 fails.
        BucketClock passClock = new BucketClock(60);
        for (int i = 0; i < 60; i++) {
            passClock.recordStart(i, BucketClock.slotStartNanos(i, 60));
            if (i < 59) {
                passClock.recordCreditedCompletion(BucketClock.slotStartNanos(i, 60) + 1_000L);
            }
        }
        List<Finding> fPass = new ArrayList<>();
        assertTrue(passClock.checkTolerances(20_000, fPass));
        assertTrue(fPass.isEmpty());

        BucketClock failClock = new BucketClock(60);
        for (int i = 0; i < 60; i++) {
            failClock.recordStart(i, BucketClock.slotStartNanos(i, 60));
            if (i < 58) {
                failClock.recordCreditedCompletion(BucketClock.slotStartNanos(i, 60) + 1_000L);
            }
        }
        List<Finding> fFail = new ArrayList<>();
        assertFalse(failClock.checkTolerances(20_000, fFail));
        assertEquals("RATE_SHORTFALL", fFail.get(0).code());

        // R35: 3/s first four slot times = 0, 333333333, 666666666, 1000000000.
        assertEquals(0L, BucketClock.slotStartNanos(0, 3));
        assertEquals(333_333_333L, BucketClock.slotStartNanos(1, 3));
        assertEquals(666_666_666L, BucketClock.slotStartNanos(2, 3));
        assertEquals(1_000_000_000L, BucketClock.slotStartNanos(3, 3));

        // Skip slot 1 at 666666666 -> bucket 0 due=3, started=2, completed=2, late=0 -> RATE_SHORTFALL.
        BucketClock r35Skip = new BucketClock(3);
        r35Skip.recordStart(0, 0L);
        r35Skip.recordCreditedCompletion(1L);
        assertEquals(2L, r35Skip.firstNonExpiredSlot(1L, 666_666_666L));
        assertEquals(1L, r35Skip.recordSkippedRange(1L, 2L));
        r35Skip.recordStart(2L, 666_666_666L);
        r35Skip.recordCreditedCompletion(666_666_667L);
        r35Skip.recordStart(3L, 1_000_000_000L);
        r35Skip.recordCreditedCompletion(1_000_000_001L);
        List<Bucket> buckets = r35Skip.seal();
        assertEquals(new Bucket(0, 3, 2, 2, 0, 0), buckets.get(0));
        List<Finding> r35Findings = new ArrayList<>();
        assertFalse(r35Skip.checkTolerances(0, r35Findings));
        assertEquals("RATE_SHORTFALL", r35Findings.get(0).code());

        // Arrive at 666666665 for slot 1 -> no skip, late=1, jitter=333333332.
        BucketClock r35Late = new BucketClock(3);
        assertEquals(1L, r35Late.firstNonExpiredSlot(1L, 666_666_665L));
        r35Late.recordStart(1L, 666_666_665L);
        Bucket bLate = r35Late.seal().get(0);
        assertEquals(1L, bLate.late());
        assertEquals(333_333_332L, bLate.maxJitterNanos());

        // R35: 24h at 1,000,000/s preflight -> PLAN_RANGE without overflow.
        Settings huge = new Settings(
                Mode.DURATION, Level.NORMAL, OptionalLong.empty(), Optional.of(Duration.ofHours(24)),
                1, OptionalInt.of(1_000_000), 0, Duration.ofSeconds(1), Duration.ofHours(24), 0L, Set.of());
        ScenarioKey k = new ScenarioKey("huge", "linux-x64");
        IllegalArgumentException rangeEx = assertThrows(
                IllegalArgumentException.class, () -> FloorValidator.validatePreflight(huge, k));
        assertTrue(rangeEx.getMessage().contains("PLAN_RANGE"));
    }

    /** Verifies R02, R04, and R35 DURATION cutoff under virtual clock without wall-clock flakiness. */
    @Test
    void verifiesR04BothOnceAndDurationCutoff(@TempDir Path tempDir) throws IOException {
        // ONCE mode: 1 start, empty buckets.
        ScenarioKey kOnce = new ScenarioKey("once.test", "linux-x64");
        Settings sOnce = new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofMinutes(1), 0L, Set.of());
        TestBundle tbOnce = bundle(kOnce, sOnce, 1);
        List<Evidence> evOnce = new ArrayList<>();
        try (ScenarioRunner r = ScenarioRunner.create(tbOnce.policy, tbOnce.plan, tbOnce.id,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-once")),
                        Files.createDirectories(tempDir.resolve("o-once")), SHA_E, "1.0"),
                evOnce::add);
                ReleaseContext ctx = r.open(kOnce)) {
            ctx.verifyEach(op -> assertEquals(0L, op.index()));
        }
        assertEquals(1L, evOnce.get(0).counts().started());
        assertEquals(1L, evOnce.get(0).counts().succeeded());
        assertTrue(evOnce.get(0).counts().buckets().isEmpty());

        // BOTH mode: minimum 3 over 5s at 1/s -> starts 5, completes 5, waits until 5s.
        ScenarioKey kBoth = new ScenarioKey("both.test", "linux-x64");
        Settings sBoth = new Settings(
                Mode.BOTH, Level.NORMAL, OptionalLong.of(3), Optional.of(Duration.ofSeconds(5)),
                1, OptionalInt.of(1), 0, Duration.ofSeconds(10), Duration.ofSeconds(60), 0L, Set.of());
        TestBundle tbBoth = bundle(kBoth, sBoth, 1);
        InstantJumpClock vcBoth = new InstantJumpClock();
        List<Evidence> evBoth = new ArrayList<>();
        try (Coordinator r = Coordinator.createWithClock(tbBoth.policy, tbBoth.plan, tbBoth.id,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-both")),
                        Files.createDirectories(tempDir.resolve("o-both")), SHA_E, "1.0"),
                evBoth::add, vcBoth)) {
            vcBoth.bind(r);
            try (ReleaseContext ctx = r.open(kBoth)) {
                ctx.verifyEach(op -> vcBoth.advanceBy(1_000_000L));
            }
        }
        assertEquals(Verdict.PASS, evBoth.get(0).verdict());
        assertEquals(5L, evBoth.get(0).counts().started());
        assertEquals(5L, evBoth.get(0).counts().succeeded());
        assertTrue(evBoth.get(0).counts().activeNanos() >= Duration.ofSeconds(5).toNanos());

        // R35: DURATION=1s at 3/s, finish index 2 at exact cutoff 1_000_000_000 -> succeeded=3, credited=2, no 4th start.
        ScenarioKey kDur = new ScenarioKey("dur.cutoff", "linux-x64");
        Settings sDur = new Settings(
                Mode.DURATION, Level.NORMAL, OptionalLong.empty(), Optional.of(Duration.ofSeconds(1)),
                1, OptionalInt.of(3), 0, Duration.ofSeconds(10), Duration.ofSeconds(30), 0L, Set.of());
        TestBundle tbDur = bundle(kDur, sDur, 1);
        InstantJumpClock vcDur = new InstantJumpClock();
        List<Evidence> evDur = new ArrayList<>();
        assertThrows(AssertionError.class, () -> {
            try (Coordinator r = Coordinator.createWithClock(tbDur.policy, tbDur.plan, tbDur.id,
                    new WorkerInput(Files.createDirectories(tempDir.resolve("f-dur")),
                            Files.createDirectories(tempDir.resolve("o-dur")), SHA_E, "1.0"),
                    evDur::add, vcDur)) {
                vcDur.bind(r);
                try (ReleaseContext ctx = r.open(kDur)) {
                    ctx.verifyEach(op -> {
                        if (op.index() == 2L) {
                            vcDur.advanceTo(1_000_000_000L);
                        } else {
                            vcDur.advanceBy(1_000L);
                        }
                    });
                }
            }
        });
        Counts durCounts = evDur.get(0).counts();
        assertEquals(3L, durCounts.started());
        assertEquals(3L, durCounts.succeeded());
        assertEquals(2L, durCounts.buckets().get(0).completed());
        assertEquals(Verdict.FAIL, evDur.get(0).verdict());
    }

    /** Verifies R05 and R22: failure preservation when swallowed, replay, timeout race, sink IO, double call, unused context, idempotent close. */
    @Test
    void verifiesR05AndR22TerminalRacesReplayAndContextLifecycle(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("race.test", "linux-x64");
        Settings s = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(10), Optional.empty(),
                4, OptionalInt.empty(), 0, Duration.ofMillis(200), Duration.ofSeconds(10), 0L, Set.of());
        TestBundle tb = bundle(key, s, 4);

        // 1. Fail index 7, swallow AssertionError at method boundary -> close() still throws and records index 7!
        List<Evidence> ev1 = new ArrayList<>();
        assertThrows(AssertionError.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(Files.createDirectories(tempDir.resolve("f1")),
                            Files.createDirectories(tempDir.resolve("o1")), SHA_E, "1.0"),
                    ev1::add);
                    ReleaseContext ctx = r.open(key)) {
                try {
                    ctx.verifyEach(op -> {
                        if (op.index() == 7L) {
                            throw new AssertionError("SECRET_TOKEN_XYZ_DO_NOT_LEAK");
                        }
                    });
                } catch (AssertionError swallowed) {
                    // Intentionally swallowed to prove close() still fails and preserves evidence.
                }
                // Second verifyEach must throw IllegalStateException.
                assertThrows(IllegalStateException.class, () -> ctx.verifyEach(op -> {}));
            }
        });
        assertEquals(1, ev1.size());
        assertEquals(Verdict.FAIL, ev1.get(0).verdict());
        assertTrue(ev1.get(0).findings().stream().anyMatch(f -> f.index().equals(OptionalLong.of(7L))));
        // Verify secret exception text never leaked into Evidence!
        assertFalse(CanonicalDigest.canonicalEvidenceJson(ev1.get(0)).contains("SECRET_TOKEN_XYZ"));

        // 2. Valid replay reproduces exact seed; stale hash and missing file are denied.
        Path fixDir = Files.createDirectories(tempDir.resolve("f-replay"));
        Path fixFile = Files.writeString(fixDir.resolve("case7.bin"), "fixture-payload-7", StandardCharsets.UTF_8);
        String fixSha = CanonicalDigest.sha256Hex("fixture-payload-7");
        List<Evidence> evRep = new ArrayList<>();
        AtomicLong replayedSeed = new AtomicLong();
        try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-replay")), SHA_E, "1.0"),
                evRep::add);
                ReleaseContext ctx = r.open(key)) {
            ctx.replay(List.of(new Replay(7L, "case7.bin", fixSha, Duration.ZERO)), op -> {
                assertEquals(7L, op.index());
                assertEquals(Optional.of("case7.bin"), op.fixtureRef());
                replayedSeed.set(op.seed());
            });
        }
        assertEquals(CanonicalDigest.operationSeed(key, 0L, 7L), replayedSeed.get());
        assertEquals(Verdict.PASS, evRep.get(0).verdict());

        // Stale fixture hash -> IllegalArgumentException; missing file -> UncheckedIOException.
        assertThrows(AssertionError.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-stale")), SHA_E, "1.0"),
                    e -> {});
                    ReleaseContext ctx = r.open(key)) {
                assertThrows(IllegalArgumentException.class,
                        () -> ctx.replay(List.of(new Replay(7L, "case7.bin", "0".repeat(64), Duration.ZERO)), op -> {}));
            }
        });
        assertThrows(UncheckedIOException.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-miss")), SHA_E, "1.0"),
                    e -> {});
                    ReleaseContext ctx = r.open(key)) {
                assertThrows(UncheckedIOException.class,
                        () -> ctx.replay(List.of(new Replay(7L, "missing.bin", fixSha, Duration.ZERO)), op -> {}));
            }
        });

        // 3. Unused context fails on close, second close is idempotent (only 1 record emitted).
        List<Evidence> evUnused = new ArrayList<>();
        try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-unused")), SHA_E, "1.0"),
                evUnused::add)) {
            ReleaseContext ctx = r.open(key);
            assertThrows(AssertionError.class, ctx::close);
            ctx.close(); // Idempotent second close must NOT throw or duplicate evidence!
        }
        assertEquals(1, evUnused.size());
        assertEquals(Verdict.FAIL, evUnused.get(0).verdict());

        // 4. Sink IOException surfaces as UncheckedIOException.
        assertThrows(UncheckedIOException.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-sink")), SHA_E, "1.0"),
                    item -> {
                        throw new IOException("simulated disk full");
                    });
                    ReleaseContext ctx = r.open(key)) {
                ctx.verifyEach(op -> {});
            }
        });

        // 5. Timeout callback interrupted cleanly and recorded as TIMEOUT.
        List<Evidence> evTimeout = new ArrayList<>();
        assertThrows(AssertionError.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(fixDir, Files.createDirectories(tempDir.resolve("o-timeout")), SHA_E, "1.0"),
                    evTimeout::add);
                    ReleaseContext ctx = r.open(key)) {
                ctx.verifyEach(op -> {
                    if (op.index() == 0L) {
                        Thread.sleep(5_000L);
                    }
                });
            }
        });
        assertEquals(Verdict.FAIL, evTimeout.get(0).verdict());
        assertTrue(evTimeout.get(0).findings().stream().anyMatch(f -> "TIMEOUT".equals(f.code())));
    }

    /** Verifies R06: exclusive resource serialization (reversed order, zero deadlock) and disjoint overlap. */
    @Test
    void verifiesR06ResourceSerializationAndDisjointOverlap(@TempDir Path tempDir) throws Exception {
        ScenarioKey k1 = new ScenarioKey("s.one", "linux-x64");
        ScenarioKey k2 = new ScenarioKey("s.two", "linux-x64");

        // Shared resources in reversed insertion order -> peak concurrent = 1, zero deadlock.
        Settings s1 = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(2), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofSeconds(30), 0L, Set.of("res.a", "res.b"));
        Settings s2 = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(2), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofSeconds(30), 0L, Set.of("res.b", "res.a"));
        Policy rawShared = new Policy("0".repeat(64), Set.of(k1, k2), Map.of(k1, s1, k2, s2),
                Set.of("scenario"), Duration.ofMinutes(1), 2);
        String pSha = CanonicalDigest.policyDigest(rawShared);
        Policy polShared = new Policy(pSha, Set.of(k1, k2), Map.of(k1, s1, k2, s2),
                Set.of("scenario"), Duration.ofMinutes(1), 2);
        ReleasePlan planShared = ReleasePlan.resolve(polShared, s1, Map.of(),
                Map.of(k1, Map.of("resources", "res.a,res.b"), k2, Map.of("resources", "res.b,res.a")), Map.of());
        Identity idShared = new Identity("rel1", COMMIT, "tag1", "p1", "j1", 1, SHA_A, pSha, planShared.planDigest());

        AtomicInteger concurrentShared = new AtomicInteger();
        AtomicInteger peakShared = new AtomicInteger();
        List<Evidence> sharedEvs = Collections.synchronizedList(new ArrayList<>());
        try (ScenarioRunner runner = ScenarioRunner.create(polShared, planShared, idShared,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-sh")),
                        Files.createDirectories(tempDir.resolve("o-sh")), SHA_E, "1.0"),
                sharedEvs::add)) {
            Thread t1 = new Thread(() -> {
                try (ReleaseContext c = runner.open(k1)) {
                    c.verifyEach(op -> {
                        int cur = concurrentShared.incrementAndGet();
                        peakShared.accumulateAndGet(cur, Math::max);
                        Thread.sleep(20L);
                        concurrentShared.decrementAndGet();
                    });
                }
            });
            Thread t2 = new Thread(() -> {
                try (ReleaseContext c = runner.open(k2)) {
                    c.verifyEach(op -> {
                        int cur = concurrentShared.incrementAndGet();
                        peakShared.accumulateAndGet(cur, Math::max);
                        Thread.sleep(20L);
                        concurrentShared.decrementAndGet();
                    });
                }
            });
            t1.start();
            t2.start();
            t1.join(10_000L);
            t2.join(10_000L);
        }
        assertEquals(1, peakShared.get());
        assertEquals(2, sharedEvs.size());

        // Disjoint resources overlap concurrently under 2 worker permits!
        Settings d1 = new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofSeconds(30), 0L, Set.of("disjoint.a"));
        Settings d2 = new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofSeconds(30), 0L, Set.of("disjoint.b"));
        Policy rawDis = new Policy("0".repeat(64), Set.of(k1, k2), Map.of(k1, d1, k2, d2),
                Set.of("scenario"), Duration.ofMinutes(1), 2);
        String dpSha = CanonicalDigest.policyDigest(rawDis);
        Policy polDis = new Policy(dpSha, Set.of(k1, k2), Map.of(k1, d1, k2, d2),
                Set.of("scenario"), Duration.ofMinutes(1), 2);
        ReleasePlan planDis = ReleasePlan.resolve(polDis, d1, Map.of(),
                Map.of(k1, Map.of("resources", "disjoint.a"), k2, Map.of("resources", "disjoint.b")), Map.of());
        Identity idDis = new Identity("rel1", COMMIT, "tag1", "p1", "j1", 1, SHA_A, dpSha, planDis.planDigest());

        CountDownLatch bothEntered = new CountDownLatch(2);
        List<Evidence> disEvs = Collections.synchronizedList(new ArrayList<>());
        try (ScenarioRunner runner = ScenarioRunner.create(polDis, planDis, idDis,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-dis")),
                        Files.createDirectories(tempDir.resolve("o-dis")), SHA_E, "1.0"),
                disEvs::add)) {
            Thread t1 = new Thread(() -> {
                try (ReleaseContext c = runner.open(k1)) {
                    c.verifyEach(op -> {
                        bothEntered.countDown();
                        assertTrue(bothEntered.await(5, TimeUnit.SECONDS), "Disjoint contexts must overlap");
                    });
                }
            });
            Thread t2 = new Thread(() -> {
                try (ReleaseContext c = runner.open(k2)) {
                    c.verifyEach(op -> {
                        bothEntered.countDown();
                        assertTrue(bothEntered.await(5, TimeUnit.SECONDS), "Disjoint contexts must overlap");
                    });
                }
            });
            t1.start();
            t2.start();
            t1.join(10_000L);
            t2.join(10_000L);
        }
        assertEquals(2, disEvs.size());
        assertEquals(Verdict.PASS, disEvs.get(0).verdict());
        assertEquals(Verdict.PASS, disEvs.get(1).verdict());
    }

    /** Verifies R02 paced execution (500 full buckets at 100/s) and R04 30s at 60/s baseline plus stall failure with zero burst. */
    @Test
    void verifiesR02FiveHundredBucketsAndR04DurationStall(@TempDir Path tempDir) throws IOException {
        // R02: COUNT 50,000 at 100/s across 4 workers, deadline 510s -> 500 full buckets at 100!
        ScenarioKey k02 = new ScenarioKey("r02.paced", "linux-x64");
        Settings s02 = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(50_000), Optional.empty(),
                4, OptionalInt.of(100), 0, Duration.ofSeconds(30), Duration.ofSeconds(510), 0L, Set.of());
        TestBundle tb02 = bundle(k02, s02, 4);
        InstantJumpClock clock02 = new InstantJumpClock();
        List<Evidence> ev02 = new ArrayList<>();
        try (Coordinator r = Coordinator.createWithClock(tb02.policy, tb02.plan, tb02.id,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-r02")),
                        Files.createDirectories(tempDir.resolve("o-r02")), SHA_E, "1.0"),
                ev02::add, clock02)) {
            clock02.bind(r);
            try (ReleaseContext ctx = r.open(k02)) {
                ctx.verifyEach(op -> {});
            }
        }
        assertEquals(Verdict.PASS, ev02.get(0).verdict());
        assertEquals(50_000L, ev02.get(0).counts().succeeded());
        assertEquals(Duration.ofSeconds(500).toNanos(), ev02.get(0).counts().activeNanos());
        List<Bucket> b02 = ev02.get(0).counts().buckets();
        assertEquals(500, b02.size());
        for (int sec = 0; sec < 500; sec++) {
            Bucket b = b02.get(sec);
            assertEquals(sec, b.second());
            assertEquals(100L, b.due());
            assertEquals(100L, b.started());
            assertEquals(100L, b.completed());
        }

        // R04 baseline: DURATION 30s at 60/s, 1ms per op -> 1,800 succeeded, 30 full buckets at 60!
        ScenarioKey k04 = new ScenarioKey("r04.dur", "linux-x64");
        Settings s04 = new Settings(
                Mode.DURATION, Level.NORMAL, OptionalLong.empty(), Optional.of(Duration.ofSeconds(30)),
                1, OptionalInt.of(60), 0, Duration.ofSeconds(10), Duration.ofSeconds(60), 0L, Set.of());
        TestBundle tb04 = bundle(k04, s04, 1);
        InstantJumpClock clock04 = new InstantJumpClock();
        List<Evidence> ev04 = new ArrayList<>();
        try (Coordinator r = Coordinator.createWithClock(tb04.policy, tb04.plan, tb04.id,
                new WorkerInput(Files.createDirectories(tempDir.resolve("f-r04")),
                        Files.createDirectories(tempDir.resolve("o-r04")), SHA_E, "1.0"),
                ev04::add, clock04)) {
            clock04.bind(r);
            try (ReleaseContext ctx = r.open(k04)) {
                ctx.verifyEach(op -> clock04.advanceBy(1_000_000L));
            }
        }
        assertEquals(Verdict.PASS, ev04.get(0).verdict());
        assertEquals(1_800L, ev04.get(0).counts().succeeded());
        assertEquals(30, ev04.get(0).counts().buckets().size());

        // R04 stall: stall coordinator through second 7 -> fails with missed slots, zero catch-up burst!
        InstantJumpClock clockStall = new InstantJumpClock();
        List<Evidence> evStall = new ArrayList<>();
        assertThrows(AssertionError.class, () -> {
            try (Coordinator r = Coordinator.createWithClock(tb04.policy, tb04.plan, tb04.id,
                    new WorkerInput(Files.createDirectories(tempDir.resolve("f-r04s")),
                            Files.createDirectories(tempDir.resolve("o-r04s")), SHA_E, "1.0"),
                    evStall::add, clockStall)) {
                clockStall.bind(r);
                try (ReleaseContext ctx = r.open(k04)) {
                    ctx.verifyEach(op -> {
                        if (op.index() == 420L) {
                            // Stall across all of second 7 (from 7.0s to 8.0s).
                            clockStall.advanceTo(8_000_000_000L);
                        } else {
                            clockStall.advanceBy(1_000_000L);
                        }
                    });
                }
            }
        });
        assertEquals(Verdict.FAIL, evStall.get(0).verdict());
        assertTrue(evStall.get(0).counts().skipped() > 0L);
        assertTrue(evStall.get(0).findings().stream().anyMatch(f -> "RATE_SHORTFALL".equals(f.code())));
        // No bucket may launch more than 60 operations (zero catch-up burst!).
        for (Bucket b : evStall.get(0).counts().buckets()) {
            assertTrue(b.started() <= 60L, "Burst launch detected in bucket " + b);
        }
    }

    /**
     * Delays worker entry for slot one to its exclusive bound. Slot two must issue the original
     * index and seed, and the skipped reservation must leave no START or END in the trace.
     *
     * @param tempDir isolated fixture and evidence directory
     * @throws IOException if the trace cannot be inspected
     */
    @Test
    void skipsExpiredWorkerReservationWithoutConsumingAnIndex(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("r35.worker", "linux-x64");
        Settings settings = new Settings(Mode.COUNT, Level.NORMAL, OptionalLong.of(3), Optional.empty(),
                1, OptionalInt.of(3), 0, Duration.ofSeconds(2), Duration.ofSeconds(10), 0L, Set.of());
        TestBundle tb = bundle(key, settings, 1);
        InstantJumpClock clock = new InstantJumpClock();
        clock.delayWorker(333_333_333L, 666_666_666L);
        List<Evidence> evidence = new ArrayList<>();
        List<Long> indices = new ArrayList<>();
        Path output = Files.createDirectories(tempDir.resolve("output"));
        WorkerInput input = new WorkerInput(Files.createDirectories(tempDir.resolve("fixtures")), output, SHA_E, "1");
        assertThrows(AssertionError.class, () -> {
            try (Coordinator runner = Coordinator.createWithClock(tb.policy, tb.plan, tb.id, input, evidence::add, clock);
                    ReleaseContext context = runner.open(key)) {
                clock.bind(runner);
                context.verifyEach(op -> {
                    indices.add(op.index());
                    assertEquals(CanonicalDigest.operationSeed(key, 0L, op.index()), op.seed());
                    assertEquals(clock.utcNow().plusSeconds(2), op.deadline());
                    clock.advanceBy(1L);
                });
            }
        });
        assertEquals(List.of(0L, 1L, 2L), indices);
        Evidence result = evidence.getFirst();
        assertEquals(Verdict.FAIL, result.verdict());
        assertEquals("RATE_SHORTFALL", result.findings().getFirst().code());
        assertEquals(4L, result.counts().scheduled());
        assertEquals(1L, result.counts().skipped());
        assertEquals(3L, result.counts().succeeded());
        assertEquals(List.of(new Bucket(0, 3, 2, 2, 0, 0), new Bucket(1, 1, 1, 1, 0, 0)),
                result.counts().buckets());
        Path trace = output.resolve(CanonicalDigest.scenarioKeyDigest(key)).resolve("trace.jsonl");
        assertEquals(6, Files.readAllLines(trace).size());
    }

    /**
     * Ensures a worker returning at the exact operation deadline cannot win as a success while
     * the coordinator is asleep.
     *
     * @param tempDir isolated test roots
     * @throws IOException if the roots cannot be created
     */
    @Test
    void completionAtDeadlineFailsEvenBeforeCoordinatorWakeup(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("r22.equality", "linux-x64");
        Settings settings = new Settings(Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(1), Duration.ofSeconds(10), 0L, Set.of());
        TestBundle tb = bundle(key, settings, 1);
        InstantJumpClock clock = new InstantJumpClock();
        List<Evidence> evidence = new ArrayList<>();
        WorkerInput input = new WorkerInput(Files.createDirectories(tempDir.resolve("fixtures")),
                Files.createDirectories(tempDir.resolve("output")), SHA_E, "1");
        assertThrows(AssertionError.class, () -> {
            try (Coordinator runner = Coordinator.createWithClock(tb.policy, tb.plan, tb.id, input, evidence::add, clock);
                    ReleaseContext context = runner.open(key)) {
                clock.bind(runner);
                context.verifyEach(op -> clock.advanceTo(1_000_000_000L));
            }
        });
        assertEquals("TIMEOUT", evidence.getFirst().findings().getFirst().code());
        assertEquals(1L, evidence.getFirst().counts().failed());
        assertEquals(0L, evidence.getFirst().counts().succeeded());
    }

    /**
     * A final measurement interval ending exactly at the scenario deadline retains the work
     * completed strictly before that deadline.
     *
     * @param tempDir isolated test roots
     * @throws IOException if the roots cannot be created
     */
    @Test
    void finalCountIntervalMayEndAtDeadline(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("r02.exact", "linux-x64");
        Settings settings = new Settings(Mode.COUNT, Level.NORMAL, OptionalLong.of(3), Optional.empty(),
                1, OptionalInt.of(3), 0, Duration.ofSeconds(1), Duration.ofSeconds(1), 0L, Set.of());
        TestBundle tb = bundle(key, settings, 1);
        InstantJumpClock clock = new InstantJumpClock();
        List<Evidence> evidence = new ArrayList<>();
        WorkerInput input = new WorkerInput(Files.createDirectories(tempDir.resolve("fixtures")),
                Files.createDirectories(tempDir.resolve("output")), SHA_E, "1");
        try (Coordinator runner = Coordinator.createWithClock(tb.policy, tb.plan, tb.id, input, evidence::add, clock);
                ReleaseContext context = runner.open(key)) {
            clock.bind(runner);
            context.verifyEach(op -> clock.advanceBy(1L));
        }
        assertEquals(Verdict.PASS, evidence.getFirst().verdict());
        assertEquals(1_000_000_000L, evidence.getFirst().counts().activeNanos());
        assertEquals(List.of(new Bucket(0, 3, 3, 3, 0, 0)), evidence.getFirst().counts().buckets());
    }

    /**
     * BOTH with its count satisfied stops at a partial final interval before the next slot.
     *
     * @param tempDir isolated fixture and report parent
     * @throws IOException if the test roots cannot be created
     */
    @Test
    void bothStopsAtPartialWindowBeforeDeadline(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("both.partial", "linux-x64");
        Settings settings = new Settings(Mode.BOTH, Level.NORMAL, OptionalLong.of(1),
                Optional.of(Duration.ofMillis(1500)), 1, OptionalInt.of(1), 0,
                Duration.ofSeconds(1), Duration.ofMillis(1750), 0L, Set.of());
        TestBundle tb = bundle(key, settings, 1);
        InstantJumpClock clock = new InstantJumpClock();
        List<Evidence> evidence = new ArrayList<>();
        WorkerInput input = new WorkerInput(Files.createDirectory(tempDir.resolve("fixtures")),
                Files.createDirectory(tempDir.resolve("output")), SHA_E, "1");
        try (Coordinator runner = Coordinator.createWithClock(tb.policy, tb.plan, tb.id, input, evidence::add, clock);
                ReleaseContext context = runner.open(key)) {
            clock.bind(runner);
            context.verifyEach(op -> clock.advanceBy(1_000_000L));
        }
        assertEquals(Verdict.PASS, evidence.getFirst().verdict());
        assertEquals(2L, evidence.getFirst().counts().succeeded());
        assertEquals(1_500_000_000L, evidence.getFirst().counts().activeNanos());
    }

    /**
     * A cancelled paced callback must not create a spurious process failure or rate shortfall.
     *
     * @param tempDir isolated fixture and report parent
     * @throws IOException if the test roots cannot be created
     */
    @Test
    void cancellationAloneIsIncomplete(@TempDir Path tempDir) throws IOException {
        ScenarioKey key = new ScenarioKey("cancelled", "linux-x64");
        Settings settings = new Settings(Mode.COUNT, Level.NORMAL, OptionalLong.of(2), Optional.empty(),
                1, OptionalInt.of(1), 0, Duration.ofSeconds(5), Duration.ofSeconds(10), 0L, Set.of());
        TestBundle tb = bundle(key, settings, 1);
        List<Evidence> evidence = new ArrayList<>();
        WorkerInput input = new WorkerInput(Files.createDirectory(tempDir.resolve("fixtures")),
                Files.createDirectory(tempDir.resolve("output")), SHA_E, "1");
        assertThrows(AssertionError.class, () -> {
            try (ScenarioRunner runner = ScenarioRunner.create(tb.policy, tb.plan, tb.id, input, evidence::add);
                    ReleaseContext context = runner.open(key)) {
                context.verifyEach(op -> { throw new InterruptedException(); });
            }
        });
        assertEquals(Verdict.INCOMPLETE, evidence.getFirst().verdict());
        assertEquals(0, evidence.getFirst().exit());
        assertEquals(1, evidence.getFirst().counts().cancelled());
    }

    /** Verifies R22 explicit fail(), caller interrupt preservation, and deterministic timeout-vs-completion race. */
    @Test
    void verifiesR22ExplicitFailInterruptAndTimeoutRace(@TempDir Path tempDir) throws Exception {
        ScenarioKey key = new ScenarioKey("r22.race", "linux-x64");
        Settings s = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(10), Optional.empty(),
                4, OptionalInt.empty(), 0, Duration.ofMillis(100), Duration.ofSeconds(10), 0L, Set.of());
        TestBundle tb = bundle(key, s, 4);
        Path fix = Files.createDirectories(tempDir.resolve("f-r22"));

        // 1. Explicit ctx.fail() records sanitized code and throws AssertionError.
        List<Evidence> evFail = new ArrayList<>();
        assertThrows(AssertionError.class, () -> {
            try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                    new WorkerInput(fix, Files.createDirectories(tempDir.resolve("o-fail")), SHA_E, "1.0"),
                    evFail::add);
                    ReleaseContext ctx = r.open(key)) {
                ctx.verifyEach(op -> {
                    if (op.index() == 3L) {
                        ctx.fail("CUSTOM_ORACLE", "expected_zero");
                    }
                });
            }
        });
        assertEquals(Verdict.FAIL, evFail.get(0).verdict());
        assertTrue(evFail.get(0).findings().stream().anyMatch(f -> "CUSTOM_ORACLE".equals(f.code())));

        // 2. Caller thread interrupt preserves interrupt flag and records CANCELLED.
        List<Evidence> evInt = new ArrayList<>();
        try (ScenarioRunner r = ScenarioRunner.create(tb.policy, tb.plan, tb.id,
                new WorkerInput(fix, Files.createDirectories(tempDir.resolve("o-int")), SHA_E, "1.0"),
                evInt::add)) {
            Thread caller = Thread.currentThread();
            ReleaseContext ctx = r.open(key);
            CountDownLatch started = new CountDownLatch(1);
            Thread interrupter = new Thread(() -> {
                try {
                    started.await(5, TimeUnit.SECONDS);
                    caller.interrupt();
                } catch (InterruptedException ignored) {
                    // Test helper exit.
                }
            });
            interrupter.start();
            try {
                ctx.verifyEach(op -> {
                    started.countDown();
                    Thread.sleep(50L);
                });
            } catch (AssertionError ignored) {
                // Expected if failure accompanied cancellation.
            } finally {
                boolean wasInterrupted = Thread.interrupted();
                assertTrue(wasInterrupted, "Caller interrupt flag must be preserved");
                try {
                    ctx.close();
                } catch (AssertionError ignored) {
                    // Non-PASS close throws AssertionError.
                }
            }
            interrupter.join(5_000L);
        }
        assertEquals(1, evInt.size());
        assertTrue(evInt.get(0).verdict() != Verdict.PASS);

        // 3. Timeout-before-release vs release-before-timeout on index 7: single terminal status, zero duplicate receipts!
        CountDownLatch entered7 = new CountDownLatch(1);
        CountDownLatch release7 = new CountDownLatch(1);
        List<Evidence> evRaceTimeout = new ArrayList<>();
        Coordinator coord = Coordinator.createWithClock(tb.policy, tb.plan, tb.id,
                new WorkerInput(fix, Files.createDirectories(tempDir.resolve("o-rto")), SHA_E, "1.0"),
                evRaceTimeout::add, ClockSource.system());
        try (coord) {
            assertThrows(AssertionError.class, () -> {
                try (ReleaseContext ctx = coord.open(key)) {
                    ctx.verifyEach(op -> {
                        if (op.index() == 7L) {
                            entered7.countDown();
                            release7.await(500, TimeUnit.MILLISECONDS);
                        }
                    });
                }
            });
        } finally {
            release7.countDown();
        }
        assertEquals(1, evRaceTimeout.size());
        assertEquals(Verdict.FAIL, evRaceTimeout.get(0).verdict());
        Counts c = evRaceTimeout.get(0).counts();
        assertEquals(c.started(), c.succeeded() + c.failed() + c.cancelled());
        assertEquals(0, coord.permitSet().activeWorkerPermits());
    }

    /** Virtual clock that lets active workers drain before instantaneously advancing to the next scheduled slot. */
    private static final class InstantJumpClock implements ClockSource {
        private final AtomicLong nanos = new AtomicLong(0L);
        private final Instant epoch = Instant.parse("2026-12-16T12:00:00Z");
        private volatile Coordinator coordinator;
        private final Thread owner = Thread.currentThread();
        private long delayedAt = -1L;
        private long delayedUntil;

        /** Creates a zero-delay virtual clock starting at 0 ns. */
        InstantJumpClock() {}

        /**
         * Models a scheduling delay between reservation on the coordinator and worker entry.
         *
         * @param from reserved monotonic start time
         * @param until first instant at which the worker can run
         */
        void delayWorker(long from, long until) {
            delayedAt = from;
            delayedUntil = until;
        }

        /**
         * Binds the owning {@link Coordinator} so active workers finish before time jumps.
         *
         * @param coordinator owning coordinator
         */
        void bind(Coordinator coordinator) {
            this.coordinator = coordinator;
        }

        /**
         * Advances the clock to at least {@code targetNanos}.
         *
         * @param targetNanos monotonic nanoseconds
         */
        void advanceTo(long targetNanos) {
            nanos.accumulateAndGet(targetNanos, Math::max);
        }

        /**
         * Advances the clock by {@code deltaNanos}.
         *
         * @param deltaNanos nonnegative delta
         */
        void advanceBy(long deltaNanos) {
            nanos.addAndGet(deltaNanos);
        }

        /** {@inheritDoc} */
        @Override
        public long monotonicNanos() {
            if (Thread.currentThread() != owner && nanos.get() == delayedAt) {
                advanceTo(delayedUntil);
            }
            return nanos.get();
        }

        /** {@inheritDoc} */
        @Override
        public Instant utcNow() {
            return epoch.plusNanos(nanos.get());
        }

        /** {@inheritDoc} */
        @Override
        public void awaitUntil(Condition condition, long targetMonotonicNanos) throws InterruptedException {
            Coordinator c = this.coordinator;
            if (c != null && c.hasInFlightWorkers()) {
                condition.await(5, TimeUnit.MILLISECONDS);
                return;
            }
            advanceTo(targetMonotonicNanos);
        }
    }

    /** Convenience holder for single-scenario test fixtures. */
    private record TestBundle(Policy policy, ReleasePlan plan, Identity id) {}
}
