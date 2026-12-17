package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link Decision} covering MC05 enum names, order, and strict lookup. */
final class DecisionContractTest {

    /** Verifies Decision constants, declaration order, and strict valueOf behavior. */
    @Test
    void verifiesDecisionEnumContract() {
        assertArrayEquals(
                new Decision[] {Decision.ALLOW, Decision.DENY, Decision.APPROVAL_REQUIRED},
                Decision.values());
        assertEquals(Decision.ALLOW, Decision.valueOf("ALLOW"));
        assertEquals(Decision.DENY, Decision.valueOf("DENY"));
        assertEquals(Decision.APPROVAL_REQUIRED, Decision.valueOf("APPROVAL_REQUIRED"));
        assertThrows(IllegalArgumentException.class, () -> Decision.valueOf("allow"));
        assertThrows(IllegalArgumentException.class, () -> Decision.valueOf("GRANT"));
        assertThrows(NullPointerException.class, () -> Decision.valueOf(null));
    }
}
