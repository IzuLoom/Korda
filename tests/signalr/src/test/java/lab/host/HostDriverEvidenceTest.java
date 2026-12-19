package lab.host;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Map;
import lab.bootstrap.JsonStrict;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Exercises the host reader independently of the official driver processes. */
final class HostDriverEvidenceTest {
    /** Creates an isolated reader test. */
    HostDriverEvidenceTest() {}

    /**
     * Rejects incomplete runs and equal-count substitutions, including evidence from the other host.
     *
     * @param driver client whose observations are being reconciled
     */
    @ParameterizedTest
    @EnumSource(HostDriverEvidence.class)
    void incompleteDuplicateAndForeignEvidenceFail(HostDriverEvidence driver) {
        var rows = new ArrayList<String>();
        for (var step : driver.expected()) {
            rows.add(JsonStrict.stringify(Map.of("runId", "run", "attempt", "attempt", "profile", "mvc",
                "processRole", driver == HostDriverEvidence.DOTNET ? "dotnet-driver" : "ts-driver", "case", step.scenario(), "variant", step.variant(),
                "step", step.name(), "outcome", "pass")));
        }
        driver.verifyRows(rows, "run", "attempt", "mvc");
        assertThrows(AssertionError.class, () -> driver.verifyRows(rows, "run", "attempt", "boot"));
        String last = rows.removeLast();
        assertThrows(AssertionError.class, () -> driver.verifyRows(rows, "run", "attempt", "mvc"));
        rows.add(rows.getFirst());
        assertThrows(AssertionError.class, () -> driver.verifyRows(rows, "run", "attempt", "mvc"));
        rows.set(rows.size() - 1, last.replace("\"pass\"", "\"fail\""));
        assertThrows(AssertionError.class, () -> driver.verifyRows(rows, "run", "attempt", "mvc"));
    }
}
