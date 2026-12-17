package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolKey} covering MC01 identifier bounds, equality, and redaction. */
final class ToolKeyContractTest {

    /** Verifies component accessors, equality, hashCode, redacted toString, and length boundaries. */
    @Test
    void verifiesToolKeyAccessorsAndBounds() {
        ToolKey key = new ToolKey("origin_1", "tools.echo-1", "1.0.0");
        assertEquals("origin_1", key.origin());
        assertEquals("tools.echo-1", key.name());
        assertEquals("1.0.0", key.version());
        assertEquals("ToolKey", key.toString());

        ToolKey same = new ToolKey("origin_1", "tools.echo-1", "1.0.0");
        ToolKey diffCase = new ToolKey("origin_1", "Tools.echo-1", "1.0.0");
        assertEquals(key, same);
        assertEquals(key.hashCode(), same.hashCode());
        assertNotEquals(key, diffCase);

        assertEquals(128, new ToolKey("o".repeat(128), "n".repeat(128), "v".repeat(128)).name().length());

        assertThrows(NullPointerException.class, () -> new ToolKey(null, "echo", "1"));
        assertThrows(NullPointerException.class, () -> new ToolKey("o", null, "1"));
        assertThrows(NullPointerException.class, () -> new ToolKey("o", "echo", null));

        assertThrows(IllegalArgumentException.class, () -> new ToolKey("o", "a".repeat(129), "1"));
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("o", "echo", ""));
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("o", "echo", "   "));
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("bad.origin", "echo", "1"));
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("o", "bad/name", "1"));
    }
}
