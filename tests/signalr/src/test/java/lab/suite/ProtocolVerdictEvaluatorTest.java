package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import lab.bootstrap.JsonStrict;
import lab.runner.LabWorkspaceSupport;
import lab.runner.ProtocolVerdictEvaluator;
import lab.runner.ProtocolVerdictEvaluator.VectorObservation;
import org.junit.jupiter.api.Test;

/** Checks that SR-P12 cannot accept incomplete reads or two equally incorrect decoder reports. */
final class ProtocolVerdictEvaluatorTest {
    /** Creates an isolated fixture for each verdict regression. */
    ProtocolVerdictEvaluatorTest() {}

    /** Unexecuted rows must fail whether they claim success or correctly report being skipped. */
    @Test
    void rejectsSkippedRead() {
        assertRejected("readExecuted", "json", false, false, "ping");
        assertRejected("readExecuted", "json", false, true, "ping");
    }

    /** A decoder can finish execution and still report a failed check. */
    @Test
    void rejectsFailedRead() {
        assertRejected("markedPassed", "json", true, false, "ping");
    }

    /** A vector key cannot substitute for the actual decoder's codec. */
    @Test
    void rejectsRelabeledCodec() {
        assertRejected("codec", "messagepack", true, true, "ping");
    }

    /** A missing fingerprint must not suppress comparison to the reviewed message. */
    @Test
    void rejectsMissingSemantics() {
        assertRejected("semanticFingerprint", "json", true, true, null);
        assertRejected("semanticFingerprint", "json", true, true, "");
    }

    /** Agreement between two decoders cannot override the reviewed vector semantics. */
    @Test
    void rejectsMatchingButIncorrectDecoders() {
        assertRejected("semanticFingerprint", "json", true, true, "close");
    }

    /**
     * Confirms the fixture projects F07 as void and F09 as explicit null and a changed Codec hasResult
     * flag or consumed length changes the verdict even when the Java bytes are still identical.
     *
     * @throws IOException if the frozen vector file cannot be read
     */
    @Test
    @SuppressWarnings("unchecked")
    void checksLiveCompletionShapeAndConsumedOffsetAgainstFrozenFields() throws IOException {
        var fixture = LabWorkspaceSupport.locateKordaRoot().resolve("tests/signalr/vectors/wire-f-cases.json");
        var cases = (List<Map<String, Object>>) JsonStrict.parseObject(Files.readString(fixture)).get("cases");
        String report = """
            {"parsed":true,"consumedBytes":44,"remainingBytes":0,"messageType":"CompletionMessage",
             "message":{"class":"CompletionMessage","type":3,"invocationId":"i","hasResult":true,
                        "result":null,"error":null},"error":null}
            """;
        var f07 = cases.stream().filter(v -> "F07".equals(v.get("caseId"))).findFirst().orElseThrow();
        var f09 = cases.stream().filter(v -> "F09".equals(v.get("caseId")) && "json".equals(v.get("variant")))
            .findFirst().orElseThrow();
        assertEquals("void", ProtocolQualificationSuiteTest.expectedVector(f07).completionKind());
        var expected = ProtocolQualificationSuiteTest.expectedVector(f09);
        assertEquals("null", expected.completionKind());
        String bytes = (String) f09.get("framedHex");
        var clean = ProtocolQualificationSuiteTest.decodedVector("F09::json", "json", bytes,
            JsonStrict.parseObject(report));
        assertTrue(ProtocolVerdictEvaluator.evaluate(List.of(expected), List.of(clean)).passed());
        var absent = ProtocolQualificationSuiteTest.decodedVector("F09::json", "json", bytes,
            JsonStrict.parseObject(report.replace("\"hasResult\":true", "\"hasResult\":false")));
        assertEquals("completionKind", ProtocolVerdictEvaluator.evaluate(List.of(expected), List.of(absent)).field());
        var shortRead = ProtocolQualificationSuiteTest.decodedVector("F09::json", "json", bytes,
            JsonStrict.parseObject(report.replace("44", "43")));
        assertEquals("consumedOffset", ProtocolVerdictEvaluator.evaluate(List.of(expected), List.of(shortRead)).field());
    }

    /**
     * Verifies that a modified pair of Ping observations fails on the first offending key and field.
     *
     * @param field first divergent field
     * @param codec codec reported for the JSON row
     * @param read whether the JSON read ran
     * @param passed whether the JSON read reported success
     * @param fingerprint shared observed semantics for both decoders
     */
    private static void assertRejected(String field, String codec, boolean read, boolean passed, String fingerprint) {
        var json = new VectorObservation("F12::json", "json", "a".repeat(64), 11,
            "none", List.of(), null, 0, true, true, "ping");
        var pack = new VectorObservation("F12::messagepack", "messagepack", "b".repeat(64), 3,
            "none", List.of(), null, 0, true, true, "ping");
        var actualJson = new VectorObservation(json.key(), codec, json.sha256(), json.consumedOffset(),
            "none", List.of(), null, 0, read, passed, fingerprint);
        var actualPack = new VectorObservation(pack.key(), pack.codec(), pack.sha256(), pack.consumedOffset(),
            "none", List.of(), null, 0, true, true, fingerprint);
        var verdict = ProtocolVerdictEvaluator.evaluate(List.of(json, pack), List.of(actualJson, actualPack));
        assertFalse(verdict.passed(), verdict.toString());
        assertEquals(json.key(), verdict.key());
        assertEquals(field, verdict.field());
    }
}
