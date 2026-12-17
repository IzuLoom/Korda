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

/**
 * Runnable external example demonstrating minimal setup of a protected {@link Policy},
 * {@link ReleasePlan#resolve}, {@link CandidateSet#manifest}, {@link ScenarioRunner},
 * {@link ReleaseGate#evaluate}, and {@link ReportWriter#standard()}.
 */
public final class ReleaseVerificationConsumer {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String POLICY_SHA = "b46ee53bc1e4a67d7b436447481bfc3ebbc2007c387bef9d59d2c6a9db37dddb";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Prevents instantiation of this standalone example application. */
    private ReleaseVerificationConsumer() {}

    /**
     * Executes the minimal release verification walkthrough and asserts a {@link Verdict#PASS}
     * decision with durable JSON and summary outputs.
     *
     * @param args unused command-line arguments
     * @throws IOException if creating temporary workspace or writing reports fails
     */
    public static void main(String[] args) throws IOException {
        Path work = Files.createTempDirectory("korda-rel-example-").toRealPath();
        try {
            ScenarioKey key = new ScenarioKey("bytes.roundtrip", "linux-x64");
            Settings defaults = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.empty(), Optional.empty(),
                    1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
            Settings floor = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.of(8), Optional.empty(),
                    1, OptionalInt.empty(), 0, Duration.ofSeconds(30), Duration.ofMinutes(30), 0L, Set.of());
            Policy policy = new Policy(
                    POLICY_SHA, Set.of(key), Map.of(key, floor), Set.of("scenario"), Duration.ofMinutes(1), 1);

            ReleasePlan plan = ReleasePlan.resolve(
                    policy, defaults, Map.of(), Map.of(key, Map.of("iterations", "8")), Map.of());

            Path candDir = Files.createDirectories(work.resolve("cand"));
            Path artifact = candDir.resolve("x/a/1/a-1.jar");
            Files.createDirectories(artifact.getParent());
            Files.write(artifact, new byte[] {0x61, 0x62, 0x63});
            CandidateSet candidate = CandidateSet.manifest(
                    "rel1", COMMIT, candDir, List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA)));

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
                    long parsed = Long.parseLong(Long.toString(op.seed()));
                    if (parsed != op.seed()) {
                        throw new AssertionError("Seed round-trip mismatch");
                    }
                });
            }

            Decision decision = ReleaseGate.evaluate(
                    policy, plan, candidate, Set.of(id), evidence, evidence.get(0).end().plusSeconds(1));
            if (decision.verdict() != Verdict.PASS) {
                throw new IllegalStateException("Example expected PASS, got " + decision.verdict());
            }

            Path reports = Files.createDirectories(work.resolve("reports"));
            ReportWriter.standard().writeJson(reports.resolve("decision.json"), decision, evidence);
            ReportWriter.standard().writeSummary(reports.resolve("summary.txt"), decision, evidence);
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
