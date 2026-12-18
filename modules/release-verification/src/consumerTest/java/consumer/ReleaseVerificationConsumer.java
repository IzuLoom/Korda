package consumer;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Direction;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceReader;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.ReleaseGate;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Replay;
import io.github.izuloom.korda.release.ReportFacts;
import io.github.izuloom.korda.release.ReportWriter;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.ScenarioRunner;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.WorkerInput;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Standalone external Java 21 consumer and GraalVM Native Image probe exercising the public
 * {@code io.github.izuloom.korda.release} API end-to-end (plan resolution, candidate manifest
 * sealing, deterministic scenario execution, replay, JUnit XML/JMH/Korda readers, release gate
 * adjudication, and atomic report writing).
 */
public final class ReleaseVerificationConsumer {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String POLICY_SHA = "b46ee53bc1e4a67d7b436447481bfc3ebbc2007c387bef9d59d2c6a9db37dddb";
    private static final String PLAN_SHA = "271acffc8927137d74d07e2f00fb7ba9addf1fbfc21ebab1a6512ada273d56a0";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String CAND_SHA = "3863eda2cf47a5dbbfb759e4a405c606ae0828eac21bac2d31d4e80d1e86129a";
    private static final String CLEANUP_SHA = "4f6805b57a5465ea61ff3dd23e285133b5556e9c1188068a8990d9ccdb5dddbf";

    /** Prevents instantiation of this command-line consumer probe. */
    private ReleaseVerificationConsumer() {}

    /**
     * Runs the complete public API verification flow in a private temporary directory and verifies
     * all golden digests, XML/JSON codecs, and gate verdicts.
     *
     * @param args unused command-line arguments
     * @throws Exception if any verification assertion or I/O operation fails
     */
    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("korda-rel-consumer-").toRealPath();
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
            require(PLAN_SHA.equals(plan.planDigest()), "Plan digest mismatch: " + plan.planDigest());

            // Seal candidate manifest from real payload bytes 'abc'.
            Path candRoot = Files.createDirectories(work.resolve("candidate"));
            Path jar = candRoot.resolve("x/a/1/a-1.jar");
            Files.createDirectories(jar.getParent());
            Files.write(jar, new byte[] {0x61, 0x62, 0x63});
            CandidateSet set = CandidateSet.manifest(
                    "rel1", COMMIT, candRoot, List.of(new FileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, ABC_SHA)));
            require(CAND_SHA.equals(set.digest()), "Candidate digest mismatch: " + set.digest());

            // Execute scenario via ScenarioRunner + ReleaseContext.
            Identity id = new Identity(
                    "rel1", COMMIT, "tag1", "p1", "j1", 1, set.digest(), policy.digest(), plan.planDigest());
            Path fixRoot = Files.createDirectories(work.resolve("fixtures"));
            Path outRoot = Files.createDirectories(work.resolve("out"));
            Path noteFile = Files.writeString(work.resolve("note.txt"), "consumer-attachment", StandardCharsets.UTF_8);
            String envSha = "e".repeat(64);
            List<Evidence> collected = new ArrayList<>();
            try (ScenarioRunner runner = ScenarioRunner.create(
                    policy, plan, id, new WorkerInput(fixRoot, outRoot, envSha, "consumer-1.0"), collected::add);
                    ReleaseContext ctx = runner.open(key)) {
                ctx.attachEvidence("note.txt", noteFile);
                ctx.verifyEach(op -> {
                    ctx.observe("op.bytes", 3L, "bytes");
                    if (op.index() == 0L) {
                        require(op.seed() == -8222312744659368422L, "Unexpected seed for index 0");
                    }
                });
            }
            require(collected.size() == 1, "Expected 1 evidence record");
            Evidence ev = collected.get(0);
            require(ev.verdict() == Verdict.PASS, "Expected PASS evidence");
            require(CLEANUP_SHA.equals(ev.cleanupRef()), "Cleanup ref mismatch: " + ev.cleanupRef());

            // Exercise Replay with verified fixture under fixtureRoot.
            Path fixPayload = Files.writeString(fixRoot.resolve("case0.bin"), "abc", StandardCharsets.UTF_8);
            Path replayOut = Files.createDirectories(work.resolve("replay-out"));
            List<Evidence> replayEvs = new ArrayList<>();
            try (ScenarioRunner runner = ScenarioRunner.create(
                    policy, plan, id, new WorkerInput(fixRoot, replayOut, envSha, "consumer-1.0"), replayEvs::add);
                    ReleaseContext ctx = runner.open(key)) {
                ctx.replay(List.of(new Replay(0L, "case0.bin", ABC_SHA, Duration.ZERO)),
                        op -> require(op.seed() == -8222312744659368422L, "Replay seed mismatch"));
            }
            require(replayEvs.size() == 1 && replayEvs.get(0).verdict() == Verdict.PASS, "Replay failed");

            // Evaluate gate and write JSON, JUnit XML, and summary atomically.
            Decision decision = ReleaseGate.evaluate(
                    policy, plan, set, Set.of(id), collected, ev.end().plusSeconds(10));
            require(decision.verdict() == Verdict.PASS, "Expected PASS gate decision");
            require(ReleaseGate.evaluate(policy, plan, set, Set.of(id), replayEvs,
                    replayEvs.get(0).end()).verdict() == Verdict.FAIL,
                    "A successful one-operation replay must not qualify the eight-operation plan");
            Policy changed = new Policy(policy.digest(), policy.required(), policy.floors(),
                    policy.requiredProducers(), Duration.ofHours(1), policy.maxWorkers());
            require(ReleaseGate.evaluate(changed, plan, set, Set.of(id), collected,
                    ev.end()).verdict() == Verdict.FAIL, "Changed policy accepted");
            Path rejected = Files.createDirectory(work.resolve("untrusted"));
            try (ScenarioRunner accepted = ScenarioRunner.create(changed, plan, id,
                    new WorkerInput(fixRoot, rejected, envSha, "consumer-1.0"), collected::add)) {
                throw new AssertionError(accepted.getClass().getName() + " accepted a stale policy digest");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("digest"), "Unexpected runner rejection");
            }

            Path reports = Files.createDirectories(work.resolve("reports"));
            Path jsonReport = reports.resolve("decision.json");
            Path xmlReport = reports.resolve("decision.xml");
            Path sumReport = reports.resolve("decision.txt");
            ReportWriter writer = ReportWriter.standard();
            writer.writeJson(jsonReport, decision, collected);
            writer.writeJUnitXml(xmlReport, decision, collected);
            writer.writeSummary(sumReport, decision, collected);

            // Round-trip via korda-release/1 reader, plus exercise junitXml and jmh readers (XML + JSON in Native Image!).
            String jsonSha = sha256(Files.readAllBytes(jsonReport));
            String kordaProducer = "consumer-1.0";
            ReportFacts kordaFacts = new ReportFacts(
                    key, kordaProducer, ev.start(), ev.end(), 0, jsonSha, envSha, CLEANUP_SHA);
            Evidence readBack = EvidenceReader.korda(kordaFacts)
                    .read(jsonReport, id, "scenario", "korda-release/1");
            require(readBack.rawSha256().equals(ev.rawSha256()), "Inner trace hash mismatch on korda-release/1 readback");

            Path xmlInput = Files.writeString(work.resolve("ext-junit.xml"),
                    "<testsuite name=\"s\" tests=\"1\" failures=\"0\"><testcase classname=\"c\" name=\"m\"/></testsuite>",
                    StandardCharsets.UTF_8);
            Instant now = Instant.parse("2026-12-16T12:00:00Z");
            String junitProducer = "junit-1.0";
            ReportFacts xmlFacts = new ReportFacts(
                    key, junitProducer, now.minusSeconds(5), now, 0, sha256(Files.readAllBytes(xmlInput)), envSha, "cl-xml");
            Evidence xmlEv = EvidenceReader.junitXml(xmlFacts, Set.of("[\"s\",\"c\",\"m\"]"))
                    .read(xmlInput, id, "junit", "junit-xml/1");
            require(xmlEv.verdict() == Verdict.PASS, "Expected PASS from junit-xml/1 reader");

            Path jmhInput = Files.writeString(work.resolve("ext-jmh.json"),
                    "[{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":2.50,\"scoreUnit\":\"ms/op\"}}]",
                    StandardCharsets.UTF_8);
            ReportFacts jmhFacts = new ReportFacts(
                    key, "jmh-1.0", now.minusSeconds(5), now, 0, sha256(Files.readAllBytes(jmhInput)), envSha, "cl-jmh");
            Evidence jmhEv = EvidenceReader.jmh(
                    jmhFacts, "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                    .read(jmhInput, id, "jmh", "jmh-json/1");
            require(jmhEv.verdict() == Verdict.PASS, "Expected PASS from jmh-json/1 reader");

            System.out.println("RELEASE_VERIFICATION_CONSUMER_OK:" + decision.evidenceDigest());
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Computes lowercase hex SHA-256 of raw bytes.
     *
     * @param bytes raw byte array
     * @return lowercase 64-hex SHA-256 string
     * @throws Exception if SHA-256 provider is unavailable
     */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Fails fast when a verification assertion does not hold.
     *
     * @param condition boolean invariant
     * @param message diagnostic failure description
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    /**
     * Best-effort recursive deletion of the temporary probe directory.
     *
     * @param root temporary directory root
     * @throws IOException if directory traversal fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temp scratch directory.
                }
            });
        }
    }
}
