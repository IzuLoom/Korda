package lab.suite;

import static lab.suite.InteropMutations.change;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import lab.runner.DifferentialComparator;
import lab.runner.DifferentialComparator.PeerProvenance;
import lab.runner.ObservationEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for SR-I12 using ordered observations with distinct process and attempt identities. */
final class DifferentialComparatorTest {
    private static final String REF_CHALLENGE = "a".repeat(32);
    private static final String JAVA_CHALLENGE = "b".repeat(32);
    private static final String CORE = "c".repeat(64);
    private static final String SPRING = "d".repeat(64);
    private static final PeerProvenance REFERENCE = PeerProvenance.reference(
        "reference-host", "kestrel", 1, 1, REF_CHALLENGE, REF_CHALLENGE, 0, 0, 0, 10);
    private static final PeerProvenance JAVA = new PeerProvenance(
        "java-host", "mvc", 2, 2, JAVA_CHALLENGE, JAVA_CHALLENGE, "GA 27", "GA 27",
        CORE, CORE, SPRING, SPRING, 0, 0, 0, 10);
    private static final List<ObservationEvent> REF = List.of(item("kestrel", 0), item("kestrel", 1));
    private static final ObservationEvent FIRST = item("mvc", 0);
    private static final ObservationEvent SECOND = item("mvc", 1);

    /** Creates one isolated JUnit instance. */
    DifferentialComparatorTest() {}

    /**
     * The launch identity is mandatory even if every row comes from the same stale attempt.
     *
     * @param directory JUnit-owned scratch space
     * @throws IOException if the observation fixture cannot be written or read
     */
    @Test
    void bindsEveryRecordToTheLaunchedDriver(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("events.jsonl");
        Files.write(file, List.of(FIRST.toJsonLine(), SECOND.toJsonLine()));
        assertEquals(List.of(FIRST, SECOND),
            ObservationEvent.readDriverStream(file, "run", "attempt-mvc", "mvc", "dotnet-driver"));
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.readDriverStream(file, "run", "attempt-mvc", "mvc", "ts-driver"));
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.readDriverStream(file, "run", "fresh-attempt", "mvc", "dotnet-driver"));
        Files.write(file, List.of(FIRST.toJsonLine(), change(SECOND, "profile", "boot").toJsonLine()));
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.readDriverStream(file, "run", "attempt-mvc", "mvc", "dotnet-driver"));
        Files.writeString(file, "");
        assertThrows(IllegalArgumentException.class,
            () -> ObservationEvent.readDriverStream(file, "run", "attempt-mvc", "mvc", "dotnet-driver"));
    }

    /** Independent cases on different connections may run in either order with local invocation IDs. */
    @Test
    void allowsIndependentTrialsToInterleave() {
        ObservationEvent otherRef = change(change(REF.getLast(), "case", "SR-I06"), "connectionAlias", "other");
        ObservationEvent otherJava = change(change(SECOND, "case", "SR-I06"), "connectionAlias", "c2");
        otherJava = change(otherJava, "invocationAlias", "local");
        var keys = Set.of(REF.getFirst().stepKey(), otherRef.stepKey());
        assertTrue(DifferentialComparator.compare(keys, REFERENCE, List.of(REF.getFirst(), otherRef),
            JAVA, List.of(otherJava, FIRST)).passed());
    }

    /** Rejects the same two records emitted in reverse order even with unchanged step keys and payloads. */
    @Test
    void preservesItemOrderWithinOneScenario() {
        assertTrue(matches(REF, List.of(FIRST, SECOND)));
        assertFalse(matches(REF, List.of(SECOND, FIRST)));
    }

    /** A notification from another run, driver, host, or retry cannot complete an earlier call. */
    @Test
    void rejectsSplicedRows() {
        for (String field : List.of("runId", "attempt", "profile", "source", "processRole")) {
            assertFalse(matches(REF, List.of(FIRST, change(SECOND, field, "unrelated"))), field);
            assertFalse(matches(List.of(REF.getFirst(), change(REF.getLast(), field, "unrelated")),
                List.of(FIRST, SECOND)), field);
        }
        assertFalse(matches(REF, REF), "A reference stream cannot pass as a Java host");
    }

    /** Rejects ambiguous or broken correlation while permitting separate alias names on the two hosts. */
    @Test
    void preservesConnectionAndInvocationIdentity() {
        for (String field : List.of("connectionAlias", "invocationAlias")) {
            assertFalse(matches(REF, List.of(FIRST, change(SECOND, field, null))), field);
            assertFalse(matches(REF, List.of(FIRST, change(SECOND, field, "other"))), field);
            assertFalse(matches(List.of(REF.getFirst(), change(REF.getLast(), field, "other")),
                List.of(FIRST, SECOND)), field);
        }
        assertFalse(matches(List.of(REF.getFirst(), change(REF.getLast(), "ordinal", null)),
            List.of(FIRST, SECOND)), "Unexpected ordinal");
    }

    /** An identical failure or downgrade on both peers still violates the frozen case. */
    @Test
    void requiresIndependentSuccessfulOutcomes() {
        for (String field : List.of("transport", "encoding", "outcome")) {
            assertFalse(matches(List.of(REF.getFirst(), change(REF.getLast(), field, "unexpected")),
                List.of(FIRST, change(SECOND, field, "unexpected"))), field);
        }
    }

    /**
     * Builds a single item with the requested host-specific aliases.
     * @param profile destination host
     * @param ordinal item position within one invocation
     * @return a successful item observation
     */
    private static ObservationEvent item(String profile, long ordinal) {
        return new ObservationEvent("run", "attempt-" + profile, "SR-I05", "WebSockets-json",
            "dotnet-driver", "item-" + ordinal, "dotnet-driver", profile, "WebSockets", "json", 1,
            "server_to_client", profile + "-connection", profile + "-call", "stream_item", ordinal,
            null, null, null, null, "pass", null, null, false, 0L, 100L);
    }

    /**
     * Compares against the two-step inventory regardless of the mutations under test.
     * @param reference Microsoft observations
     * @param candidate Java observations
     * @return true only for a qualified pair
     */
    private static boolean matches(List<ObservationEvent> reference, List<ObservationEvent> candidate) {
        var keys = Set.of(REF.getFirst().stepKey(), REF.getLast().stepKey());
        return DifferentialComparator.compare(keys, REFERENCE, reference, JAVA, candidate).passed();
    }
}
