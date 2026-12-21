package lab.suite;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.PrepareRunCli;
import lab.bootstrap.PublicationVersion;
import lab.bootstrap.RunManifest;
import lab.runner.AcceptanceRunVerifier;
import lab.runner.LabWorkspaceSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the final reader reduction independently of the live peer processes. */
final class AcceptanceEvidenceTest {
    /** Creates a fresh fixture for each JUnit invocation. */
    AcceptanceEvidenceTest() {}

    /**
     * Checks that an apparently passing summary cannot erase a missing host or incomplete run.
     * The fixture intentionally has no other readers. Check the exact evidence error, since
     * an unrelated missing receipt must never satisfy this assertion.
     *
     * @param root private directory owned and removed by JUnit
     * @throws IOException if fixture creation or reduction fails
     */
    @Test
    void rejectsIncompleteStressEvidence(@TempDir Path root) throws IOException {
        Path checkout = LabWorkspaceSupport.locateKordaRoot();
        String sha = "a".repeat(40);
        Path repo = Files.createDirectory(root.resolve("repo"));
        Files.writeString(repo.resolve("marker"), "test");
        RunManifest manifest = new RunManifest(1, UUID.randomUUID().toString(), sha,
            RunManifest.EXPECTED_UPSTREAM_SHA, root.resolve("upstream").toString(), PublicationVersion.current().forCommit(sha),
            "repo", RunManifest.inventoryRepository(root),
            new RunManifest.Tools("9.8.1", System.getProperty("java.vendor") + " " + Runtime.version(),
                "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"), 114514L, "b".repeat(64), "c".repeat(64));
        Path run = root.resolve("run.json");
        RunManifest.writeAtomically(run, manifest);
        String attempt = UUID.randomUUID().toString();
        Path file = Files.createDirectories(root.resolve("results/stressTest").resolve(attempt))
            .resolve("stress-evidence.json");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema", 1L);
        report.put("selector", "stressTest");
        report.put("runId", manifest.runId());
        report.put("attemptId", attempt);
        report.put("korda", sha);
        report.put("version", manifest.version());
        report.put("toolsJava", manifest.tools().java());
        report.put("manifestSha256", DigestSets.sha256Hex(run));
        report.put("status", "PASS");
        report.put("skippedCount", 0L);
        report.put("skippedVariants", List.of());
        report.put("partialDiagnostic", false);
        report.put("partial", false);
        report.put("hosts", Map.of("mvc", Map.of("evaluatorPassed", true)));
        Files.writeString(file, JsonStrict.stringify(report));
        var incomplete = AcceptanceRunVerifier.verify(run, checkout);
        assertTrue(incomplete.errors().stream().anyMatch(error -> error.contains("stress-evidence.json")
            && error.contains("hosts")), incomplete.errors()::toString);
        assertFalse(incomplete.verifiedEvidenceDigests().containsKey("stress-evidence.json"));
        var failure = assertThrows(IllegalStateException.class, () -> PrepareRunCli.main(
            new String[] {"verify-run", run.toString(), checkout.toString()}));
        assertTrue(failure.getMessage().contains("stress-evidence.json")
            && failure.getMessage().contains("hosts"), failure::getMessage);
        var context = new LabWorkspaceSupport.AttemptContext(checkout, run, root, file.getParent(),
            "stressTest", attempt, DigestSets.sha256Hex(run), manifest);
        var rejection = assertThrows(IllegalArgumentException.class,
            () -> LabWorkspaceSupport.writeSchema1Receipt(context));
        assertTrue(rejection.getMessage().contains("hosts"), rejection::getMessage);
        assertFalse(Files.exists(file.resolveSibling("receipt.json")));

        for (String key : List.of("version", "toolsJava", "manifestSha256", "attemptId", "skippedCount",
                "skippedVariants", "selector")) {
            Map<String, Object> changed = new LinkedHashMap<>(report);
            changed.remove(key);
            Files.writeString(file, JsonStrict.stringify(changed));
            var invalid = AcceptanceRunVerifier.verify(run, checkout);
            assertTrue(invalid.errors().stream().anyMatch(error -> error.contains("stress-evidence.json")
                && error.contains(key)), () -> key + " missing from " + invalid.errors());
        }
    }
}
