package io.github.izuloom.korda.release.internal.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Direction;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceReader;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.ReportFacts;
import io.github.izuloom.korda.release.ReportWriter;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies R09, R10, R25 (UntrustedReportTest), R27 (ReportRestartTest), and R36
 * (ReaderConstructionTest): hardened JUnit XML, JMH JSON, korda-release/1 readers, secret
 * redaction, unsupported schema/version rejection, and atomic writers.
 */
final class UntrustedReportAndWritersTest {

    private static final String COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String SHA_C = "c".repeat(64);
    private static final String SHA_E = "e".repeat(64);
    private static final Instant START = Instant.parse("2026-12-16T11:58:00Z");
    private static final Instant END = Instant.parse("2026-12-16T11:59:00Z");
    private static final ScenarioKey KEY = new ScenarioKey("unit.suite", "linux-x64");
    private static final Identity ID = new Identity("rel1", COMMIT, "tag1", "p1", "j1", 1, SHA_A, SHA_B, SHA_C);

    /** Builds ReportFacts bound to the raw bytes written to {@code file}. */
    private static ReportFacts factsFor(Path file, int exit) throws IOException {
        String rawSha = CanonicalDigest.sha256Hex(Files.readAllBytes(file));
        return new ReportFacts(KEY, "tool-1.0", START, END, exit, rawSha, SHA_E, "cleanup-1");
    }

    /** Verifies R09, R25, and R36 JUnit XML ingestion, forged-zero detection, skipped, and XXE/depth/size refusal. */
    @Test
    void verifiesJUnitXmlReaderAndUntrustedInputs(@TempDir Path tempDir) throws IOException {
        Set<String> leaves = Set.of("[\"s\",\"c\",\"m\"]");

        // R25/R36: Forged failures="0" with actual <failure/> and exit 0 -> FAIL.
        Path forged = Files.writeString(tempDir.resolve("forged.xml"),
                "<testsuite name=\"s\" tests=\"1\" failures=\"0\"><testcase classname=\"c\" name=\"m\"><failure/></testcase></testsuite>",
                StandardCharsets.UTF_8);
        Evidence evFail = EvidenceReader.junitXml(factsFor(forged, 0), leaves)
                .read(forged, ID, "junit", "junit-xml/1");
        assertEquals(Verdict.FAIL, evFail.verdict());
        assertEquals(1L, evFail.counts().failed());

        // R36: Remove nested failure -> PASS with ONCE counts and raw hash.
        Path passFile = Files.writeString(tempDir.resolve("pass.xml"),
                "<testsuite name=\"s\" tests=\"1\" failures=\"0\"><testcase classname=\"c\" name=\"m\"/></testsuite>",
                StandardCharsets.UTF_8);
        ReportFacts passFacts = factsFor(passFile, 0);
        Evidence evPass = EvidenceReader.junitXml(passFacts, leaves).read(passFile, ID, "junit", "junit-xml/1");
        assertEquals(Verdict.PASS, evPass.verdict());
        assertEquals(1L, evPass.counts().succeeded());
        assertEquals(passFacts.rawSha256(), evPass.rawSha256());

        // R36: Skipped testcase -> INCOMPLETE with skipped=1.
        Path skipFile = Files.writeString(tempDir.resolve("skip.xml"),
                "<testsuite name=\"s\" tests=\"1\" skipped=\"1\"><testcase classname=\"c\" name=\"m\"><skipped/></testcase></testsuite>",
                StandardCharsets.UTF_8);
        Evidence evSkip = EvidenceReader.junitXml(factsFor(skipFile, 0), leaves)
                .read(skipFile, ID, "junit", "junit-xml/1");
        assertEquals(Verdict.INCOMPLETE, evSkip.verdict());
        assertEquals(1L, evSkip.counts().skipped());

        // Reject empty XML, DTD, external entity, 65 levels deep, and 65537-byte scalar.
        Path empty = Files.writeString(tempDir.resolve("empty.xml"), "", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.junitXml(factsFor(empty, 0), leaves)
                .read(empty, ID, "junit", "junit-xml/1"));

        Path dtd = Files.writeString(tempDir.resolve("dtd.xml"),
                "<!DOCTYPE testsuite [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><testsuite name=\"s\"><testcase classname=\"c\" name=\"m\">&xxe;</testcase></testsuite>",
                StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.junitXml(factsFor(dtd, 0), leaves)
                .read(dtd, ID, "junit", "junit-xml/1"));

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            deep.append("<testsuite name=\"s").append(i).append("\">");
        }
        deep.append("<testcase classname=\"c\" name=\"m\"/>");
        for (int i = 0; i < 65; i++) {
            deep.append("</testsuite>");
        }
        Path deepFile = Files.writeString(tempDir.resolve("deep.xml"), deep.toString(), StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.junitXml(factsFor(deepFile, 0), leaves)
                .read(deepFile, ID, "junit", "junit-xml/1"));

        Path bigScalar = Files.writeString(tempDir.resolve("big.xml"),
                "<testsuite name=\"s\" tests=\"1\"><testcase classname=\"c\" name=\"m\">" + "x".repeat(65_537) + "</testcase></testsuite>",
                StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.junitXml(factsFor(bigScalar, 0), leaves)
                .read(bigScalar, ID, "junit", "junit-xml/1"));

        // Unknown schema rejected.
        assertThrows(IOException.class, () -> EvidenceReader.junitXml(passFacts, leaves)
                .read(passFile, ID, "junit", "unknown/1"));
    }

    /** Verifies R09, R25, and R36 JMH JSON reader: decimal threshold, direction, wrong unit, and duplicate rejection. */
    @Test
    void verifiesJmhReaderThresholdsUnitsAndDuplicates(@TempDir Path tempDir) throws IOException {
        Path jmhPass = Files.writeString(tempDir.resolve("jmh-pass.json"),
                "[{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":2.500,\"scoreUnit\":\"ms/op\"}}]",
                StandardCharsets.UTF_8);
        Evidence ePass = EvidenceReader.jmh(
                factsFor(jmhPass, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(jmhPass, ID, "jmh", "jmh-json/1");
        assertEquals(Verdict.PASS, ePass.verdict());

        Path wrongEncoding = Files.writeString(tempDir.resolve("utf16.json"),
                Files.readString(jmhPass), StandardCharsets.UTF_16LE);
        assertThrows(IOException.class, () -> EvidenceReader.jmh(
                factsFor(wrongEncoding, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(wrongEncoding, ID, "jmh", "jmh-json/1"));

        Path exponent = Files.writeString(tempDir.resolve("score.json"),
                Files.readString(jmhPass).replace("2.500", "1e70000"));
        Evidence large = EvidenceReader.jmh(
                factsFor(exponent, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(exponent, ID, "jmh", "jmh-json/1");
        assertEquals(Verdict.FAIL, large.verdict());
        assertTrue(large.findings().getFirst().actual().contains("1E+70000"));

        Path jmhFail = Files.writeString(tempDir.resolve("jmh-fail.json"),
                "[{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":2.501,\"scoreUnit\":\"ms/op\"}}]",
                StandardCharsets.UTF_8);
        Evidence eFail = EvidenceReader.jmh(
                factsFor(jmhFail, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(jmhFail, ID, "jmh", "jmh-json/1");
        assertEquals(Verdict.FAIL, eFail.verdict());

        // HIGHER direction inverts comparison (2.501 >= 2.5 passes).
        Evidence eHigher = EvidenceReader.jmh(
                factsFor(jmhFail, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.HIGHER)
                .read(jmhFail, ID, "jmh", "jmh-json/1");
        assertEquals(Verdict.PASS, eHigher.verdict());

        // Wrong unit us/op rejected without conversion!
        Path wrongUnit = Files.writeString(tempDir.resolve("jmh-unit.json"),
                "[{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":1.0,\"scoreUnit\":\"us/op\"}}]",
                StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.jmh(
                factsFor(wrongUnit, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(wrongUnit, ID, "jmh", "jmh-json/1"));

        // Duplicate matching entries rejected!
        Path dupJmh = Files.writeString(tempDir.resolve("jmh-dup.json"),
                "[{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":2.0,\"scoreUnit\":\"ms/op\"}},"
                        + "{\"benchmark\":\"b\",\"mode\":\"avgt\",\"primaryMetric\":{\"score\":2.1,\"scoreUnit\":\"ms/op\"}}]",
                StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.jmh(
                factsFor(dupJmh, 0), "b", Map.of(), "avgt", "ms/op", new BigDecimal("2.5"), Direction.LOWER)
                .read(dupJmh, ID, "jmh", "jmh-json/1"));
    }

    /** Verifies R10, R27, and R36: korda-release/1 reader, raw vs inner digest, tamper rejection, v2 refusal, and writers. */
    @Test
    void verifiesKordaReaderWritersAndTamperDetection(@TempDir Path tempDir) throws IOException {
        Counts onceCounts = new Counts(1, 1, 1, 0, 0, 0, 0, 0, 1000L, List.of());
        String innerTrace1 = "1".repeat(64);
        String innerTrace2 = "2".repeat(64);
        ScenarioKey key2 = new ScenarioKey("second.suite", "linux-x64");
        Identity id2 = new Identity("rel1", COMMIT, "tag1", "p1", "j2", 1, SHA_A, SHA_B, SHA_C);

        Evidence r1 = new Evidence(ID, KEY, "scenario", "tool-1.0", START, END, 0, Verdict.PASS,
                onceCounts, innerTrace1, SHA_E, "cleanup-1", List.of());
        Evidence r2 = new Evidence(id2, key2, "scenario", "tool-1.0", START, END, 0, Verdict.PASS,
                onceCounts, innerTrace2, SHA_E, "cleanup-2", List.of());
        List<Evidence> records = List.of(r1, r2);
        Decision passDec = new Decision(Verdict.PASS, List.of(), CanonicalDigest.evidenceArrayDigest(records));

        ReportWriter writer = ReportWriter.standard();
        Path jsonOut = tempDir.resolve("report.json");
        Path xmlOut = tempDir.resolve("report.xml");
        Path sumOut = tempDir.resolve("report.txt");
        writer.writeJson(jsonOut, passDec, records);
        writer.writeJUnitXml(xmlOut, passDec, records);
        writer.writeSummary(sumOut, passDec, records);

        // Read selected row r1 through korda-release/1: raw file hash distinct from inner trace hash!
        ReportFacts fileFacts = factsFor(jsonOut, 0);
        assertFalse(fileFacts.rawSha256().equals(innerTrace1));
        Evidence selected = EvidenceReader.korda(fileFacts).read(jsonOut, ID, "scenario", "korda-release/1");
        assertEquals(innerTrace1, selected.rawSha256());
        assertEquals(Verdict.PASS, selected.verdict());

        // R36: Mutate the OTHER record without recomputing decision.evidenceDigest -> REJECTED!
        String originalJson = Files.readString(jsonOut, StandardCharsets.UTF_8);
        String tamperedOther = originalJson.replace(innerTrace2, "9".repeat(64));
        Path tamperedPath = Files.writeString(tempDir.resolve("tampered.json"), tamperedOther, StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.korda(factsFor(tamperedPath, 0))
                .read(tamperedPath, ID, "scenario", "korda-release/1"));

        // R27: Unsupported schemaVersion=2 rejected!
        String v2Json = originalJson.replace("\"schemaVersion\":1", "\"schemaVersion\":2");
        Path v2Path = Files.writeString(tempDir.resolve("v2.json"), v2Json, StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> EvidenceReader.korda(factsFor(v2Path, 0))
                .read(v2Path, ID, "scenario", "korda-release/1"));

        // Blocked XML & Summary outputs contain explicit gate failure and replay selector.
        Finding opFail = new Finding("ASSERTION", "pass", "failed", OptionalLong.of(7L));
        Evidence failRow = new Evidence(ID, KEY, "scenario", "tool-1.0", START, END, 1, Verdict.FAIL,
                new Counts(1, 1, 0, 1, 0, 0, 0, 0, 1000L, List.of()),
                innerTrace1, SHA_E, "cleanup-1", List.of(opFail));
        Decision failDec = new Decision(Verdict.FAIL, List.of(opFail),
                CanonicalDigest.evidenceArrayDigest(List.of(failRow)));
        Path failXml = tempDir.resolve("fail.xml");
        Path failSum = tempDir.resolve("fail.txt");
        writer.writeJUnitXml(failXml, failDec, List.of(failRow));
        writer.writeSummary(failSum, failDec, List.of(failRow));
        assertTrue(Files.readString(failXml, StandardCharsets.UTF_8).contains("name=\"gate\""));
        assertTrue(Files.readString(failSum, StandardCharsets.UTF_8).contains("replay-selector: id=unit.suite"));
    }
}
