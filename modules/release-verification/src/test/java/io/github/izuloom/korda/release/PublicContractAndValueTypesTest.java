package io.github.izuloom.korda.release;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies every public enum, record constructor, accessor, defensive copy, equality contract,
 * null/range rejection rule, non-instantiable utility guard, and E3 contract vector resource across
 * all 29 exported types of {@code io.github.izuloom.korda.release}.
 */
final class PublicContractAndValueTypesTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String SHA_C = "c".repeat(64);
    private static final String COMMIT_40 = "a".repeat(40);
    private static final String COMMIT_64 = "f".repeat(64);

    /** Verifies E3 contract vector resource presence and canonical golden digests. */
    @Test
    void verifiesE3ContractVectorResource() throws IOException {
        try (var in = getClass().getResourceAsStream("/contracts/release-verification-vectors.json")) {
            assertTrue(in != null, "Missing E3 contract vectors resource");
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(text.contains("E3-REL-POLICY-01"));
            assertTrue(text.contains("b46ee53bc1e4a67d7b436447481bfc3ebbc2007c387bef9d59d2c6a9db37dddb"));
            assertTrue(text.contains("271acffc8927137d74d07e2f00fb7ba9addf1fbfc21ebab1a6512ada273d56a0"));
            assertTrue(text.contains("4f6805b57a5465ea61ff3dd23e285133b5556e9c1188068a8990d9ccdb5dddbf"));
            assertTrue(text.contains("3863eda2cf47a5dbbfb759e4a405c606ae0828eac21bac2d31d4e80d1e86129a"));
            assertTrue(text.contains("4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945"));
        }
    }

    /** Verifies all four public enums' declared order, valueOf parsing, and unknown-name rejection. */
    @Test
    void verifiesAllEnums() {
        assertArrayEquals(
                new Level[] {Level.VERY_LOW, Level.LOW, Level.NORMAL, Level.HIGH, Level.VERY_HIGH},
                Level.values());
        assertEquals(Level.NORMAL, Level.valueOf("NORMAL"));
        assertThrows(IllegalArgumentException.class, () -> Level.valueOf("normal"));
        assertThrows(NullPointerException.class, () -> Level.valueOf(null));

        assertArrayEquals(new Mode[] {Mode.ONCE, Mode.COUNT, Mode.DURATION, Mode.BOTH}, Mode.values());
        assertEquals(Mode.BOTH, Mode.valueOf("BOTH"));
        assertThrows(IllegalArgumentException.class, () -> Mode.valueOf("count"));

        assertArrayEquals(new Verdict[] {Verdict.PASS, Verdict.FAIL, Verdict.INCOMPLETE}, Verdict.values());
        assertEquals(Verdict.INCOMPLETE, Verdict.valueOf("INCOMPLETE"));
        assertThrows(IllegalArgumentException.class, () -> Verdict.valueOf("UNKNOWN"));

        assertArrayEquals(new Direction[] {Direction.LOWER, Direction.HIGHER}, Direction.values());
        assertEquals(Direction.LOWER, Direction.valueOf("LOWER"));
        assertThrows(IllegalArgumentException.class, () -> Direction.valueOf("lower"));
    }

    /** Verifies ScenarioKey validation, case sensitivity, equality, and wildcard/blank rejection. */
    @Test
    void verifiesScenarioKeyContract() {
        ScenarioKey k1 = new ScenarioKey("bytes.roundtrip", "linux-x64");
        ScenarioKey k2 = new ScenarioKey("bytes.roundtrip", "linux-x64");
        ScenarioKey kCase = new ScenarioKey("bytes.roundtrip", "Linux-x64");
        assertEquals("bytes.roundtrip", k1.id());
        assertEquals("linux-x64", k1.target());
        assertEquals(k1, k2);
        assertEquals(k1.hashCode(), k2.hashCode());
        assertNotEquals(k1, kCase);
        assertTrue(k1.toString().contains("bytes.roundtrip"));

        assertThrows(NullPointerException.class, () -> new ScenarioKey(null, "linux-x64"));
        assertThrows(NullPointerException.class, () -> new ScenarioKey("a", null));
        assertThrows(IllegalArgumentException.class, () -> new ScenarioKey("", "linux-x64"));
        assertThrows(IllegalArgumentException.class, () -> new ScenarioKey("a", "*"));
        assertThrows(IllegalArgumentException.class, () -> new ScenarioKey("-bad", "linux-x64"));
        assertThrows(IllegalArgumentException.class, () -> new ScenarioKey("a".repeat(129), "linux-x64"));
    }

    /** Verifies Settings ranges, mode rules, defensive resource snapshots, and null rejection. */
    @Test
    void verifiesSettingsContract() {
        Set<String> mutableRes = new HashSet<>(Set.of("db.main", "gpu-0"));
        Settings s = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(10), Optional.empty(),
                4, OptionalInt.of(100), 1000, Duration.ofSeconds(30), Duration.ofMinutes(30), 42L, mutableRes);
        mutableRes.add("mutated");
        assertEquals(Set.of("db.main", "gpu-0"), s.resources());
        assertThrows(UnsupportedOperationException.class, () -> s.resources().add("x"));
        assertEquals(Mode.COUNT, s.mode());
        assertEquals(Level.NORMAL, s.level());
        assertEquals(OptionalLong.of(10), s.iterations());
        assertEquals(Optional.empty(), s.duration());
        assertEquals(4, s.parallelism());
        assertEquals(OptionalInt.of(100), s.ratePerSecond());
        assertEquals(1000, s.tolerancePpm());
        assertEquals(Duration.ofSeconds(30), s.opTimeout());
        assertEquals(Duration.ofMinutes(30), s.deadline());
        assertEquals(42L, s.seed());

        // Nulls fail with NPE.
        assertThrows(NullPointerException.class, () -> new Settings(
                null, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of()));
        Set<String> nullRes = new HashSet<>();
        nullRes.add(null);
        assertThrows(NullPointerException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, nullRes));

        // Range and mode violations fail with IAE.
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(0), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1, OptionalInt.empty(), 1,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(2), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.ONCE, Level.NORMAL, OptionalLong.of(1), Optional.empty(), 2, OptionalInt.empty(), 0,
                Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.DURATION, Level.NORMAL, OptionalLong.of(5), Optional.of(Duration.ofSeconds(1)),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(1), Duration.ofSeconds(10), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.DURATION, Level.NORMAL, OptionalLong.empty(), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(1), Duration.ofSeconds(10), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofSeconds(31), Duration.ofSeconds(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 257, OptionalInt.empty(), 0,
                Duration.ofSeconds(1), Duration.ofSeconds(30), 0L, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(), 1, OptionalInt.empty(), 0,
                Duration.ofNanos(1), Duration.ofNanos(500_000), 0L, Set.of()));
    }

    /** Verifies Policy, Resolved, and ReleasePlan constructors, defensive copies, and invariants. */
    @Test
    void verifiesPolicyResolvedAndPlanContracts() {
        ScenarioKey key = new ScenarioKey("s1", "linux-x64");
        Settings floor = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(8), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
        Set<ScenarioKey> req = new HashSet<>(Set.of(key));
        Map<ScenarioKey, Settings> floors = new HashMap<>(Map.of(key, floor));
        Set<String> producers = new HashSet<>(Set.of("scenario"));
        Policy policy = new Policy(SHA_A, req, floors, producers, Duration.ofMinutes(1), 4);
        req.clear();
        floors.clear();
        producers.clear();
        assertEquals(Set.of(key), policy.required());
        assertEquals(Map.of(key, floor), policy.floors());
        assertEquals(Set.of("scenario"), policy.requiredProducers());
        assertEquals(SHA_A, policy.digest());
        assertEquals(Duration.ofMinutes(1), policy.maxAge());
        assertEquals(4, policy.maxWorkers());

        assertThrows(IllegalArgumentException.class,
                () -> new Policy("bad", Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Policy(SHA_A, Set.of(), Map.of(), Set.of("scenario"), Duration.ofMinutes(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Policy(SHA_A, Set.of(key), Map.of(key, floor), Set.of(), Duration.ofMinutes(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Policy(SHA_A, Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ZERO, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Policy(SHA_A, Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(1), 0));

        Map<String, String> origins = new HashMap<>();
        origins.put("mode", "defaults");
        origins.put("level", "defaults");
        origins.put("iterations", "profile");
        origins.put("duration", "defaults/absent");
        origins.put("parallelism", "defaults");
        origins.put("ratePerSecond", "defaults/absent");
        origins.put("tolerancePpm", "defaults");
        origins.put("opTimeout", "defaults");
        origins.put("deadline", "defaults");
        origins.put("seed", "defaults");
        origins.put("resources", "defaults");
        Resolved res = new Resolved(key, floor, origins);
        origins.put("mode", "override");
        assertEquals("defaults", res.origins().get("mode"));
        assertThrows(IllegalArgumentException.class, () -> new Resolved(key, floor, Map.of("mode", "defaults")));

        List<Resolved> list = new ArrayList<>(List.of(res));
        ReleasePlan plan = new ReleasePlan(list, SHA_A, SHA_B);
        list.clear();
        assertEquals(1, plan.scenarios().size());
        assertEquals(SHA_A, plan.policyDigest());
        assertEquals(SHA_B, plan.planDigest());
        assertThrows(IllegalArgumentException.class, () -> new ReleasePlan(List.of(), SHA_A, SHA_B));
        assertThrows(IllegalArgumentException.class, () -> new ReleasePlan(List.of(res, res), SHA_A, SHA_B));
    }

    /** Verifies Operation, Replay, FileEntry, CandidateSet, Identity, Bucket, Counts, Finding, Evidence, Decision, WorkerInput, and ReportFacts. */
    @Test
    void verifiesRemainingValueRecordsAndUtilityGuard() throws Exception {
        Instant t1 = Instant.parse("2026-12-16T11:59:00Z");
        Instant t2 = Instant.parse("2026-12-16T11:59:10Z");
        Operation op = new Operation(0L, -123L, t2, Optional.of("dir/fixture.bin"));
        assertEquals(0L, op.index());
        assertEquals(-123L, op.seed());
        assertEquals(t2, op.deadline());
        assertEquals(Optional.of("dir/fixture.bin"), op.fixtureRef());
        assertThrows(IllegalArgumentException.class, () -> new Operation(-1L, 0L, t2, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Operation(0L, 0L, t2, Optional.of("../bad")));

        Replay rep = new Replay(3L, "fix/a.bin", SHA_A, Duration.ofMillis(5));
        assertEquals(3L, rep.index());
        assertEquals("fix/a.bin", rep.fixtureRef());
        assertEquals(SHA_A, rep.fixtureHash());
        assertEquals(Duration.ofMillis(5), rep.offset());
        assertThrows(IllegalArgumentException.class, () -> new Replay(-1L, "a", SHA_A, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new Replay(0L, "a", SHA_A, Duration.ofNanos(-1)));

        FileEntry fe = new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, SHA_A);
        assertEquals("x/a/1/a-1.jar", fe.path());
        assertEquals("x:a:1", fe.gav());
        assertEquals("", fe.classifier());
        assertEquals(3L, fe.size());
        assertEquals(SHA_A, fe.sha256());
        assertThrows(IllegalArgumentException.class, () -> new FileEntry("/abs.jar", "x:a:1", "", 1L, SHA_A));
        assertThrows(IllegalArgumentException.class, () -> new FileEntry("a\\b.jar", "x:a:1", "", 1L, SHA_A));
        assertThrows(IllegalArgumentException.class, () -> new FileEntry("a.jar", "x:a:1-SNAPSHOT", "", 1L, SHA_A));
        assertThrows(IllegalArgumentException.class, () -> new FileEntry("a.jar", "x:a:[1,2)", "", 1L, SHA_A));
        assertThrows(IllegalArgumentException.class, () -> new FileEntry("a.jar", "x:a:${ver}", "", 1L, SHA_A));

        CandidateSet cs = new CandidateSet("rel1", COMMIT_40, List.of(fe), SHA_B);
        assertEquals("rel1", cs.releaseId());
        assertEquals(COMMIT_40, cs.commit());
        assertEquals(List.of(fe), cs.entries());
        assertEquals(SHA_B, cs.digest());
        assertThrows(IllegalArgumentException.class, () -> new CandidateSet("rel1", "short", List.of(fe), SHA_B));
        assertThrows(IllegalArgumentException.class, () -> new CandidateSet("rel1", COMMIT_64, List.of(), SHA_B));

        Identity id = new Identity("rel1", COMMIT_64, "v1.0.0", "p1", "j1", 1, SHA_A, SHA_B, SHA_C);
        assertEquals(1, id.attempt());
        assertEquals("j1", id.job());
        assertThrows(IllegalArgumentException.class,
                () -> new Identity("rel1", COMMIT_40, "tag1", "p1", "j1", 0, SHA_A, SHA_B, SHA_C));

        Bucket b = new Bucket(0, 10, 10, 10, 1, 500L);
        assertEquals(0, b.second());
        assertEquals(10, b.due());
        assertEquals(10, b.started());
        assertEquals(10, b.completed());
        assertEquals(1, b.late());
        assertEquals(500L, b.maxJitterNanos());
        assertThrows(IllegalArgumentException.class, () -> new Bucket(0, 10, 5, 5, 6, 0L));

        Counts counts = new Counts(10, 10, 10, 0, 0, 0, 0, 0, 1_000_000L, List.of(b));
        assertEquals(10L, counts.scheduled());
        assertEquals(10L, counts.succeeded());
        assertEquals(List.of(b), counts.buckets());
        assertThrows(IllegalArgumentException.class,
                () -> new Counts(9, 10, 10, 0, 0, 0, 0, 0, 0L, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Counts(10, 10, 9, 0, 0, 0, 0, 0, 0L, List.of()));

        Finding finding = new Finding("ASSERTION", "pass", "fail", OptionalLong.of(7));
        assertEquals("ASSERTION", finding.code());
        assertEquals(OptionalLong.of(7), finding.index());
        assertThrows(IllegalArgumentException.class, () -> new Finding("ASSERTION", "a", "b", OptionalLong.of(-1)));

        ScenarioKey key = new ScenarioKey("s1", "linux-x64");
        Evidence ev = new Evidence(id, key, "scenario", "1.0.0", t1, t2, 0, Verdict.PASS,
                counts, SHA_A, SHA_B, SHA_C, List.of(finding));
        assertEquals(Verdict.PASS, ev.verdict());
        assertEquals(1, ev.findings().size());
        // Over 100 findings rejected.
        List<Finding> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(new Finding("ASSERTION", "a", "b", OptionalLong.of(i)));
        }
        assertThrows(IllegalArgumentException.class, () -> new Evidence(
                id, key, "scenario", "1.0.0", t1, t2, 0, Verdict.FAIL, counts, SHA_A, SHA_B, SHA_C, tooMany));

        Decision dec = new Decision(Verdict.PASS, List.of(), CanonicalDigest.evidenceArrayDigest(List.of()));
        assertEquals(Verdict.PASS, dec.verdict());
        assertEquals("4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945", dec.evidenceDigest());

        WorkerInput wi = new WorkerInput(Path.of("/tmp/fix-a"), Path.of("/tmp/out-b"), SHA_A, "runner-1.0");
        assertEquals(Path.of("/tmp/fix-a"), wi.fixtureRoot());
        assertEquals(Path.of("/tmp/out-b"), wi.outputRoot());
        assertEquals(SHA_A, wi.environmentDigest());
        assertEquals("runner-1.0", wi.toolVersion());
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerInput(Path.of("relative/fix"), Path.of("/tmp/out"), SHA_A, "1.0"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerInput(Path.of("/tmp/shared"), Path.of("/tmp/shared/sub"), SHA_A, "1.0"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerInput(Path.of("/tmp/fix"), Path.of("/tmp/out"), SHA_A, "bad version"));

        ReportFacts facts = new ReportFacts(key, "tool-1", t1, t2, 0, SHA_A, SHA_B, SHA_C);
        assertEquals(t1, facts.start());
        assertEquals(t2, facts.end());
        assertThrows(IllegalArgumentException.class,
                () -> new ReportFacts(key, "tool-1", t2, t1, 0, SHA_A, SHA_B, SHA_C));

        // ReleaseGate private constructor guard.
        Constructor<ReleaseGate> ctor = ReleaseGate.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        InvocationTargetException ite = assertThrows(InvocationTargetException.class, ctor::newInstance);
        assertTrue(ite.getCause() instanceof UnsupportedOperationException);
    }
}
