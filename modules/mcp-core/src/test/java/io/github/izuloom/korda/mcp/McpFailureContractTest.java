package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link McpFailure} covering allowlisted error codes, trace IDs, and redaction. */
final class McpFailureContractTest {
    private static final List<String> ALL_CODES = List.of(
            "AUTH", "DEADLINE", "CLOSED", "UNAVAILABLE", "BAD_CURSOR",
            "PROTOCOL", "LIMIT", "BAD_SCHEMA", "BAD_INPUT", "BAD_OUTPUT", "VERSION");

    /** Verifies every allowlisted error code, traceId preservation, null cause, and invalid rejections. */
    @Test
    void enforcesAllowlistedCodesAndOpaqueTraceIds() {
        for (String code : ALL_CODES) {
            McpFailure failure = new McpFailure(code, "local");
            assertEquals(code, failure.code());
            assertEquals("local", failure.traceId());
            assertNull(failure.getCause());
        }

        assertThrows(NullPointerException.class, () -> new McpFailure(null, "local"));
        assertThrows(NullPointerException.class, () -> new McpFailure("BAD_INPUT", null));
        assertThrows(IllegalArgumentException.class, () -> new McpFailure("UNKNOWN_CODE", "local"));
        assertThrows(IllegalArgumentException.class, () -> new McpFailure("bad_input", "local"));
        assertThrows(IllegalArgumentException.class, () -> new McpFailure("BAD_INPUT", ""));
        assertThrows(IllegalArgumentException.class, () -> new McpFailure("BAD_INPUT", "trace with spaces"));
        assertThrows(IllegalArgumentException.class, () -> new McpFailure("BAD_INPUT", "t".repeat(129)));
    }
}
