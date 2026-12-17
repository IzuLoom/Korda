package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolDef} covering schema retention, UTF-8 byte caps, and redaction. */
final class ToolDefContractTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    /** Verifies exact string retention, equality, hashCode, redacted toString, and UTF-8 caps. */
    @Test
    void preservesExactSchemasAndEnforcesByteBounds() {
        ToolKey key = new ToolKey("o1", "echo", "v1");
        ToolDef def = new ToolDef(key, "Echo tool", ECHO_SCHEMA + " ", Optional.of(ECHO_SCHEMA), true);
        assertEquals(key, def.key());
        assertEquals("Echo tool", def.description());
        assertEquals(ECHO_SCHEMA + " ", def.inputSchemaJson());
        assertEquals(Optional.of(ECHO_SCHEMA), def.outputSchemaJson());
        assertTrue(def.readOnlyHint());
        assertEquals("ToolDef", def.toString());

        ToolDef same = new ToolDef(key, "Echo tool", ECHO_SCHEMA + " ", Optional.of(ECHO_SCHEMA), true);
        ToolDef diff = new ToolDef(key, "Echo tool", ECHO_SCHEMA, Optional.empty(), false);
        assertEquals(def, same);
        assertEquals(def.hashCode(), same.hashCode());
        assertNotEquals(def, diff);
        assertFalse(diff.readOnlyHint());

        // Exact UTF-8 caps: 2048 bytes description, 32768 bytes schema.
        assertEquals(2048, new ToolDef(key, "d".repeat(2048), "s".repeat(32_768),
                Optional.of("o".repeat(32_768)), false).description().length());

        assertThrows(NullPointerException.class, () -> new ToolDef(null, "", ECHO_SCHEMA, Optional.empty(), false));
        assertThrows(NullPointerException.class, () -> new ToolDef(key, null, ECHO_SCHEMA, Optional.empty(), false));
        assertThrows(NullPointerException.class, () -> new ToolDef(key, "", null, Optional.empty(), false));
        assertThrows(NullPointerException.class, () -> new ToolDef(key, "", ECHO_SCHEMA, null, false));

        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "d".repeat(2049), ECHO_SCHEMA, Optional.empty(), false));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "", "", Optional.empty(), false));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "", "s".repeat(32_769), Optional.empty(), false));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "", ECHO_SCHEMA, Optional.of(""), false));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "", ECHO_SCHEMA, Optional.of("o".repeat(32_769)), false));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolDef(key, "bad\uD800", ECHO_SCHEMA, Optional.empty(), false));
    }
}
