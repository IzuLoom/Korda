package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import lab.bootstrap.JsonStrict;
import lab.runner.AcceptanceMatrix.StepKey;
import lab.runner.DifferentialComparator;
import lab.runner.DifferentialComparator.DefectCode;
import lab.runner.DifferentialComparator.PeerProvenance;
import lab.runner.ObservationEvent;

/**
 * Shared SR-I12 controls for the .NET and TypeScript suites. The clients inject wire faults themselves.
 * For steps reported only as summaries, exercise the comparator separately with paired item or transition
 * checkpoints. These controls never enter the measured observations or change the frozen case inventory.
 */
final class InteropMutations {
    /** Prevents construction of this stateless control set. */
    private InteropMutations() {}

    /**
     * Requires a passing original comparison and verifies each independent corruption.
     *
     * @param keys frozen inventory
     * @param reference challenged Microsoft peer
     * @param expected original reference events
     * @param java challenged Java peer
     * @param actual original Java-host events
     * @param deviations allowed equivalences for this driver
     * @return names of all controls verified by this call
     * @throws AssertionError if a clean control fails or a mutation is misclassified
     */
    static List<String> verify(Set<StepKey> keys, PeerProvenance reference, List<ObservationEvent> expected,
            PeerProvenance java, List<ObservationEvent> actual, Set<String> deviations) {
        assertTrue(DifferentialComparator.compare(keys, reference, expected, java, actual, deviations).passed());
        List<String> verified = new ArrayList<>();
        assertEquals(DefectCode.SUBSTITUTED_ENDPOINT_ROLE,
            DifferentialComparator.compare(keys, reference, expected, reference, expected, deviations).defectCode());
        verified.add("substituted_endpoint_role");

        var lost = replace(actual, e -> "SR-I03".equals(e.caseId()) || "invocation_completed".equals(e.event()),
            "outcome", "timeout");
        assertEquals(DefectCode.LOST_COMPLETION,
            DifferentialComparator.compare(keys, reference, expected, java, lost, deviations).defectCode());
        verified.add("lost_completion");

        verifyCheckpoints(reference, expected, java, actual,
            e -> "SR-I05".equals(e.caseId()) || "stream-abc".equals(e.step()), DefectCode.REPEATED_STREAM_ITEM);
        verified.add("repeated_stream_item");

        var codec = replace(actual, e -> "json".equals(e.encoding()), "encoding", "messagepack");
        assertEquals(DefectCode.WRONG_CODEC,
            DifferentialComparator.compare(keys, reference, expected, java, codec, deviations).defectCode());
        verified.add("wrong_codec");

        var transport = replace(actual, e -> "WebSockets".equals(e.transport()), "transport", "LongPolling");
        assertEquals(DefectCode.DOWNGRADED_TRANSPORT,
            DifferentialComparator.compare(keys, reference, expected, java, transport, deviations).defectCode());
        verified.add("downgraded_transport");

        verifyCheckpoints(reference, expected, java, actual,
            e -> "reconnected".equals(e.step()), DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT);
        verified.add("unchanged_id_on_ordinary_reconnect");
        verifyCheckpoints(reference, expected, java, actual,
            e -> "SR-I09".equals(e.caseId()) || "resumed".equals(e.step()), DefectCode.CHANGED_ID_ON_STATEFUL_REPLAY);
        verified.add("changed_id_on_stateful_replay");

        var missing = actual.subList(0, actual.size() - 1);
        assertEquals(DefectCode.MISSING_CASE_ROW,
            DifferentialComparator.compare(keys, reference, expected, java, missing, deviations).defectCode());
        verified.add("missing_case_row");

        var duplicate = new ArrayList<>(actual);
        duplicate.add(actual.getFirst());
        assertEquals(DefectCode.DUPLICATE_CASE_ROW,
            DifferentialComparator.compare(keys, reference, expected, java, duplicate, deviations).defectCode());
        verified.add("duplicate_case_row");

        PeerProvenance alive = new PeerProvenance(java.role(), java.profile(), java.pid(), java.expectedPid(),
            java.challenge(), java.expectedChallenge(), java.javaVersion(), java.expectedJavaVersion(),
            java.coreJarSha256(), java.expectedCoreJarSha256(), java.springJarSha256(), java.expectedSpringJarSha256(),
            1, java.activeConnectionsAfterTeardown(), java.exitCode(), java.stopElapsedMs());
        assertEquals(DefectCode.SURVIVING_PROCESS_OR_LEAK,
            DifferentialComparator.compare(keys, reference, expected, alive, actual, deviations).defectCode());
        verified.add("surviving_process");
        return List.copyOf(verified);
    }

    /**
     * Models two checkpoints in one measured scenario, verifies the clean pair, then changes only
     * the second ordinal or connection ID. Both comparisons use the same provenance and payloads.
     *
     * @param reference Microsoft peer
     * @param expected original reference events
     * @param java Java peer
     * @param actual original Java-host events
     * @param selector scenario to exercise
     * @param defect required classification
     * @throws AssertionError if a control produces the wrong result
     */
    private static void verifyCheckpoints(PeerProvenance reference, List<ObservationEvent> expected,
            PeerProvenance java, List<ObservationEvent> actual, Predicate<ObservationEvent> selector, DefectCode defect) {
        ObservationEvent ref = expected.stream().filter(selector).findFirst().orElseThrow();
        ObservationEvent cand = actual.stream().filter(e -> e.stepKey().equals(ref.stepKey())).findFirst().orElseThrow();
        var baseline = checkpoints(ref, defect);
        var control = checkpoints(cand, defect);
        Set<StepKey> keys = Set.of(baseline.getFirst().stepKey(), baseline.getLast().stepKey());
        assertTrue(DifferentialComparator.compare(keys, reference, baseline, java, control).passed());

        ObservationEvent mutated = switch (defect) {
            case REPEATED_STREAM_ITEM -> change(control.getLast(), "ordinal", control.getFirst().ordinal());
            case UNCHANGED_ID_ON_ORDINARY_RECONNECT ->
                change(control.getLast(), "connectionAlias", control.getFirst().connectionAlias());
            case CHANGED_ID_ON_STATEFUL_REPLAY ->
                change(control.getLast(), "connectionAlias", control.getFirst().connectionAlias() + "-new");
            default -> throw new IllegalArgumentException("Unsupported checkpoint mutation " + defect);
        };
        assertEquals(defect, DifferentialComparator.compare(keys, reference, baseline, java,
            List.of(control.getFirst(), mutated)).defectCode());
    }

    /**
     * Builds test-only checkpoints for a driver summary without exposing any actual client identifiers.
     *
     * @param summary measured scenario row
     * @param defect type of control, determining the clean transition
     * @return successive stream items or a before-and-after reconnect pair
     */
    private static List<ObservationEvent> checkpoints(ObservationEvent summary, DefectCode defect) {
        boolean items = defect == DefectCode.REPEATED_STREAM_ITEM;
        String after = summary.connectionAlias() == null ? summary.profile() + "-connection" : summary.connectionAlias();
        String before = defect == DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT ? after + "-old" : after;
        var fields = new LinkedHashMap<>(JsonStrict.parseObject(summary.toJsonLine()));
        fields.put("step", items ? "item-0" : "before-cut");
        fields.put("event", items ? "stream_item" : "connected");
        fields.put("connectionAlias", before);
        fields.put("invocationAlias", items ? "stream" : null);
        fields.put("ordinal", items ? 0L : null);
        ObservationEvent first = ObservationEvent.parseLine(JsonStrict.stringify(fields));
        fields.put("step", items ? "item-1" : summary.step());
        fields.put("event", items ? "stream_item" : summary.event());
        fields.put("connectionAlias", after);
        fields.put("ordinal", items ? 1L : null);
        return List.of(first, ObservationEvent.parseLine(JsonStrict.stringify(fields)));
    }

    /**
     * Returns a copy with a single mutation on the first matching row.
     *
     * @param events clean observations
     * @param selector row selector
     * @param field emitted field name
     * @param value replacement value
     * @return corrupted observations preserving all other rows
     * @throws AssertionError if the control's target scenario was absent
     */
    private static List<ObservationEvent> replace(List<ObservationEvent> events, Predicate<ObservationEvent> selector,
            String field, String value) {
        var copy = new ArrayList<>(events);
        for (int i = 0; i < copy.size(); i++) {
            if (selector.test(copy.get(i))) {
                copy.set(i, change(copy.get(i), field, value));
                return copy;
            }
        }
        throw new AssertionError("No observation selected for " + field);
    }

    /**
     * Corrupts a single field without changing the surrounding record.
     *
     * @param event original observation
     * @param field field under test
     * @param value replacement including explicit null
     * @return parsed mutated event
     */
    static ObservationEvent change(ObservationEvent event, String field, Object value) {
        var fields = new LinkedHashMap<>(JsonStrict.parseObject(event.toJsonLine()));
        fields.put(field, value);
        return ObservationEvent.parseLine(JsonStrict.stringify(fields));
    }
}
