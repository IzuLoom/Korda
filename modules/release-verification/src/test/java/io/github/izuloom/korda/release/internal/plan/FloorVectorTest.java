package io.github.izuloom.korda.release.internal.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.WorkerInput;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.report.V1Codec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies R01, R02 (plan preflight), R21 (FloorVectorTest), and R34 (WorkerInputTest): level
 * counts, precedence origins, mode normalization, floor enforcement, strict policy JSON decoding,
 * golden policy/plan/cleanupRef hashes, and worker root safety.
 */
final class FloorVectorTest {

    private static final String R21_POLICY_JSON =
            "{\"required\":[{\"id\":\"bytes.roundtrip\",\"target\":\"linux-x64\"}],"
                    + "\"floors\":[{\"key\":{\"id\":\"bytes.roundtrip\",\"target\":\"linux-x64\"},"
                    + "\"value\":{\"mode\":\"COUNT\",\"level\":\"NORMAL\",\"iterations\":8,"
                    + "\"parallelism\":1,\"tolerancePpm\":0,\"opTimeout\":\"PT30S\","
                    + "\"deadline\":\"PT30M\",\"seed\":0,\"resources\":[]}}],"
                    + "\"requiredProducers\":[\"scenario\"],\"maxAge\":\"PT1M\",\"maxWorkers\":1}";
    private static final String R21_POLICY_SHA =
            "b46ee53bc1e4a67d7b436447481bfc3ebbc2007c387bef9d59d2c6a9db37dddb";
    private static final String R34_PLAN_SHA =
            "271acffc8927137d74d07e2f00fb7ba9addf1fbfc21ebab1a6512ada273d56a0";
    private static final String R34_CLEANUP_REF =
            "4f6805b57a5465ea61ff3dd23e285133b5556e9c1188068a8990d9ccdb5dddbf";
    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Returns the REL-1.2 initial default Settings tuple. */
    private static Settings defaultSettings() {
        return new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
    }

    /** Verifies R01: level counts, precedence overrides, origins, and malformed input rejection. */
    @Test
    void verifiesR01LevelCountsAndOverridePrecedence() {
        assertEquals(5_000L, Validation.levelCount(Level.VERY_LOW));
        assertEquals(10_000L, Validation.levelCount(Level.LOW));
        assertEquals(50_000L, Validation.levelCount(Level.NORMAL));
        assertEquals(100_000L, Validation.levelCount(Level.HIGH));
        assertEquals(1_000_000L, Validation.levelCount(Level.VERY_HIGH));

        ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
        Settings floor = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(12), Optional.empty(),
                1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
        Policy policy = new Policy(
                CanonicalDigest.policyDigest(
                        new Policy("0".repeat(64), Set.of(key), Map.of(key, floor),
                                Set.of("scenario"), Duration.ofMinutes(1), 1)),
                Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(1), 1);

        ReleasePlan plan = ReleasePlan.resolve(
                policy, defaultSettings(), Map.of(),
                Map.of(key, Map.of("iterations", "17")),
                Map.of(key, Map.of("iterations", "19")));
        Resolved res = plan.scenarios().get(0);
        assertEquals(OptionalLong.of(19), res.effective().iterations());
        assertEquals("override", res.origins().get("iterations"));

        // Zero iterations rejected.
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "0")), Map.of()));
        // Duplicate resource ID rejected.
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy, defaultSettings(), Map.of(), Map.of(key, Map.of("resources", "r1,r1")), Map.of()));
        // Unknown scenario key rejected.
        ScenarioKey unknown = new ScenarioKey("other", "linux-x64");
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy, defaultSettings(), Map.of(unknown, Map.of("iterations", "20")), Map.of(), Map.of()));
    }

    /** Verifies R02 preflight: infeasible 300s deadline fails before any worker, 510s passes. */
    @Test
    void verifiesR02PreflightAndMalformedPlans() {
        ScenarioKey key = new ScenarioKey("paced.count", "linux-x64");
        Settings floor300 = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(50_000), Optional.empty(),
                4, OptionalInt.of(100), 0, Duration.ofSeconds(30), Duration.ofSeconds(300), 0L, Set.of());
        Policy policy300 = new Policy("a".repeat(64), Set.of(key), Map.of(key, floor300),
                Set.of("scenario"), Duration.ofMinutes(1), 4);
        IllegalArgumentException infeasible = assertThrows(IllegalArgumentException.class,
                () -> ReleasePlan.resolve(policy300, defaultSettings(), Map.of(),
                        Map.of(key, Map.of("parallelism", "4", "ratePerSecond", "100", "deadline", "PT300S")),
                        Map.of()));
        assertTrue(infeasible.getMessage().contains("PLAN_RANGE"));

        Settings floor510 = new Settings(
                Mode.COUNT, Level.NORMAL, OptionalLong.of(50_000), Optional.empty(),
                4, OptionalInt.of(100), 0, Duration.ofSeconds(30), Duration.ofSeconds(510), 0L, Set.of());
        Policy policy510 = new Policy("a".repeat(64), Set.of(key), Map.of(key, floor510),
                Set.of("scenario"), Duration.ofMinutes(1), 4);
        ReleasePlan ok = ReleasePlan.resolve(policy510, defaultSettings(), Map.of(),
                Map.of(key, Map.of("parallelism", "4", "ratePerSecond", "100", "deadline", "PT510S")),
                Map.of());
        assertEquals(OptionalLong.of(50_000), ok.scenarios().get(0).effective().iterations());
        assertEquals("defaults/level", ok.scenarios().get(0).origins().get("iterations"));

        // Negative, overflow, unknown setting, and weakened floor all rejected.
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy510, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "-1")), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy510, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "99999999999999999999")), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy510, defaultSettings(), Map.of(), Map.of(key, Map.of("unknownKey", "1")), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                policy510, defaultSettings(), Map.of(),
                Map.of(key, Map.of("iterations", "49999", "parallelism", "4", "ratePerSecond", "100", "deadline", "PT510S")),
                Map.of()));
    }

    /** Verifies R21: exact canonical policy bytes, SHA-256, floor check, and strict JSON rejections. */
    @Test
    void verifiesR21GoldenPolicyVectorAndStrictJsonDecoders() throws IOException {
        assertEquals(R21_POLICY_SHA, CanonicalDigest.sha256Hex(R21_POLICY_JSON));
        Policy decoded = V1Codec.parsePolicyPayload(R21_POLICY_JSON.getBytes(StandardCharsets.UTF_8));
        assertEquals(R21_POLICY_SHA, decoded.digest());
        assertTrue(FloorValidator.matchesCanonicalDigest(decoded));
        assertEquals(R21_POLICY_JSON, CanonicalDigest.canonicalPolicyJson(decoded));

        ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
        ReleasePlan plan8 = ReleasePlan.resolve(
                decoded, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "8")), Map.of());
        assertEquals(OptionalLong.of(8), plan8.scenarios().get(0).effective().iterations());

        // Reject lower profile value 7.
        assertThrows(IllegalArgumentException.class, () -> ReleasePlan.resolve(
                decoded, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "7")), Map.of()));

        // Reject missing producer in JSON.
        String noProducer = R21_POLICY_JSON.replace("[\"scenario\"]", "[]");
        assertThrows(IOException.class, () -> V1Codec.parsePolicyPayload(noProducer.getBytes(StandardCharsets.UTF_8)));

        // Reject duplicate JSON key.
        String dupKey = R21_POLICY_JSON.replace("\"maxWorkers\":1}", "\"maxWorkers\":1,\"maxWorkers\":1}");
        assertThrows(IOException.class, () -> V1Codec.parsePolicyPayload(dupKey.getBytes(StandardCharsets.UTF_8)));

        // Reject trailing JSON object.
        String trailing = R21_POLICY_JSON + "{}";
        assertThrows(IOException.class, () -> V1Codec.parsePolicyPayload(trailing.getBytes(StandardCharsets.UTF_8)));

        // Reject exponent integer 8e0.
        String expInt = R21_POLICY_JSON.replace("\"iterations\":8", "\"iterations\":8e0");
        assertThrows(IOException.class, () -> V1Codec.parsePolicyPayload(expInt.getBytes(StandardCharsets.UTF_8)));

        // Reject case-changed required target (mismatch with floors key).
        String wrongCase = R21_POLICY_JSON.replaceFirst("linux-x64", "Linux-x64");
        assertThrows(IOException.class, () -> V1Codec.parsePolicyPayload(wrongCase.getBytes(StandardCharsets.UTF_8)));
    }

    /** Verifies R34: exact plan digest, origins, cleanupRef, worker roots, and attachment snapshot. */
    @Test
    void verifiesR34PlanDigestCleanupRefAndWorkerInputRoots(@TempDir Path tempDir) throws IOException {
        Policy policy = V1Codec.parsePolicyPayload(R21_POLICY_JSON.getBytes(StandardCharsets.UTF_8));
        ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
        ReleasePlan plan = ReleasePlan.resolve(
                policy, defaultSettings(), Map.of(), Map.of(key, Map.of("iterations", "8")), Map.of());

        assertEquals(R34_PLAN_SHA, plan.planDigest());
        Map<String, String> origins = plan.scenarios().get(0).origins();
        assertEquals("defaults", origins.get("mode"));
        assertEquals("defaults", origins.get("level"));
        assertEquals("profile", origins.get("iterations"));
        assertEquals("defaults/absent", origins.get("duration"));
        assertEquals("defaults", origins.get("parallelism"));
        assertEquals("defaults/absent", origins.get("ratePerSecond"));
        assertEquals("defaults", origins.get("tolerancePpm"));
        assertEquals("defaults", origins.get("opTimeout"));
        assertEquals("defaults", origins.get("deadline"));
        assertEquals("defaults", origins.get("seed"));
        assertEquals("defaults", origins.get("resources"));

        // Candidate from Design section 3 + Identity -> exact R34 cleanupRef.
        Path candRoot = Files.createDirectories(tempDir.resolve("cand"));
        Path jar = candRoot.resolve("x/a/1/a-1.jar");
        Files.createDirectories(jar.getParent());
        Files.write(jar, new byte[] {0x61, 0x62, 0x63});
        CandidateSet cs = CandidateSet.manifest(
                "rel1", COMMIT, candRoot, List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA)));
        Identity id = new Identity(
                "rel1", COMMIT, "tag1", "p1", "j1", 1, cs.digest(), policy.digest(), plan.planDigest());
        assertEquals(R34_CLEANUP_REF, CanonicalDigest.cleanupRef(id, key));

        // Absolute empty outputRoot succeeds, captures attachment immutably even if source later mutates.
        Path fixRoot = Files.createDirectories(tempDir.resolve("fixtures"));
        Path outRoot = Files.createDirectories(tempDir.resolve("output-ok"));
        Path attachSrc = Files.writeString(tempDir.resolve("diag.txt"), "immutable-snapshot", StandardCharsets.UTF_8);
        String envSha = "e".repeat(64);
        List<Evidence> collected = new ArrayList<>();
        WorkerInput wi = new WorkerInput(fixRoot, outRoot, envSha, "runner-1.0");
        try (ScenarioRunner runner = ScenarioRunner.create(policy, plan, id, wi, collected::add);
                ReleaseContext ctx = runner.open(key)) {
            ctx.attachEvidence("diag.txt", attachSrc);
            // Mutate source after collection: snapshot inside outputRoot retains original bytes!
            Files.writeString(attachSrc, "tampered-after-collection", StandardCharsets.UTF_8);
            ctx.verifyEach(op -> assertTrue(op.index() >= 0));
        }
        assertEquals(1, collected.size());
        assertEquals(Verdict.PASS, collected.get(0).verdict());
        assertEquals(R34_CLEANUP_REF, collected.get(0).cleanupRef());
        Path scenarioDir = outRoot.resolve(CanonicalDigest.scenarioKeyDigest(key));
        assertEquals("immutable-snapshot",
                Files.readString(scenarioDir.resolve("attachments/diag.txt"), StandardCharsets.UTF_8));
        assertTrue(Files.readString(scenarioDir.resolve("attachments.json"), StandardCharsets.UTF_8)
                .contains(CanonicalDigest.sha256Hex("immutable-snapshot")));

        // Reject prior report in non-empty outputRoot.
        assertThrows(IllegalArgumentException.class,
                () -> ScenarioRunner.create(policy, plan, id, wi, collected::add));

        // Reject symlink outputRoot.
        Path realTarget = Files.createDirectories(tempDir.resolve("real-out"));
        Path symOut = Files.createSymbolicLink(tempDir.resolve("sym-out"), realTarget);
        WorkerInput symInput = new WorkerInput(fixRoot, symOut, envSha, "runner-1.0");
        assertThrows(IllegalArgumentException.class,
                () -> ScenarioRunner.create(policy, plan, id, symInput, collected::add));
    }
}
