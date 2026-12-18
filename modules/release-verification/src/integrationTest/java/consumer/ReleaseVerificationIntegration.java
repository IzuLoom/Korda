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
 * External acceptance integration application exercising multi-target, multi-producer matrix
 * verification, negative controls (missing cell, stale observation, forged XML, sticky prior
 * failure), and durable JSON/XML/summary generation against the sealed candidate JAR.
 */
public final class ReleaseVerificationIntegration {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Prevents instantiation of this integration test entry point. */
    private ReleaseVerificationIntegration() {}

    /**
     * Runs the complete multi-producer acceptance closure and verifies PASS, INCOMPLETE, and FAIL
     * adjudication semantics.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("korda-rel-integration-").toRealPath();
        try {
            ScenarioKey linuxKey = new ScenarioKey("suite.core", "linux-x64");
            ScenarioKey macKey = new ScenarioKey("suite.core", "macos-arm64");
            Settings floor = new Settings(
                    Mode.COUNT, Level.NORMAL, OptionalLong.of(16), Optional.empty(),
                    2, OptionalInt.empty(), 0, Duration.ofSeconds(10), Duration.ofMinutes(5), 7L, Set.of());
            // SHA-256 of the independently encoded, sorted two-target policy payload.
            String policyDigest = "011fa201a767507b2d676bd4619b81560b276a847428d127da8e63084f42e218";
            Policy policy = new Policy(
                    policyDigest,
                    Set.of(linuxKey, macKey),
                    Map.of(linuxKey, floor, macKey, floor),
                    Set.of("scenario", "junit", "jmh"),
                    Duration.ofSeconds(60),
                    4);
            ReleasePlan plan = ReleasePlan.resolve(policy, floor, Map.of(), Map.of(), Map.of());

            Path candDir = Files.createDirectories(work.resolve("cand"));
            Path jar = candDir.resolve("io/github/izuloom/korda/app/1.0.0/app-1.0.0.jar");
            Files.createDirectories(jar.getParent());
            Files.write(jar, new byte[] {0x61, 0x62, 0x63});
            CandidateSet set = CandidateSet.manifest(
                    "rel-int-1", COMMIT, candDir,
                    List.of(new FileEntry("io/github/izuloom/korda/app/1.0.0/app-1.0.0.jar",
                            "io.github.izuloom.korda:app:1.0.0", "", 3L, ABC_SHA)));

            Identity linuxId = new Identity(
                    "rel-int-1", COMMIT, "v1.0.0", "pipe-1", "job-linux", 1,
                    set.digest(), policy.digest(), plan.planDigest());
            Identity macId = new Identity(
                    "rel-int-1", COMMIT, "v1.0.0", "pipe-1", "job-mac", 1,
                    set.digest(), policy.digest(), plan.planDigest());
            Set<Identity> roster = Set.of(linuxId, macId);

            // 1. Run scenario producer for both targets.
            List<Evidence> all = new ArrayList<>();
            Path fixDir = Files.createDirectories(work.resolve("fix"));
            try (ScenarioRunner runner = ScenarioRunner.create(
                    policy, plan, linuxId,
                    new WorkerInput(fixDir, Files.createDirectories(work.resolve("out-linux")), "e".repeat(64), "int-1.0"),
                    all::add);
                    ReleaseContext ctx = runner.open(linuxKey)) {
                ctx.verifyEach(op -> ctx.observe("work", op.index(), "ops"));
            }
            try (ScenarioRunner runner = ScenarioRunner.create(
                    policy, plan, macId,
                    new WorkerInput(fixDir, Files.createDirectories(work.resolve("out-mac")), "e".repeat(64), "int-1.0"),
                    all::add);
                    ReleaseContext ctx = runner.open(macKey)) {
                ctx.verifyEach(op -> ctx.observe("work", op.index(), "ops"));
            }

            // 2. Ingest JUnit XML and JMH JSON external reports for both targets.
            Instant end = all.get(0).end();
            Instant start = end.minusSeconds(2);
            Path xmlFile = Files.writeString(work.resolve("junit.xml"),
                    "<testsuite name=\"s\" tests=\"1\" failures=\"0\"><testcase classname=\"c\" name=\"m\"/></testsuite>",
                    StandardCharsets.UTF_8);
            String xmlSha = sha256(Files.readAllBytes(xmlFile));
            Path jmhFile = Files.writeString(work.resolve("jmh.json"),
                    "[{\"benchmark\":\"bench\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":1.25,\"scoreUnit\":\"ms/op\"}}]",
                    StandardCharsets.UTF_8);
            String jmhSha = sha256(Files.readAllBytes(jmhFile));

            for (Map.Entry<ScenarioKey, Identity> pair : Map.of(linuxKey, linuxId, macKey, macId).entrySet()) {
                ReportFacts xFacts = new ReportFacts(
                        pair.getKey(), "junit-6.1.3", start, end, 0, xmlSha, "e".repeat(64), "cl-x");
                all.add(EvidenceReader.junitXml(xFacts, Set.of("[\"s\",\"c\",\"m\"]"))
                        .read(xmlFile, pair.getValue(), "junit", "junit-xml/1"));

                ReportFacts jFacts = new ReportFacts(
                        pair.getKey(), "jmh-1.37", start, end, 0, jmhSha, "e".repeat(64), "cl-j");
                all.add(EvidenceReader.jmh(
                        jFacts, "bench", Map.of(), "avgt", "ms/op", new BigDecimal("2.0"), Direction.LOWER)
                        .read(jmhFile, pair.getValue(), "jmh", "jmh-json/1"));
            }

            // 3. Complete fresh matrix passes; omitting a cell yields INCOMPLETE; expired yields INCOMPLETE; forged XML yields FAIL.
            Decision pass = ReleaseGate.evaluate(policy, plan, set, roster, all, end.plusSeconds(30));
            require(pass.verdict() == Verdict.PASS && pass.findings().isEmpty(), "Expected clean PASS");

            Policy altered = new Policy(policy.digest(), policy.required(), policy.floors(),
                    policy.requiredProducers(), Duration.ofHours(1), policy.maxWorkers());
            Decision changed = ReleaseGate.evaluate(altered, plan, set, roster, all, end.plusSeconds(61));
            require(changed.verdict() == Verdict.FAIL
                    && changed.findings().stream().anyMatch(f -> f.code().equals("PAYLOAD_CHANGED")),
                    "A worker cannot extend the approved evidence lifetime");

            Decision incompleteMissing = ReleaseGate.evaluate(
                    policy, plan, set, roster, all.subList(0, all.size() - 1), end.plusSeconds(30));
            require(incompleteMissing.verdict() == Verdict.INCOMPLETE, "Expected INCOMPLETE on missing cell");

            Decision incompleteStale = ReleaseGate.evaluate(policy, plan, set, roster, all, end.plusSeconds(61));
            require(incompleteStale.verdict() == Verdict.INCOMPLETE, "Expected INCOMPLETE on expired evidence");

            Path forgedXml = Files.writeString(work.resolve("forged.xml"),
                    "<testsuite name=\"s\" tests=\"1\" failures=\"0\"><testcase classname=\"c\" name=\"m\"><failure/></testcase></testsuite>",
                    StandardCharsets.UTF_8);
            ReportFacts forgedFacts = new ReportFacts(
                    linuxKey, "junit-6.1.3", start, end, 0, sha256(Files.readAllBytes(forgedXml)), "e".repeat(64), "cl-f");
            Evidence forgedEv = EvidenceReader.junitXml(forgedFacts, Set.of("[\"s\",\"c\",\"m\"]"))
                    .read(forgedXml, linuxId, "junit", "junit-xml/1");
            List<Evidence> failedMatrix = new ArrayList<>(all.subList(0, all.size() - 1));
            failedMatrix.add(forgedEv);
            Decision fail = ReleaseGate.evaluate(policy, plan, set, roster, failedMatrix, end.plusSeconds(30));
            require(fail.verdict() == Verdict.FAIL, "Expected FAIL overriding INCOMPLETE");

            // 4. Write all three durable reports atomically.
            Path outDir = Files.createDirectories(work.resolve("reports"));
            ReportWriter writer = ReportWriter.standard();
            writer.writeJson(outDir.resolve("pass.json"), pass, all);
            writer.writeJUnitXml(outDir.resolve("pass.xml"), pass, all);
            writer.writeSummary(outDir.resolve("pass.txt"), pass, all);
            writer.writeJUnitXml(outDir.resolve("fail.xml"), fail, failedMatrix);
            require(Files.readString(outDir.resolve("fail.xml"), StandardCharsets.UTF_8).contains("name=\"gate\""),
                    "Blocked XML report must include explicit failing gate case");

            System.out.println("RELEASE_VERIFICATION_INTEGRATION_OK:" + pass.evidenceDigest());
        } finally {
            try (var stream = Files.walk(work)) {
                stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of integration scratch directory.
                    }
                });
            }
        }
    }

    /**
     * Computes lowercase hex SHA-256 of raw bytes.
     *
     * @param bytes raw bytes
     * @return lowercase 64-hex SHA-256 string
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Asserts an integration condition, throwing {@link IllegalStateException} on violation.
     *
     * @param condition invariant to verify
     * @param message failure message
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
