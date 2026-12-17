package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Constructor and immutability test suite covering MC01 value construction fixtures and secret
 * redaction across all {@code mcp-core} value records.
 */
final class ModelTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");

    /**
     * Executes MC01 verbatim: identity {@code d1/u1}, scopes {@code {read}}, epoch 2, page with one
     * tool, mutate input collections, and reject null Optional, 129-letter name, and empty version.
     */
    @Test
    void mc01SnapshotsCollectionsAndRejectsNullAndMalformedValues() {
        Set<String> inputScopes = new HashSet<>();
        inputScopes.add("read");
        Identity identity = new Identity("d1", "u1", inputScopes, 2L, EXPIRY);

        ToolKey key = new ToolKey("origin-1", "echo", "v1");
        ToolDef def = new ToolDef(key, "Echo tool", ECHO_SCHEMA, Optional.empty(), true);
        List<ToolDef> inputList = new ArrayList<>();
        inputList.add(def);
        Page<ToolDef> page = new Page<>(inputList, Optional.empty());

        inputScopes.clear();
        inputList.clear();

        assertEquals("d1", identity.domain());
        assertEquals("u1", identity.subjectRef());
        assertEquals(Set.of("read"), identity.scopes());
        assertEquals(2L, identity.policyEpoch());
        assertEquals(List.of(def), page.items());
        assertThrows(UnsupportedOperationException.class, () -> identity.scopes().add("write"));
        assertThrows(UnsupportedOperationException.class, () -> page.items().add(def));

        // Null Optional -> NullPointerException.
        assertThrows(NullPointerException.class, () -> new ToolDef(key, "Echo", ECHO_SCHEMA, null, true));
        assertThrows(NullPointerException.class, () -> new Page<>(List.of(def), null));
        assertThrows(NullPointerException.class, () -> new Progress(1L, 1.0d, null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new Progress(1L, 1.0d, Optional.empty(), null));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.SUCCESS, List.of(), null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.SUCCESS, List.of(), Optional.empty(), null));

        // 129-letter name and empty version -> IllegalArgumentException.
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("origin-1", "a".repeat(129), "v1"));
        assertThrows(IllegalArgumentException.class, () -> new ToolKey("origin-1", "echo", ""));
    }

    /** Verifies synthetic secrets placed in records never appear in {@link Object#toString()}. */
    @Test
    void redactsSecretsInAllRecordToStringOutputs() {
        String canary = "CANARY_SECRET_TOKEN_XYZ";
        Identity id = new Identity(canary, canary, Set.of(canary), 1L, EXPIRY);
        ToolKey key = new ToolKey(canary, canary, canary);
        ToolDef def = new ToolDef(key, canary, ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), false);
        ToolRequest req = new ToolRequest(key, "{\"text\":\"" + canary + "\"}", canary, canary, EXPIRY);
        Invocation inv = new Invocation(id, canary, canary, req);
        Page<ToolDef> page = new Page<>(List.of(def), Optional.of(canary));
        Block block = new Block("text", "{\"type\":\"text\",\"text\":\"" + canary + "\"}");
        ToolResult res = new ToolResult(Outcome.SUCCESS, List.of(block),
                Optional.of("{\"text\":\"" + canary + "\"}"), Optional.of(canary));
        Progress progress = new Progress(1L, 0.5d, Optional.of(1.0d), Optional.of(canary));

        for (Object record : List.of(id, key, def, req, inv, page, block, res, progress)) {
            String text = record.toString();
            assertEquals(record.getClass().getSimpleName(), text);
            assertFalse(text.contains(canary));
            assertTrue(text.length() > 0);
        }
    }
}
