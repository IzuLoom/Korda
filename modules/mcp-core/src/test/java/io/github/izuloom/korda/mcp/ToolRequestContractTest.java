package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolRequest} covering bounds, identifier validation, and redaction. */
final class ToolRequestContractTest {
    private static final ToolKey KEY = new ToolKey("o1", "echo", "v1");
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies accessors, equality, hashCode, redacted toString, and 65536-byte argument limit. */
    @Test
    void verifiesToolRequestContractAndBounds() {
        ToolRequest req = new ToolRequest(KEY, "{\"text\":\"ok\"}", "call_1", "idem-1", DEADLINE);
        assertEquals(KEY, req.key());
        assertEquals("{\"text\":\"ok\"}", req.argumentsJson());
        assertEquals("call_1", req.toolCallId());
        assertEquals("idem-1", req.idempotencyKey());
        assertEquals(DEADLINE, req.deadline());
        assertEquals("ToolRequest", req.toString());

        ToolRequest same = new ToolRequest(KEY, "{\"text\":\"ok\"}", "call_1", "idem-1", DEADLINE);
        ToolRequest other = new ToolRequest(KEY, "{}", "call_2", "idem-1", DEADLINE);
        assertEquals(req, same);
        assertEquals(req.hashCode(), same.hashCode());
        assertNotEquals(req, other);

        assertEquals(65_536, new ToolRequest(KEY, "a".repeat(65_536), "c1", "i1", DEADLINE).argumentsJson().length());

        assertThrows(NullPointerException.class, () -> new ToolRequest(null, "{}", "c1", "i1", DEADLINE));
        assertThrows(NullPointerException.class, () -> new ToolRequest(KEY, null, "c1", "i1", DEADLINE));
        assertThrows(NullPointerException.class, () -> new ToolRequest(KEY, "{}", null, "i1", DEADLINE));
        assertThrows(NullPointerException.class, () -> new ToolRequest(KEY, "{}", "c1", null, DEADLINE));
        assertThrows(NullPointerException.class, () -> new ToolRequest(KEY, "{}", "c1", "i1", null));

        assertThrows(IllegalArgumentException.class, () -> new ToolRequest(KEY, "", "c1", "i1", DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new ToolRequest(KEY, "a".repeat(65_537), "c1", "i1", DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new ToolRequest(KEY, "bad\uDC00", "c1", "i1", DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new ToolRequest(KEY, "{}", "bad.call", "i1", DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new ToolRequest(KEY, "{}", "c1", "bad/idem", DEADLINE));
    }
}
