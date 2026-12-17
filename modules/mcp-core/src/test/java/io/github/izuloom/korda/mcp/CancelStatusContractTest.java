package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link CancelStatus} covering MC05 enum names, order, and non-authorization. */
final class CancelStatusContractTest {

    /** Verifies CancelStatus constants, order, strict valueOf, and disjointness from Decision. */
    @Test
    void verifiesCancelStatusEnumContract() {
        assertArrayEquals(
                new CancelStatus[] {
                    CancelStatus.REQUESTED,
                    CancelStatus.UNSUPPORTED,
                    CancelStatus.ALREADY_TERMINAL,
                    CancelStatus.UNKNOWN
                },
                CancelStatus.values());
        for (CancelStatus status : CancelStatus.values()) {
            assertEquals(status, CancelStatus.valueOf(status.name()));
            assertThrows(IllegalArgumentException.class, () -> Decision.valueOf(status.name()));
        }
        assertThrows(IllegalArgumentException.class, () -> CancelStatus.valueOf("ROLLED_BACK"));
        assertThrows(NullPointerException.class, () -> CancelStatus.valueOf(null));
    }
}
