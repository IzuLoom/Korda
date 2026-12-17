package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link Block} covering MC04 allowed content types, surrogates, and redaction. */
final class BlockContractTest {

    /** Verifies text and resource_link admission, equality, redaction, and invalid type rejection. */
    @Test
    void enforcesAllowedTypesAndRedaction() {
        Block text = new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}");
        Block link = new Block("resource_link", "{\"type\":\"resource_link\",\"uri\":\"korda:a\",\"name\":\"a\"}");
        assertEquals("text", text.type());
        assertEquals("{\"type\":\"text\",\"text\":\"ok\"}", text.json());
        assertEquals("Block", text.toString());
        assertEquals("resource_link", link.type());
        assertEquals("Block", link.toString());

        Block sameText = new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}");
        assertEquals(text, sameText);
        assertEquals(text.hashCode(), sameText.hashCode());
        assertNotEquals(text, link);

        assertThrows(NullPointerException.class, () -> new Block(null, "{}"));
        assertThrows(NullPointerException.class, () -> new Block("text", null));
        assertThrows(IllegalArgumentException.class, () -> new Block("image", "{\"type\":\"image\"}"));
        assertThrows(IllegalArgumentException.class, () -> new Block("resource", "{\"type\":\"resource\"}"));
        assertThrows(IllegalArgumentException.class, () -> new Block("text", ""));
        assertThrows(IllegalArgumentException.class, () -> new Block("text", "{\"type\":\"text\",\"text\":\"\uD800\"}"));
    }
}
