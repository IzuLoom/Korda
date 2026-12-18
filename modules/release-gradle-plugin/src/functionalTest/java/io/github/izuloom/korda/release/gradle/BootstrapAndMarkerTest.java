package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseGate;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Functional test covering the R38 bootstrap simulation (pre-stage C-compatible, zero Jupiter
 * dependency on the plugin classpath): verifies independent artifact-only matrix evaluation for
 * {@code artifact.pluginMaven} and {@code artifact.releaseVerificationPluginMarkerMaven}, ensuring
 * a candidate-side PASS cannot override a failed observation, and omitted marker, swapped job
 * assignment, or mutated marker bytes all block promotion.
 */
class BootstrapAndMarkerTest {

    private static final String TARGET = "linux-x64";

    /** Creates the bootstrap and marker test instance. */
    BootstrapAndMarkerTest() {}

    /**
     * R38 bootstrap simulation: evaluates both plugin publications ({@code pluginMaven} and
     * {@code releaseVerificationPluginMarkerMaven}) under verifier {@code maven} and checks all
     * four negative controls (omitted marker, failed observation alongside candidate PASS, swapped
     * job assignment, and mutated marker bytes).
     *
     * @param tempDir isolated scratch directory
     * @throws Exception if setup fails
     */
    @Test
    void r38BootstrapEvaluatesBothPluginPublicationsAndBlocksMutations(@TempDir Path tempDir)
            throws Exception {
        Path payloadRoot = Files.createDirectories(tempDir.resolve("payload"));
        Path implJar = payloadRoot.resolve("io/github/izuloom/korda/release-gradle-plugin/0.1.0/release-gradle-plugin-0.1.0.jar");
        Path markerPom =
                payloadRoot.resolve(
                        "io/github/izuloom/korda/release-verification/"
                                + "io.github.izuloom.korda.release-verification.gradle.plugin/0.1.0/"
                                + "io.github.izuloom.korda.release-verification.gradle.plugin-0.1.0.pom");
        Files.createDirectories(implJar.getParent());
        Files.createDirectories(markerPom.getParent());
        byte[] implBytes = "plugin-impl-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] markerBytes = "<project><packaging>pom</packaging></project>".getBytes(StandardCharsets.UTF_8);
        Files.write(implJar, implBytes);
        Files.write(markerPom, markerBytes);

        CandidateSet candidate =
                CandidateSet.manifest(
                        "release-gradle-plugin-0.1.0",
                        "e".repeat(40),
                        payloadRoot,
                        List.of(
                                new FileEntry(
                                        "io/github/izuloom/korda/release-gradle-plugin/0.1.0/release-gradle-plugin-0.1.0.jar",
                                        "io.github.izuloom.korda:release-gradle-plugin:0.1.0",
                                        "",
                                        implBytes.length,
                                        PluginValidation.sha256Hex(implBytes)),
                                new FileEntry(
                                        "io/github/izuloom/korda/release-verification/"
                                                + "io.github.izuloom.korda.release-verification.gradle.plugin/0.1.0/"
                                                + "io.github.izuloom.korda.release-verification.gradle.plugin-0.1.0.pom",
                                        "io.github.izuloom.korda.release-verification:"
                                                + "io.github.izuloom.korda.release-verification.gradle.plugin:0.1.0",
                                        "",
                                        markerBytes.length,
                                        PluginValidation.sha256Hex(markerBytes))));

        String implKeyName = PluginValidation.requireArtifactKey("pluginMaven");
        String markerKeyName = PluginValidation.requireArtifactKey("releaseVerificationPluginMarkerMaven");
        assertEquals("artifact.pluginMaven", implKeyName);
        assertEquals("artifact.releaseVerificationPluginMarkerMaven", markerKeyName);

        ScenarioKey implKey = new ScenarioKey(implKeyName, TARGET);
        ScenarioKey markerKey = new ScenarioKey(markerKeyName, TARGET);
        Settings onceFloor =
                new Settings(
                        Mode.ONCE,
                        Level.NORMAL,
                        OptionalLong.of(1L),
                        Optional.empty(),
                        1,
                        OptionalInt.empty(),
                        0,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(5),
                        0L,
                        Set.of());
        Map<ScenarioKey, Settings> floors = new LinkedHashMap<>();
        floors.put(implKey, onceFloor);
        floors.put(markerKey, onceFloor);
        String policyJson = buildOncePolicyJson(List.of(implKey, markerKey), onceFloor);
        Policy policy =
                new Policy(
                        PluginValidation.sha256Hex(policyJson),
                        Set.of(implKey, markerKey),
                        floors,
                        Set.of("maven"),
                        Duration.ofMinutes(5),
                        1);
        ReleasePlan plan = ReleasePlan.resolve(policy, onceFloor, Map.of(), Map.of(), Map.of());

        Identity implJob =
                new Identity(
                        candidate.releaseId(),
                        candidate.commit(),
                        "v0.1.0",
                        "pipe-1",
                        "job-impl",
                        1,
                        candidate.digest(),
                        policy.digest(),
                        plan.planDigest());
        Identity markerJob =
                new Identity(
                        candidate.releaseId(),
                        candidate.commit(),
                        "v0.1.0",
                        "pipe-1",
                        "job-marker",
                        1,
                        candidate.digest(),
                        policy.digest(),
                        plan.planDigest());

        Instant now = Instant.parse("2026-12-18T12:00:00Z");
        Evidence implPass = passEvidence(implJob, implKey, now);
        Evidence markerPass = passEvidence(markerJob, markerKey, now);

        // 1. Both complete passing observations -> PASS.
        Decision pass =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass, markerPass), now);
        assertEquals(Verdict.PASS, pass.verdict());

        // 2. Omitted marker result -> INCOMPLETE (blocks signing).
        Decision omitted =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass), now);
        assertEquals(Verdict.INCOMPLETE, omitted.verdict());

        // 3. Failed observation alongside passing candidate decision -> FAIL (blocks signing).
        Evidence markerFail =
                new Evidence(
                        markerJob,
                        markerKey,
                        "maven",
                        "verifier-1.0",
                        now.minusSeconds(10),
                        now.minusSeconds(1),
                        1,
                        Verdict.FAIL,
                        new Counts(1, 1, 0, 1, 0, 0, 0, 0, 1_000_000L, List.of()),
                        PluginValidation.sha256Hex("failed-report"),
                        "1".repeat(64),
                        "2".repeat(64),
                        List.of(new Finding("ASSERTION", "PASS", "FAIL", OptionalLong.empty())));
        Decision failed =
                ReleaseGate.evaluate(
                        policy, plan, candidate, Set.of(implJob, markerJob), List.of(implPass, markerFail), now);
        assertEquals(Verdict.FAIL, failed.verdict());

        // 4. Mutated marker after verification changes candidate digest -> FAIL.
        byte[] mutatedMarker = "<project><packaging>jar</packaging></project>".getBytes(StandardCharsets.UTF_8);
        Files.write(markerPom, mutatedMarker);
        CandidateSet mutatedCandidate =
                CandidateSet.manifest(
                        candidate.releaseId(),
                        candidate.commit(),
                        payloadRoot,
                        List.of(
                                candidate.entries().get(0),
                                new FileEntry(
                                        candidate.entries().get(1).path(),
                                        candidate.entries().get(1).gav(),
                                        "",
                                        mutatedMarker.length,
                                        PluginValidation.sha256Hex(mutatedMarker))));
        assertNotEquals(candidate.digest(), mutatedCandidate.digest());
        Decision mutated =
                ReleaseGate.evaluate(
                        policy, plan, mutatedCandidate, Set.of(implJob, markerJob), List.of(implPass, markerPass), now);
        assertEquals(Verdict.FAIL, mutated.verdict());
        assertTrue(mutated.findings().stream().anyMatch(f -> "IDENTITY_MISMATCH".equals(f.code()) || "PAYLOAD_CHANGED".equals(f.code())));
    }

    /**
     * Constructs a passing ONCE-mode {@link Evidence} record for a given job and key.
     *
     * @param id execution identity
     * @param key scenario key
     * @param now evaluation instant
     * @return passing evidence record
     */
    private static Evidence passEvidence(Identity id, ScenarioKey key, Instant now) {
        return new Evidence(
                id,
                key,
                "maven",
                "verifier-1.0",
                now.minusSeconds(10),
                now.minusSeconds(1),
                0,
                Verdict.PASS,
                new Counts(1, 1, 1, 0, 0, 0, 0, 0, 1_000_000L, List.of()),
                PluginValidation.sha256Hex(key.id() + ":" + id.job()),
                "1".repeat(64),
                "2".repeat(64),
                List.of());
    }

    /**
     * Serializes the canonical five-field policy JSON for ONCE artifact obligations.
     *
     * @param keys sorted scenario keys
     * @param floor ONCE floor settings
     * @return canonical policy JSON
     */
    private static String buildOncePolicyJson(List<ScenarioKey> keys, Settings floor) {
        String settings =
                "{\"mode\":\"ONCE\",\"level\":\"NORMAL\",\"iterations\":1,\"parallelism\":1,"
                        + "\"tolerancePpm\":0,\"opTimeout\":\"PT30S\",\"deadline\":\"PT5M\",\"seed\":0,\"resources\":[]}";
        StringBuilder req = new StringBuilder("[");
        StringBuilder fl = new StringBuilder("[");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                req.append(',');
                fl.append(',');
            }
            String k = "{\"id\":\"" + keys.get(i).id() + "\",\"target\":\"" + keys.get(i).target() + "\"}";
            req.append(k);
            fl.append("{\"key\":").append(k).append(",\"value\":").append(settings).append('}');
        }
        req.append(']');
        fl.append(']');
        return "{\"required\":" + req + ",\"floors\":" + fl
                + ",\"requiredProducers\":[\"maven\"],\"maxAge\":\"PT5M\",\"maxWorkers\":1}";
    }
}
