package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleaseGate;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.ReportWriter;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.WorkerInput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Runnable external example demonstrating minimal setup of a protected {@link Policy},
 * {@link ReleasePlan#resolve}, {@link CandidateSet#manifest}, {@link ScenarioRunner},
 * {@link ReleaseGate#evaluate}, and {@link ReportWriter#standard()}.
 * The target name, environment digest and three-byte candidate are synthetic. Production
 * evidence must identify the actual host, authenticated policy and tested candidate.
 */
public final class ReleaseVerificationConsumer {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    // A real controller supplies these approved bytes independently of the worker.
    private static final String APPROVED_POLICY = """
            {"required":[{"id":"bytes.roundtrip","target":"linux-x64"}],\
            "floors":[{"key":{"id":"bytes.roundtrip","target":"linux-x64"},\
            "value":{"mode":"COUNT","level":"NORMAL","iterations":8,"parallelism":1,\
            "tolerancePpm":0,"opTimeout":"PT30S","deadline":"PT30M","seed":0,"resources":[]}}],\
            "requiredProducers":["scenario"],"maxAge":"PT1M","maxWorkers":1}""";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Prevents instantiation of this standalone example application. */
    private ReleaseVerificationConsumer() {}

    /**
     * Executes the minimal release verification walkthrough and asserts a {@link Verdict#PASS}
     * decision with JSON and summary outputs in a temporary directory.
     *
     * @param args unused command-line arguments
     * @throws IOException if creating temporary workspace or writing reports fails
     * @throws NoSuchAlgorithmException if the runtime has no SHA-256 provider
     */
    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        Path work = Files.createTempDirectory("korda-rel-example-").toRealPath();
        try {
            ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
            Settings defaults = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(),
                    1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
            Settings floor = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.of(8), Optional.empty(),
                    1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
            String policyDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(APPROVED_POLICY.getBytes(StandardCharsets.UTF_8)));
            Policy policy = new Policy(
                    policyDigest, Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(1), 1);

            ReleasePlan plan = ReleasePlan.resolve(
                    policy, defaults, Map.of(), Map.of(key, Map.of("iterations", "8")), Map.of());

            Path candDir = Files.createDirectories(work.resolve("cand"));
            Path artifact = candDir.resolve("x/a/1/a-1.txt");
            Files.createDirectories(artifact.getParent());
            Files.write(artifact, new byte[] {0x61, 0x62, 0x63});
            CandidateSet candidate = CandidateSet.manifest(
                    "rel1", COMMIT, candDir, List.of(new FileEntry("x/a/1/a-1.txt", "x:a:1", "", 3L, ABC_SHA)));

            Identity id = new Identity(
                    "rel1", COMMIT, "tag1", "p1", "j1", 1, candidate.digest(), policy.digest(), plan.planDigest());
            List<Evidence> evidence = new ArrayList<>();
            try (ScenarioRunner runner = ScenarioRunner.create(
                    policy,
                    plan,
                    id,
                    new WorkerInput(
                            Files.createDirectories(work.resolve("fix")),
                            Files.createDirectories(work.resolve("out")),
                            "e".repeat(64),
                            "example-1.0"),
                    evidence::add);
                    ReleaseContext ctx = runner.open(key)) {
                ctx.verifyEach(op -> {
                    if (!"abc".equals(Files.readString(artifact, StandardCharsets.UTF_8))) {
                        throw new AssertionError("Candidate round-trip mismatch");
                    }
                });
            }

            Decision decision = ReleaseGate.evaluate(
                    policy, plan, candidate, Set.of(id), evidence, java.time.Instant.now());
            if (decision.verdict() != Verdict.PASS) {
                throw new IllegalStateException("Example expected PASS, got " + decision.verdict());
            }

            Path reports = Files.createDirectories(work.resolve("reports"));
            ReportWriter.standard().writeJson(reports.resolve("decision.json"), decision, evidence);
            ReportWriter.standard().writeSummary(reports.resolve("summary.txt"), decision, evidence);
            Decision missing = ReleaseGate.evaluate(policy, plan, candidate, Set.of(id), List.of(), java.time.Instant.now());
            if (missing.verdict() != Verdict.INCOMPLETE) {
                throw new IllegalStateException("Missing evidence must block promotion");
            }
            System.out.println("RELEASE_VERIFICATION_EXAMPLE_OK:" + decision.verdict());
        } finally {
            try (var stream = Files.walk(work)) {
                stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of example scratch directory.
                    }
                });
            }
        }
    }
}
