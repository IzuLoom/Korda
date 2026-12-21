package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.PublicationVersion;
import lab.bootstrap.RunManifest;
import lab.bootstrap.StagingVerifier;
import lab.runner.AcceptanceMatrix;
import lab.runner.AcceptanceRunVerifier;
import lab.runner.DifferentialComparator;
import lab.runner.LabWorkspaceSupport;
import lab.runner.ObservationEvent;
import lab.runner.ProtocolVerdictEvaluator;
import lab.runner.StressVerdictEvaluator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Untagged unit test suite exercising the frozen 38-group acceptance matrix ({@code SR-S03} excluded),
 * strict 26-field {@link ObservationEvent} parsing and secret rejection, all 10 {@code SR-P12} protocol
 * mutations, all 10 {@code SR-I12} differential mutations, all 4 {@code SR-C06} stress verifier mutations,
 * and {@code SR-G03} complete-run verifier mutations with clean pass controls.
 */
final class AcceptInventoryAndComparatorTest {
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String CHAL_REF = "0123456789abcdef0123456789abcdef";
    private static final String CHAL_JAVA = "fedcba9876543210fedcba9876543210";
    private static final String RUN_ID = "11111111-1111-4111-8111-111111111111";
    private static final String ATTEMPT_ID = "22222222-2222-4222-8222-222222222222";

    /** Creates the untagged inventory and comparator unit test suite. */
    AcceptInventoryAndComparatorTest() {}

    /**
     * Checks the Plan graph's node inventory, including shared validation owners, the optional
     * native case and an incomplete node set accompanied by an otherwise valid summary.
     *
     * @param tempDir isolated directory for the graph fixtures
     * @throws Exception if the frozen matrix or a graph fixture cannot be read or written
     */
    @Test
    void readsPlanNodesAndRejectsMissingValidationEvenWithACompleteSummary(@TempDir Path tempDir) throws Exception {
        AcceptanceMatrix matrix = AcceptanceMatrix.loadFromCheckout(LabWorkspaceSupport.locateKordaRoot());
        Path graph = tempDir.resolve("implementation-graph.json");
        List<String> cases = new ArrayList<>(AcceptanceMatrix.MANDATORY_GROUP_IDS);
        var nodes = List.of(
            Map.of("id", "SR-BUILD", "validation", List.of("SR-B01", "SR-B02")),
            Map.of("id", "SR-ACCEPT", "validation", cases),
            Map.of("id", "SR-NATIVE", "validation", List.of("SR-S03")));
        Files.writeString(graph, JsonStrict.stringify(Map.of("nodes", nodes)));
        matrix.crossCheckImplementationGraph(graph);

        assertTrue(cases.remove("SR-P12"));
        Files.writeString(graph, JsonStrict.stringify(Map.of(
            "nodes", nodes, "mandatoryValidationIds", AcceptanceMatrix.MANDATORY_GROUP_IDS)));
        var missing = assertThrows(IllegalStateException.class, () -> matrix.crossCheckImplementationGraph(graph));
        assertTrue(missing.getMessage().contains("SR-P12"));
    }

    /**
     * Verifies the frozen matrix declares exactly 38 mandatory groups, marks {@code SR-S03} optional,
     * cross-checks vectors, enforces exact set equality, and validates optional implementation-graph matching.
     *
     * @param tempDir temporary test directory for synthetic graph file
     * @throws Exception if matrix loading or file creation fails
     */
    @Test
    void frozenMatrixCovers38MandatoryGroupsAndExcludesOptionalSrS03(@TempDir Path tempDir) throws Exception {
        Path kordaRoot = LabWorkspaceSupport.locateKordaRoot();
        AcceptanceMatrix matrix = AcceptanceMatrix.loadFromCheckout(kordaRoot);

        assertEquals(38, matrix.mandatoryGroups().size());
        assertEquals(1, matrix.optionalGroups().size());
        assertEquals("SR-S03", matrix.optionalGroups().getFirst().id());
        assertTrue(matrix.optionalGroups().getFirst().optional());
        assertFalse(matrix.mandatoryGroups().stream().anyMatch(g -> "SR-S03".equals(g.id())));
        assertEquals(5, matrix.forcedPairs().size());
        assertEquals(List.of("ServerSentEvents-messagepack"), matrix.negativePairs());
        assertEquals(List.of("mvc", "boot"), matrix.differentialProfiles());
        assertEquals(List.of("/chat", "/anonymous"), matrix.javaOnlyRoutes());
        assertEquals(56, matrix.dotnetSpec().totalCases());
        assertEquals(57, matrix.expectedDotnetSteps().size());
        assertEquals(39, matrix.typescriptSpec().totalCases());
        assertEquals(140, matrix.expectedTypescriptSteps().size());
        assertEquals(23, matrix.expectedRawLiveSteps().size());
        assertEquals(24, matrix.expectedProtocolProbeSteps().size());
        assertEquals(15, matrix.expectedStressPhases().size());

        // Cross-check implementation graph containing all 38 mandatory groups plus optional SR-S03.
        List<String> allWithOptional = new ArrayList<>(AcceptanceMatrix.MANDATORY_GROUP_IDS);
        allWithOptional.add("SR-S03");
        Path graph = tempDir.resolve("implementation-graph.json");
        Files.writeString(graph,
            JsonStrict.stringify(Map.of("tasks", List.of(Map.of("id", "T1", "validation", allWithOptional)))),
            StandardCharsets.UTF_8);
        matrix.crossCheckImplementationGraph(graph);

        // Missing mandatory group must fail cross-check.
        List<String> missingOne = new ArrayList<>(AcceptanceMatrix.MANDATORY_GROUP_IDS);
        missingOne.remove("SR-P12");
        Path badGraph = tempDir.resolve("bad-graph.json");
        Files.writeString(badGraph,
            JsonStrict.stringify(Map.of("mandatoryValidationIds", missingOne)),
            StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> matrix.crossCheckImplementationGraph(badGraph));

        // Exact set equality rejects empty, duplicate, missing, unexpected, and skipped outcomes.
        Set<AcceptanceMatrix.StepKey> expected = Set.of(
            new AcceptanceMatrix.StepKey("SR-I03", "WebSockets-json", "complete"),
            new AcceptanceMatrix.StepKey("SR-I04", "WebSockets-json", "complete"));
        AcceptanceMatrix.requireExactSetEquality("clean", expected, new ArrayList<>(expected));
        assertThrows(IllegalStateException.class,
            () -> AcceptanceMatrix.requireExactSetEquality("empty", expected, List.of()));
        assertThrows(IllegalStateException.class,
            () -> AcceptanceMatrix.requireExactSetEquality("dup", expected, List.of(
                new AcceptanceMatrix.StepKey("SR-I03", "WebSockets-json", "complete"),
                new AcceptanceMatrix.StepKey("SR-I03", "WebSockets-json", "complete"))));
        assertThrows(IllegalStateException.class,
            () -> AcceptanceMatrix.requireNoDuplicatesOrSkips("skip", expected, new ArrayList<>(expected),
                List.of("pass", "skipped")));
    }

    /**
     * Verifies strict 26-field {@link ObservationEvent} parsing rejects duplicate keys, missing fields,
     * unknown fields, coerced scalar types, and unredacted bearer/query/control secrets.
     */
    @Test
    void observationEventRejectsSchemaAndSecretViolations() {
        ObservationEvent clean = sampleEvent("kestrel", "SR-I03", "WebSockets-json", "complete",
            "WebSockets", "json", "echo_ok", "pass", null, 1, SHA_A, 64, "conn-1");
        String line = clean.toJsonLine();
        ObservationEvent reparsed = ObservationEvent.parseLine(line);
        assertEquals(clean, reparsed);

        // Missing field
        String missingField = line.replace(",\"elapsedNanos\":1000", "");
        assertThrows(IllegalArgumentException.class, () -> ObservationEvent.parseLine(missingField));

        // Unknown field
        String extraField = line.substring(0, line.length() - 1) + ",\"extra\":true}";
        assertThrows(IllegalArgumentException.class, () -> ObservationEvent.parseLine(extraField));

        // Duplicate key
        String dupKey = line.substring(0, line.length() - 1) + ",\"outcome\":\"pass\"}";
        assertThrows(IllegalArgumentException.class, () -> ObservationEvent.parseLine(dupKey));

        // Coerced scalar type (string for integer elapsedNanos)
        String coerced = line.replace("\"elapsedNanos\":1000", "\"elapsedNanos\":\"1000\"");
        assertThrows(IllegalArgumentException.class, () -> ObservationEvent.parseLine(coerced));

        // Unredacted secrets rejected while redacted placeholder is allowed.
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.rejectUnredactedSecrets("log", "Authorization: Bearer supersecret123"));
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.rejectUnredactedSecrets("log", "GET /default?id=secretTokenXYZ"));
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.rejectUnredactedSecrets("log", "X-Lab-Control-Token: test00000000"));
        ObservationEvent.rejectUnredactedSecrets("log", "Bearer <redacted> ?id=<redacted> X-Lab-Control-Token: <redacted>");

        // LabWorkspaceSupport secret redactor produces clean output accepted by ObservationEvent.
        String redacted = LabWorkspaceSupport.redactSecrets(
            "Bearer eyJhbGciOiJIUzI1NiJ9.secret /default?id=tok123&access_token=abc X-Lab-Control-Token: xyz");
        ObservationEvent.rejectUnredactedSecrets("redacted", redacted);
    }

    /**
     * Proves clean pass control and all 10 distinct {@code SR-P12} protocol verdict mutations fail with
     * their own specific defect codes.
     */
    @Test
    void protocolVerdictEvaluatorRejectsAll10SrP12Mutations() {
        List<ProtocolVerdictEvaluator.VectorObservation> base = List.of(
            new ProtocolVerdictEvaluator.VectorObservation(
                "F01::json", "json", SHA_A, 64, "null", List.of("a", "b"), "owner-1", 404, true, true, "fp-f01"),
            new ProtocolVerdictEvaluator.VectorObservation(
                "F01::messagepack", "messagepack", SHA_B, 15, "null", List.of("a", "b"), "owner-1", 404, true, true, "fp-f01")
        );
        assertTrue(ProtocolVerdictEvaluator.evaluate(base, base).passed());

        // 1. Empty inventory
        assertEquals(ProtocolVerdictEvaluator.DefectCode.EMPTY_INVENTORY,
            ProtocolVerdictEvaluator.evaluate(base, List.of()).defectCode());

        // 2. Missing vector
        assertEquals(ProtocolVerdictEvaluator.DefectCode.MISSING_VECTOR,
            ProtocolVerdictEvaluator.evaluate(base, List.of(base.getFirst())).defectCode());

        // 3. Duplicate vector key
        assertEquals(ProtocolVerdictEvaluator.DefectCode.DUPLICATE_VECTOR_KEY,
            ProtocolVerdictEvaluator.evaluate(base, List.of(base.getFirst(), base.getFirst())).defectCode());

        // 4. Unexpected vector key
        List<ProtocolVerdictEvaluator.VectorObservation> withExtra = new ArrayList<>(base);
        withExtra.add(new ProtocolVerdictEvaluator.VectorObservation(
            "F99::json", "json", SHA_A, 10, "void", List.of(), "owner-1", 404, true, true, null));
        assertEquals(ProtocolVerdictEvaluator.DefectCode.UNEXPECTED_VECTOR,
            ProtocolVerdictEvaluator.evaluate(base, withExtra).defectCode());

        // 5. SHA-256 mismatch
        assertEquals(ProtocolVerdictEvaluator.DefectCode.VECTOR_SHA256_MISMATCH,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_B, 64, "null", List.of("a", "b"), "owner-1", 404, true, "fp-f01"))).defectCode());

        // 6. Framing offset mismatch
        assertEquals(ProtocolVerdictEvaluator.DefectCode.FRAMING_OFFSET_MISMATCH,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 63, "null", List.of("a", "b"), "owner-1", 404, true, "fp-f01"))).defectCode());

        // 7. Null vs void completion mismatch
        assertEquals(ProtocolVerdictEvaluator.DefectCode.NULL_VS_VOID_COMPLETION_MISMATCH,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "void", List.of("a", "b"), "owner-1", 404, true, "fp-f01"))).defectCode());

        // 8. Stream item order reversed
        assertEquals(ProtocolVerdictEvaluator.DefectCode.STREAM_ITEM_ORDER_MISMATCH,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "null", List.of("b", "a"), "owner-1", 404, true, "fp-f01"))).defectCode());

        // 9. Wrong write lease owner released
        assertEquals(ProtocolVerdictEvaluator.DefectCode.WRONG_WRITE_LEASE_RELEASED,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "null", List.of("a", "b"), "owner-2", 404, true, "fp-f01"))).defectCode());

        // 10. Foreign token accepted (200 instead of 404) and missing read marked passed and cross-codec disagreement.
        assertEquals(ProtocolVerdictEvaluator.DefectCode.FOREIGN_TOKEN_ACCEPTED,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "null", List.of("a", "b"), "owner-1", 200, true, "fp-f01"))).defectCode());
        assertEquals(ProtocolVerdictEvaluator.DefectCode.MISSING_READ_MARKED_PASSED,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "null", List.of("a", "b"), "owner-1", 404, false, "fp-f01"))).defectCode());
        assertEquals(ProtocolVerdictEvaluator.DefectCode.CROSS_CODEC_DISAGREEMENT,
            ProtocolVerdictEvaluator.evaluate(base, replaceFirst(base,
                withFields(base.getFirst(), SHA_A, 64, "null", List.of("a", "b"), "owner-1", 404, true, "fp-other"))).defectCode());
    }

    /**
     * Proves clean pass control and all 10 {@code SR-I12} differential mutations (plus {@code DEV-07} scoping
     * and {@code SR-I01} digest exception) are classified accurately.
     */
    @Test
    void differentialComparatorRejectsAll10SrI12MutationsAndEnforcesDev07Scoping() {
        DifferentialComparator.PeerProvenance refProv = DifferentialComparator.PeerProvenance.reference(
            "reference-host", "kestrel", 1001L, 1001L, CHAL_REF, CHAL_REF, 0, 0L, 0, 500L);
        DifferentialComparator.PeerProvenance javaProv = new DifferentialComparator.PeerProvenance(
            "java-host", "mvc", 2002L, 2002L, CHAL_JAVA, CHAL_JAVA,
            "Eclipse Adoptium 27.0.1.1+4", "Eclipse Adoptium 27.0.1.1+4",
            SHA_A, SHA_A, SHA_B, SHA_B, 0, 0L, 0, 500L);

        List<ObservationEvent> refEvents = List.of(
            sampleEvent("kestrel", "SR-I01", "pre-connection-integrity", "integrity-check", "local", "both", "ok", "pass", null, 0, SHA_A, null, null),
            sampleEvent("kestrel", "SR-I03", "WebSockets-json", "complete", "WebSockets", "json", "echo_result", "pass", null, 1, SHA_A, 64, "conn-1"),
            sampleEvent("kestrel", "SR-I08", "WebSockets-json", "reconnected", "WebSockets", "json", "reconnected", "pass", null, 1, SHA_A, 64, "conn-2"),
            sampleEvent("kestrel", "SR-I09", "WebSockets-json", "complete", "WebSockets", "json", "resumed", "pass", null, 1, SHA_A, 64, "conn-3")
        );
        List<ObservationEvent> candEvents = List.of(
            sampleEvent("mvc", "SR-I01", "pre-connection-integrity", "integrity-check", "local", "both", "ok", "pass", null, 0, SHA_B, null, null),
            sampleEvent("mvc", "SR-I03", "WebSockets-json", "complete", "WebSockets", "json", "echo_result", "pass", null, 1, SHA_A, 64, "conn-1"),
            sampleEvent("mvc", "SR-I08", "WebSockets-json", "reconnected", "WebSockets", "json", "reconnected", "pass", null, 1, SHA_A, 64, "conn-2"),
            sampleEvent("mvc", "SR-I09", "WebSockets-json", "complete", "WebSockets", "json", "resumed", "pass", null, 1, SHA_A, 64, "conn-3")
        );
        Set<AcceptanceMatrix.StepKey> keys = new LinkedHashSet<>();
        refEvents.forEach(e -> keys.add(e.stepKey()));

        // Clean pass (SR-I01 digest may differ when verified separately).
        assertTrue(DifferentialComparator.compare(keys, refProv, refEvents, javaProv, candEvents).passed());

        // 1. Substituted endpoint role
        DifferentialComparator.PeerProvenance subProv = new DifferentialComparator.PeerProvenance(
            "reference-host", "kestrel", 2002L, 2002L, CHAL_JAVA, CHAL_JAVA,
            "Eclipse Adoptium 27.0.1.1+4", "Eclipse Adoptium 27.0.1.1+4",
            SHA_A, SHA_A, SHA_B, SHA_B, 0, 0L, 0, 500L);
        assertEquals(DifferentialComparator.DefectCode.SUBSTITUTED_ENDPOINT_ROLE,
            DifferentialComparator.compare(keys, refProv, refEvents, subProv, candEvents).defectCode());

        // 2. Missing case row
        assertEquals(DifferentialComparator.DefectCode.MISSING_CASE_ROW,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, candEvents.subList(0, 3)).defectCode());

        // 3. Duplicate case row
        List<ObservationEvent> dup = new ArrayList<>(candEvents);
        dup.add(candEvents.get(1));
        assertEquals(DifferentialComparator.DefectCode.DUPLICATE_CASE_ROW,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, dup).defectCode());

        // 4. Unexpected case row
        List<ObservationEvent> extra = new ArrayList<>(candEvents);
        extra.add(sampleEvent("mvc", "SR-I99", "x", "y", "WebSockets", "json", "ok", "pass", null, 1, SHA_A, 10, "conn-9"));
        assertEquals(DifferentialComparator.DefectCode.UNEXPECTED_CASE_ROW,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, extra).defectCode());

        // 5. Unchanged ID on ordinary reconnect (same alias as SR-I03)
        List<ObservationEvent> unchanged = new ArrayList<>(candEvents);
        unchanged.set(2, sampleEvent("mvc", "SR-I08", "WebSockets-json", "reconnected", "WebSockets", "json",
            "reconnected", "pass", null, 1, SHA_A, 64, "conn-1"));
        assertEquals(DifferentialComparator.DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, unchanged).defectCode());

        // 6. Changed ID on stateful replay
        List<ObservationEvent> changed = new ArrayList<>(candEvents);
        changed.set(3, sampleEvent("mvc", "SR-I09", "WebSockets-json", "complete", "WebSockets", "json",
            "resumed", "pass", null, 1, SHA_A, 64, "conn-2"));
        assertEquals(DifferentialComparator.DefectCode.CHANGED_ID_ON_STATEFUL_REPLAY,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, changed).defectCode());

        // 7. Downgraded transport
        List<ObservationEvent> downgrade = new ArrayList<>(candEvents);
        downgrade.set(1, sampleEvent("mvc", "SR-I03", "WebSockets-json", "complete", "LongPolling", "json",
            "echo_result", "pass", null, 1, SHA_A, 64, "conn-1"));
        assertEquals(DifferentialComparator.DefectCode.DOWNGRADED_TRANSPORT,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, downgrade).defectCode());

        // 8. Wrong codec
        List<ObservationEvent> wrongCodec = new ArrayList<>(candEvents);
        wrongCodec.set(1, sampleEvent("mvc", "SR-I03", "WebSockets-json", "complete", "WebSockets", "messagepack",
            "echo_result", "pass", null, 1, SHA_A, 64, "conn-1"));
        assertEquals(DifferentialComparator.DefectCode.WRONG_CODEC,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, wrongCodec).defectCode());

        // 9. Lost completion & repeated stream item
        List<ObservationEvent> lost = new ArrayList<>(candEvents);
        lost.set(1, sampleEvent("mvc", "SR-I03", "WebSockets-json", "complete", "WebSockets", "json",
            "echo_result", "timeout", "TimeoutError", 1, SHA_A, 64, "conn-1"));
        assertEquals(DifferentialComparator.DefectCode.LOST_COMPLETION,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, lost).defectCode());
        List<ObservationEvent> repeated = new ArrayList<>(candEvents);
        repeated.set(1, InteropMutations.change(repeated.get(1), "ordinal", 2L));
        assertEquals(DifferentialComparator.DefectCode.REPEATED_STREAM_ITEM,
            DifferentialComparator.compare(keys, refProv, refEvents, javaProv, repeated).defectCode());

        // 10. Surviving process or leak
        DifferentialComparator.PeerProvenance leakProv = new DifferentialComparator.PeerProvenance(
            "java-host", "mvc", 2002L, 2002L, CHAL_JAVA, CHAL_JAVA,
            "Eclipse Adoptium 27.0.1.1+4", "Eclipse Adoptium 27.0.1.1+4",
            SHA_A, SHA_A, SHA_B, SHA_B, 1, 0L, 0, 500L);
        assertEquals(DifferentialComparator.DefectCode.SURVIVING_PROCESS_OR_LEAK,
            DifferentialComparator.compare(keys, refProv, refEvents, leakProv, candEvents).defectCode());

        // DEV-07 permits ONLY exact nonpositive handshake version strict rejection when enabled.
        ObservationEvent devRef = sampleEvent("kestrel", "SR-P03", "handshake-version-0", "handshake-version-0",
            "WebSockets", "json", "accepted_reference_quirk", "reference_accepted", null, 1, SHA_A, 30, "conn-1");
        ObservationEvent devCand = sampleEvent("mvc", "SR-P03", "handshake-version-0", "handshake-version-0",
            "WebSockets", "json", "handshake_error", "expected_error", "HandshakeError", 1, SHA_B, 30, "conn-1");
        Set<AcceptanceMatrix.StepKey> devKeys = Set.of(devRef.stepKey());
        assertFalse(DifferentialComparator.compare(devKeys, refProv, List.of(devRef), javaProv, List.of(devCand), Set.of()).passed());
        assertTrue(DifferentialComparator.compare(devKeys, refProv, List.of(devRef), javaProv, List.of(devCand), Set.of("DEV-07")).passed());
    }

    /**
     * Proves {@link DifferentialComparator#SR_RUN_UPLOAD_ERROR_LABEL} waives only the exact
     * {@code SR-I11-testhub-core:*:upload-error} {@code HubException}-vs-{@code Error} label pair across
     * the five forced pairs, records the equivalence reference, and fails closed on every other mismatch.
     */
    @Test
    void srRunUploadErrorLabelEquivalenceIsScopedToExactFiveCases() {
        DifferentialComparator.PeerProvenance refProv = DifferentialComparator.PeerProvenance.reference(
            "reference-host", "kestrel", 1001L, 1001L, CHAL_REF, CHAL_REF, 0, 0L, 0, 500L);
        DifferentialComparator.PeerProvenance javaProv = new DifferentialComparator.PeerProvenance(
            "java-host", "mvc", 2002L, 2002L, CHAL_JAVA, CHAL_JAVA,
            "Eclipse Adoptium 27.0.1.1+4", "Eclipse Adoptium 27.0.1.1+4",
            SHA_A, SHA_A, SHA_B, SHA_B, 0, 0L, 0, 500L);
        Set<String> waiver = Set.of(DifferentialComparator.SR_RUN_UPLOAD_ERROR_LABEL);

        // Exact five forced pairs pass only when waiver is enabled and record explicit citation.
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            String[] parts = pair.split("-", 2);
            ObservationEvent ref = sampleEvent("kestrel", "SR-I11-testhub-core", pair, "upload-error",
                parts[0], parts[1], "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
            ObservationEvent cand = sampleEvent("mvc", "SR-I11-testhub-core", pair, "upload-error",
                parts[0], parts[1], "upload_error", "pass", "Error", 1, SHA_A, 64, "conn-1");
            Set<AcceptanceMatrix.StepKey> keys = Set.of(ref.stepKey());

            assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
                DifferentialComparator.compare(keys, refProv, List.of(ref), javaProv, List.of(cand), Set.of()).defectCode());

            DifferentialComparator.ComparisonVerdict waived =
                DifferentialComparator.compare(keys, refProv, List.of(ref), javaProv, List.of(cand), waiver);
            assertTrue(waived.passed(), pair + " should pass with SR-RUN-UPLOAD-ERROR-LABEL: " + waived);
            assertTrue(waived.reproductionHint().contains("SR-RUN-UPLOAD-ERROR-LABEL"));
            assertTrue(waived.reproductionHint().contains("runtime.md:141"));
            assertTrue(waived.reproductionHint().contains("handoff.md:625"));
        }

        // Negative controls: every mutation outside the exact key/label/field contract must fail closed.
        ObservationEvent wrongStepRef = sampleEvent("kestrel", "SR-I11-testhub-core", "WebSockets-json", "stream-error",
            "WebSockets", "json", "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
        ObservationEvent wrongStepCand = sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "stream-error",
            "WebSockets", "json", "upload_error", "pass", "Error", 1, SHA_A, 64, "conn-1");
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(Set.of(wrongStepRef.stepKey()), refProv, List.of(wrongStepRef),
                javaProv, List.of(wrongStepCand), waiver).defectCode());

        ObservationEvent wrongCaseRef = sampleEvent("kestrel", "SR-I11-other", "WebSockets-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
        ObservationEvent wrongCaseCand = sampleEvent("mvc", "SR-I11-other", "WebSockets-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "Error", 1, SHA_A, 64, "conn-1");
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(Set.of(wrongCaseRef.stepKey()), refProv, List.of(wrongCaseRef),
                javaProv, List.of(wrongCaseCand), waiver).defectCode());

        ObservationEvent nonForcedRef = sampleEvent("kestrel", "SR-I11-testhub-core", "Auto-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
        ObservationEvent nonForcedCand = sampleEvent("mvc", "SR-I11-testhub-core", "Auto-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "Error", 1, SHA_A, 64, "conn-1");
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(Set.of(nonForcedRef.stepKey()), refProv, List.of(nonForcedRef),
                javaProv, List.of(nonForcedCand), waiver).defectCode());

        ObservationEvent baseRef = sampleEvent("kestrel", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
        Set<AcceptanceMatrix.StepKey> baseKeys = Set.of(baseRef.stepKey());
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(baseRef), javaProv,
                List.of(sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
                    "WebSockets", "json", "upload_error", "pass", "TimeoutError", 1, SHA_A, 64, "conn-1")),
                waiver).defectCode());
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(baseRef), javaProv,
                List.of(sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
                    "WebSockets", "json", "upload_error", "pass", null, 1, SHA_A, 64, "conn-1")),
                waiver).defectCode());

        ObservationEvent reversedRef = sampleEvent("kestrel", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "Error", 1, SHA_A, 64, "conn-1");
        ObservationEvent reversedCand = sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
            "WebSockets", "json", "upload_error", "pass", "HubException", 1, SHA_A, 64, "conn-1");
        assertEquals(DifferentialComparator.DefectCode.ERROR_CLASS_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(reversedRef), javaProv,
                List.of(reversedCand), waiver).defectCode());

        assertEquals(DifferentialComparator.DefectCode.OUTCOME_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(baseRef), javaProv,
                List.of(sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
                    "WebSockets", "json", "upload_error", "fail", "Error", 1, SHA_A, 64, "conn-1")),
                waiver).defectCode());
        assertEquals(DifferentialComparator.DefectCode.OUTCOME_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(baseRef), javaProv,
                List.of(sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
                    "WebSockets", "json", "other_event", "pass", "Error", 1, SHA_A, 64, "conn-1")),
                waiver).defectCode());
        assertEquals(DifferentialComparator.DefectCode.PAYLOAD_DIGEST_MISMATCH,
            DifferentialComparator.compare(baseKeys, refProv, List.of(baseRef), javaProv,
                List.of(sampleEvent("mvc", "SR-I11-testhub-core", "WebSockets-json", "upload-error",
                    "WebSockets", "json", "upload_error", "pass", "Error", 1, SHA_B, 64, "conn-1")),
                waiver).defectCode());
    }

    /**
     * Proves clean pass control and all 4 required {@code SR-C06} verifier mutations fail with exact defect codes.
     */
    @Test
    void stressVerdictEvaluatorRejectsAll4SrC06Mutations() {
        StressVerdictEvaluator.StressReport clean = sampleStressReport(false, 60, 60,
            List.of("conn-1", "conn-2"), 0L, 0);
        assertTrue(StressVerdictEvaluator.evaluate(clean).passed());

        // 1. Partial diagnostic workload
        assertEquals(StressVerdictEvaluator.DefectCode.PARTIAL_DIAGNOSTIC_WORKLOAD,
            StressVerdictEvaluator.evaluate(sampleStressReport(true, 60, 60, List.of("conn-1", "conn-2"), 0L, 0)).defectCode());

        // 2. Reversed recipient observation
        assertEquals(StressVerdictEvaluator.DefectCode.REVERSED_RECIPIENT_OBSERVATION,
            StressVerdictEvaluator.evaluate(sampleStressReport(false, 60, 60, List.of("conn-2", "conn-1"), 0L, 0)).defectCode());

        // 3. Omitted required fault injection
        assertEquals(StressVerdictEvaluator.DefectCode.OMITTED_REQUIRED_FAULT_INJECTION,
            StressVerdictEvaluator.evaluate(sampleStressReport(false, 59, 60, List.of("conn-1", "conn-2"), 0L, 0)).defectCode());

        // 4. Retained resource lease and surviving process
        assertEquals(StressVerdictEvaluator.DefectCode.RETAINED_RESOURCE_LEASE,
            StressVerdictEvaluator.evaluate(sampleStressReport(false, 60, 60, List.of("conn-1", "conn-2"), 1L, 0)).defectCode());
        assertEquals(StressVerdictEvaluator.DefectCode.SURVIVING_PROCESS_OR_LEAK,
            StressVerdictEvaluator.evaluate(sampleStressReport(false, 60, 60, List.of("conn-1", "conn-2"), 0L, 1)).defectCode());
    }

    /**
     * Exercises {@link AcceptanceRunVerifier} mutation checks (missing reader, second retry attempt,
     * digest drift, partial stress flag, skipped variant) against a disposable synthetic run root.
     *
     * @param tempDir temporary root outside the Korda checkout
     * @throws Exception if constructing synthetic run fixtures fails
     */
    @Test
    void acceptanceRunVerifierDetectsIncompleteOrTamperedRuns(@TempDir Path tempDir) throws Exception {
        Path kordaRoot = LabWorkspaceSupport.locateKordaRoot();
        Path runDir = tempDir.resolve("run");
        Files.createDirectories(runDir.resolve("repo"));
        Files.createDirectories(runDir.resolve("results"));

        String head = runGit(kordaRoot, "rev-parse", "HEAD");
        String version = PublicationVersion.current().forCommit(head);
        Path dummyFile = runDir.resolve("repo/marker.txt");
        Files.writeString(dummyFile, "ok", StandardCharsets.UTF_8);

        RunManifest manifest = new RunManifest(
            1, RUN_ID, head, RunManifest.EXPECTED_UPSTREAM_SHA,
            "/tmp/nonexistent-upstream", version, "repo",
            RunManifest.inventoryRepository(runDir),
            new RunManifest.Tools("9.8.1", System.getProperty("java.vendor") + " " + System.getProperty("java.runtime.version"),
                "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"), 114514L,
            DigestSets.computeFixturesDigest(kordaRoot),
            DigestSets.computeLocksDigest(kordaRoot)
        );
        Path manifestPath = runDir.resolve("run.json");
        RunManifest.writeAtomically(manifestPath, manifest);
        String manifestSha = DigestSets.sha256Hex(manifestPath);

        // Populate 7 reader receipts + 5 evidence files.
        for (int i = 0; i < StagingVerifier.REQUIRED_READERS.size(); i++) {
            String sel = StagingVerifier.REQUIRED_READERS.get(i);
            String att = String.format("00000000-0000-4000-8000-%012d", i + 1);
            Path dir = runDir.resolve("results").resolve(sel).resolve(att);
            Files.createDirectories(dir);
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("schema", 1L);
            receipt.put("selector", sel);
            receipt.put("runId", RUN_ID);
            receipt.put("attemptId", att);
            receipt.put("korda", head);
            receipt.put("version", version);
            receipt.put("toolsJava", manifest.tools().java());
            receipt.put("fixtures", manifest.fixtures());
            receipt.put("locks", manifest.locks());
            receipt.put("manifestSha256", manifestSha);
            receipt.put("status", "PASS");
            byte[] bytes = (JsonStrict.stringify(receipt) + "\n").getBytes(StandardCharsets.UTF_8);
            Files.write(dir.resolve("receipt.json"), bytes);
            Files.writeString(dir.resolve("receipt.sha256"), DigestSets.sha256Hex(bytes), StandardCharsets.UTF_8);
            writeMatchingEvidence(sel, dir, manifest, att, manifestSha, false, List.of());
        }

        // Mutation 1: partial stress flag detected
        Path stressAttempt = Files.list(runDir.resolve("results/stressTest")).findFirst().orElseThrow();
        writeMatchingEvidence("stressTest", stressAttempt, manifest, stressAttempt.getFileName().toString(),
            manifestSha, true, List.of());
        AcceptanceRunVerifier.VerificationResult partialRes = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        assertFalse(partialRes.passed());
        assertTrue(partialRes.errors().stream().anyMatch(e -> e.startsWith("STRESS_PARTIAL_OR_MISSING_FLAG:")));

        // Mutation 2: skipped variant detected
        writeMatchingEvidence("stressTest", stressAttempt, manifest, stressAttempt.getFileName().toString(),
            manifestSha, false, List.of("LongPolling-messagepack"));
        AcceptanceRunVerifier.VerificationResult skippedRes = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        assertFalse(skippedRes.passed());
        assertTrue(skippedRes.errors().stream().anyMatch(e -> e.startsWith("EVIDENCE_SKIPPED_VARIANT:")));

        // Mutation 3: second retry attempt detected
        Files.createDirectories(runDir.resolve("results/protocolTest/99999999-9999-4999-8999-999999999999"));
        AcceptanceRunVerifier.VerificationResult retryRes = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        assertFalse(retryRes.passed());
        assertTrue(retryRes.errors().stream().anyMatch(e -> e.contains("INVALID_ATTEMPT_COUNT") || e.contains("READER_RECEIPTS_INVALID")));

        // Mutation 4: missing reader directory detected
        Path interopSel = runDir.resolve("results/interopTest");
        try (var s = Files.walk(interopSel)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        AcceptanceRunVerifier.VerificationResult missingReaderRes = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        assertFalse(missingReaderRes.passed());
        assertTrue(missingReaderRes.errors().stream().anyMatch(e -> e.startsWith("MISSING_EVIDENCE_DIR:")));

        // Mutation 5: repo digest drift detected immediately at manifest verification
        Files.writeString(dummyFile, "tampered", StandardCharsets.UTF_8);
        AcceptanceRunVerifier.VerificationResult driftRes = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        assertFalse(driftRes.passed());
        assertTrue(driftRes.errors().stream().anyMatch(e -> e.startsWith("MANIFEST_INVALID:")));
    }

    /**
     * Builds a synthetic observation event for unit tests.
     *
     * @param profile target host profile
     * @param caseId case identifier
     * @param variant variant identifier
     * @param step step label
     * @param transport transport name
     * @param encoding encoding name
     * @param event event name
     * @param outcome outcome label
     * @param errorClass error class or null
     * @param dispatchCount dispatch count
     * @param digest payload digest
     * @param frameLength framed length or null
     * @param connAlias connection alias or null
     * @return immutable observation event
     */
    private static ObservationEvent sampleEvent(
            String profile,
            String caseId,
            String variant,
            String step,
            String transport,
            String encoding,
            String event,
            String outcome,
            String errorClass,
            Integer dispatchCount,
            String digest,
            Integer frameLength,
            String connAlias) {
        return new ObservationEvent(
            RUN_ID, ATTEMPT_ID + "-" + profile, caseId, variant, "dotnet-driver", step, "dotnet-driver", profile,
            transport, encoding, 1, "server_to_client", connAlias, "c2s-inv-1",
            event, 1L, digest, frameLength, null, null, outcome, errorClass,
            dispatchCount, false, 0L, 1000L
        );
    }

    /**
     * Replaces the first entry of a vector observation list for targeted mutation testing.
     *
     * @param base baseline vector list
     * @param replacement mutated first element
     * @return mutated list copy
     */
    private static List<ProtocolVerdictEvaluator.VectorObservation> replaceFirst(
            List<ProtocolVerdictEvaluator.VectorObservation> base,
            ProtocolVerdictEvaluator.VectorObservation replacement) {
        List<ProtocolVerdictEvaluator.VectorObservation> copy = new ArrayList<>(base);
        copy.set(0, replacement);
        return copy;
    }

    /**
     * Clones a vector observation with overridden mutable fields for SR-P12 mutation tests.
     *
     * @param src source observation
     * @param sha256 SHA-256 override
     * @param offset framing offset override
     * @param completionKind completion kind override
     * @param items stream items override
     * @param leaseOwner lease owner override
     * @param foreignStatus foreign token HTTP status override
     * @param readExecuted read execution flag override
     * @param fingerprint semantic fingerprint override
     * @return mutated observation
     */
    private static ProtocolVerdictEvaluator.VectorObservation withFields(
            ProtocolVerdictEvaluator.VectorObservation src,
            String sha256,
            int offset,
            String completionKind,
            List<String> items,
            String leaseOwner,
            int foreignStatus,
            boolean readExecuted,
            String fingerprint) {
        return new ProtocolVerdictEvaluator.VectorObservation(
            src.key(), src.codec(), sha256, offset, completionKind, items,
            leaseOwner, foreignStatus, readExecuted, true, fingerprint
        );
    }

    /**
     * Constructs a synthetic SR-C06 stress report parameterized for targeted mutation checks.
     *
     * @param partial whether run is partial diagnostic
     * @param wsCuts WS frame-boundary cut count
     * @param httpStalls HTTP writer stall count
     * @param observedRecipients observed recipient order for publish {@code pub-1}
     * @param retainedLeases retained resource leases after teardown
     * @param surviving surviving process count
     * @return synthetic {@link StressVerdictEvaluator.StressReport}
     */
    private static StressVerdictEvaluator.StressReport sampleStressReport(
            boolean partial,
            int wsCuts,
            int httpStalls,
            List<String> observedRecipients,
            long retainedLeases,
            int surviving) {
        Map<String, Integer> cycles = new LinkedHashMap<>();
        Map<String, StressVerdictEvaluator.LatencyStats> latencies = new LinkedHashMap<>();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            cycles.put(pair, 100);
            latencies.put(pair, new StressVerdictEvaluator.LatencyStats(1.2, 3.4, 7.8, 14_400L, 0L));
        }
        List<StressVerdictEvaluator.WindowSample> windows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            windows.add(new StressVerdictEvaluator.WindowSample(
                i, 10L, 12_000L, 12_000L, 12L, 64_000L, 64L, 28L, 128_000_000L, 256_000_000L));
        }
        return new StressVerdictEvaluator.StressReport(
            "mvc", partial, 20, cycles, 5L, 60L, windows,
            wsCuts, 250L, true, httpStalls, 500L, 0L, 0L, 0L,
            List.of(new StressVerdictEvaluator.RecipientObservation("pub-1", List.of("conn-1", "conn-2"), observedRecipients)),
            latencies, 0L, retainedLeases, surviving, 500L, 0, true
        );
    }

    /**
     * Writes an evidence JSON file matching the schema expected by {@link AcceptanceRunVerifier}.
     *
     * @param selector owning selector name
     * @param dir attempt directory
     * @param manifest synthetic manifest
     * @param attemptId attempt UUID string
     * @param manifestSha SHA-256 of {@code run.json}
     * @param partialDiagnostic partial diagnostic flag
     * @param skippedVariants skipped variant list
     * @throws Exception if file writing fails
     */
    private static void writeMatchingEvidence(
            String selector,
            Path dir,
            RunManifest manifest,
            String attemptId,
            String manifestSha,
            boolean partialDiagnostic,
            List<String> skippedVariants) throws Exception {
        String name = switch (selector) {
            case "protocolTest" -> "protocol-evidence.json";
            case "interopTest" -> "interop-evidence.json";
            case "tsInteropTest" -> "ts-interop-evidence.json";
            case "stressTest" -> "stress-evidence.json";
            case "packageTest" -> "package-evidence.json";
            default -> null;
        };
        if (name == null) {
            return;
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schema", 1L);
        doc.put("runId", manifest.runId());
        doc.put("korda", manifest.korda());
        doc.put("version", manifest.version());
        doc.put("toolsJava", manifest.tools().java());
        doc.put("attemptId", attemptId);
        doc.put("manifestSha256", manifestSha);
        doc.put("status", "PASS");
        doc.put("skippedCount", 0L);
        doc.put("skippedVariants", skippedVariants);
        if ("stressTest".equals(selector)) {
            doc.put("partialDiagnostic", partialDiagnostic);
        }
        if ("packageTest".equals(selector)) {
            doc.put("mirrorKordaUpstreamForwardedRequests", 0L);
            doc.put("passedTests", 5L);
            doc.put("expectedTests", 5L);
        }
        Files.writeString(dir.resolve(name), JsonStrict.stringify(doc) + "\n", StandardCharsets.UTF_8);
    }

    /**
     * Queries Git inside the given repository root and returns trimmed stdout.
     *
     * @param repoDir repository root
     * @param args Git command arguments
     * @return trimmed stdout
     * @throws Exception if Git exits non-zero
     */
    private static String runGit(Path repoDir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoDir.toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, p.waitFor(), out);
        return out;
    }
}
