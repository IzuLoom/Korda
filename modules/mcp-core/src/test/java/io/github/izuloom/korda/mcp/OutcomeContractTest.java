package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link Outcome} covering MC05 enum names, order, and strict lookup. */
final class OutcomeContractTest {

    /** Verifies exact Outcome constants, declaration order, and invalid-name rejection. */
    @Test
    void verifiesOutcomeEnumContract() {
        assertArrayEquals(
                new Outcome[] {
                    Outcome.SUCCESS,
                    Outcome.TOOL_ERROR,
                    Outcome.REFUSED,
                    Outcome.CANCELLED,
                    Outcome.UNKNOWN
                },
                Outcome.values());
        for (Outcome value : Outcome.values()) {
            assertEquals(value, Outcome.valueOf(value.name()));
        }
        assertThrows(IllegalArgumentException.class, () -> Outcome.valueOf("success"));
        assertThrows(IllegalArgumentException.class, () -> Outcome.valueOf("TIMEOUT"));
        assertThrows(NullPointerException.class, () -> Outcome.valueOf(null));
    }
}
