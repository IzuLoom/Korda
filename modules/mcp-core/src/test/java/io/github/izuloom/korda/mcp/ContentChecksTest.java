package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Content and serialized-result budget suite covering MC04, MC07, and MC09 across both
 * {@code en-US} and {@code tr-TR} locales.
 */
final class ContentChecksTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ACCEPTED_262144_SHA256 =
            "5740431a120a417bd778a7008ee166341de0e1c51a4276fdd21a1ee120a50e99";
    private static final String REJECTED_262145_SHA256 =
            "df792cc22caaff8132d7d4c1db20b30038616f80c8fd05656b8107f9c2929fd7";
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /**
     * Executes MC04: rejects image type, missing required structured data, 65 blocks, depth 33,
     * and isolated surrogates; accepts one matching text block with {@code {"text":"ok"}}.
     */
    @Test
    void mc04RejectsInvalidResultsAndAcceptsMatchingStructuredResult() {
        ToolKey key = new ToolKey("origin-a", "echo", "1");
        ToolDef echoDef = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        McpValidation.definition(echoDef);

        // Text block claiming image type: rejected by constructor or BAD_OUTPUT on wire mismatch.
        assertThrows(IllegalArgumentException.class, () -> new Block("image", "{\"type\":\"image\"}"));
        Block mismatchedWire = new Block("text", "{\"type\":\"image\",\"text\":\"ok\"}");
        assertBadOutput(echoDef, new ToolResult(
                Outcome.SUCCESS, List.of(mismatchedWire), Optional.of("{\"text\":\"ok\"}"), Optional.empty()));

        // Required structured output absent on SUCCESS -> BAD_OUTPUT.
        Block okBlock = new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}");
        assertBadOutput(echoDef, new ToolResult(Outcome.SUCCESS, List.of(okBlock), Optional.empty(), Optional.empty()));

        // 65 blocks rejected at construction.
        List<Block> blocks65 = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            blocks65.add(okBlock);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ToolResult(Outcome.SUCCESS, blocks65, Optional.of("{\"text\":\"ok\"}"), Optional.empty()));

        // Depth 33 in structured output -> BAD_OUTPUT.
        String depth33 = "{\"a\":".repeat(32) + "{}" + "}".repeat(32);
        ToolDef openObjDef = new ToolDef(key, "Open", ECHO_SCHEMA,
                Optional.of("{\"type\":\"object\",\"properties\":{}}"), true);
        assertBadOutput(openObjDef, new ToolResult(Outcome.SUCCESS, List.of(okBlock), Optional.of(depth33), Optional.empty()));

        // Isolated raw surrogate rejected at construction; escaped surrogate rejected with BAD_OUTPUT.
        assertThrows(IllegalArgumentException.class,
                () -> new Block("text", "{\"type\":\"text\",\"text\":\"\uD800\"}"));
        Block escapedSurrogate = new Block("text", "{\"type\":\"text\",\"text\":\"\\uD800\"}");
        assertBadOutput(echoDef, new ToolResult(
                Outcome.SUCCESS, List.of(escapedSurrogate), Optional.of("{\"text\":\"ok\"}"), Optional.empty()));

        // Valid result survives round trip with exact fields.
        ToolResult valid = new ToolResult(
                Outcome.SUCCESS, List.of(okBlock), Optional.of("{\"text\":\"ok\"}"), Optional.of("rcpt-42"));
        assertDoesNotThrow(() -> McpValidation.result(echoDef, valid));
        assertEquals(Outcome.SUCCESS, valid.outcome());
        assertEquals(List.of(okBlock), valid.content());
        assertEquals(Optional.of("{\"text\":\"ok\"}"), valid.structuredJson());
        assertEquals(Optional.of("rcpt-42"), valid.receiptId());
    }

    /**
     * Executes MC07 and MC09 across {@code en-US} and {@code tr-TR} locales: verifies exact
     * 262144-byte accepted result and 262145-byte rejected result with fixed SHA-256 digests,
     * embedded unsupported binary block rejection, and 4096 vs 4097 node argument bounds.
     */
    @Test
    void mc07AndMc09EnforceExactResultBytesNodeBudgetAndLocales() throws Exception {
        Locale original = Locale.getDefault();
        try {
            for (Locale locale : List.of(Locale.forLanguageTag("en-US"), Locale.forLanguageTag("tr-TR"))) {
                Locale.setDefault(locale);
                verifyBudgetAndBlocksInCurrentLocale();
            }
        } finally {
            Locale.setDefault(original);
        }
    }

    /** Executes MC07/MC09 assertions under the currently configured JVM default locale. */
    private static void verifyBudgetAndBlocksInCurrentLocale() throws Exception {
        ToolKey key = new ToolKey("origin-a", "echo", "1");
        ToolDef noOutDef = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.empty(), true);
        McpValidation.definition(noOutDef);

        Block full = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_536) + "\"}");
        Block lastAccepted = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_399) + "\"}");
        Block lastRejected = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_400) + "\"}");

        ToolResult accepted = new ToolResult(
                Outcome.SUCCESS, List.of(full, full, full, lastAccepted), Optional.empty(), Optional.empty());
        ToolResult rejected = new ToolResult(
                Outcome.SUCCESS, List.of(full, full, full, lastRejected), Optional.empty(), Optional.empty());

        byte[] acceptedBytes = encodeLogicalResult(accepted);
        byte[] rejectedBytes = encodeLogicalResult(rejected);
        assertEquals(262_144, acceptedBytes.length);
        assertEquals(262_145, rejectedBytes.length);
        assertEquals(ACCEPTED_262144_SHA256, sha256(acceptedBytes));
        assertEquals(REJECTED_262145_SHA256, sha256(rejectedBytes));

        assertDoesNotThrow(() -> McpValidation.result(noOutDef, accepted));
        assertBadOutput(noOutDef, rejected);

        // Single string exceeding 65536 bytes fails BAD_OUTPUT even when total < 262144.
        Block oversizedString = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_537) + "\"}");
        assertBadOutput(noOutDef, new ToolResult(
                Outcome.SUCCESS, List.of(oversizedString), Optional.empty(), Optional.empty()));

        // Valid inert resource link accepted; embedded unsupported binary block rejected BAD_OUTPUT.
        Block validLink = new Block(
                "resource_link",
                "{\"type\":\"resource_link\",\"uri\":\"korda:sample\",\"name\":\"sample\",\"mimeType\":\"text/plain\"}");
        assertDoesNotThrow(() -> McpValidation.result(
                noOutDef, new ToolResult(Outcome.SUCCESS, List.of(validLink), Optional.empty(), Optional.empty())));

        Block embeddedBinary = new Block(
                "resource_link",
                "{\"type\":\"resource\",\"resource\":{\"uri\":\"korda:sample\",\"mimeType\":\"application/octet-stream\",\"blob\":\"AQID\"}}");
        assertBadOutput(noOutDef, new ToolResult(
                Outcome.SUCCESS, List.of(embeddedBinary), Optional.empty(), Optional.empty()));

        Block javascriptLink = new Block(
                "resource_link",
                "{\"type\":\"resource_link\",\"uri\":\"javascript:alert(1)\",\"name\":\"evil\"}");
        assertBadOutput(noOutDef, new ToolResult(
                Outcome.SUCCESS, List.of(javascriptLink), Optional.empty(), Optional.empty()));

        // MC09 node cap: 4094 zeros -> 4096 nodes (accepted); 4095 zeros -> 4097 nodes (BAD_INPUT).
        String arraySchema = "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"array\","
                + "\"items\":{\"type\":\"integer\"}}},\"required\":[\"n\"],\"additionalProperties\":false}";
        ToolKey arrKey = new ToolKey("origin-a", "nodes", "1");
        ToolDef arrDef = new ToolDef(arrKey, "Nodes", arraySchema, Optional.empty(), true);
        McpValidation.definition(arrDef);

        assertDoesNotThrow(() -> McpValidation.arguments(
                arrDef, new ToolRequest(arrKey, zeroArrayJson(4094), "n4094", "i4094", DEADLINE)));
        McpFailure overNodes = assertThrows(
                McpFailure.class,
                () -> McpValidation.arguments(
                        arrDef, new ToolRequest(arrKey, zeroArrayJson(4095), "n4095", "i4095", DEADLINE)));
        assertEquals("BAD_INPUT", overNodes.code());
        assertEquals("local", overNodes.traceId());
    }

    /** Exercises the shared byte limit across optional fields, multibyte text and raw whitespace. */
    @Test
    void chargesUtf8AndOptionalFieldsBeforeParsing() {
        ToolDef def = new ToolDef(new ToolKey("app", "echo", "v1"), "Echo", ECHO_SCHEMA,
                Optional.of(ECHO_SCHEMA), true);
        List<Block> blocks = List.of(new Block("text", "{\"type\":\"text\",\"text\":\"á汉🙂\"}"));
        String raw = "{\"text\":\"ok\"}";
        ToolResult base = new ToolResult(Outcome.SUCCESS, blocks, Optional.of(raw), Optional.of("ref-1"));
        String padded = raw + " ".repeat(262_144 - encodeLogicalResult(base).length);
        McpValidation.result(def, new ToolResult(Outcome.SUCCESS, blocks, Optional.of(padded), base.receiptId()));
        assertBadOutput(def, new ToolResult(Outcome.SUCCESS, blocks, Optional.of(padded), Optional.of("ref-10")));
        assertBadOutput(def, new ToolResult(Outcome.SUCCESS, blocks, Optional.of(" " + padded), base.receiptId()));
    }

    /**
     * Independently serializes the logical result for the byte and digest oracles.
     *
     * @param result bounded fixture with validated ASCII outcome and receipt
     * @return exact UTF-8 bytes including optional fields and raw whitespace
     */
    private static byte[] encodeLogicalResult(ToolResult result) {
        String blocks = result.content().stream().map(Block::json).collect(Collectors.joining(","));
        String json = "{\"outcome\":\"" + result.outcome().name() + "\",\"content\":[" + blocks + "]"
                + result.structuredJson().map(raw -> ",\"structuredJson\":" + raw).orElse("")
                + result.receiptId().map(id -> ",\"receiptId\":\"" + id + "\"").orElse("") + "}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    /** Asserts that {@link McpValidation#result(ToolDef, ToolResult)} throws {@code BAD_OUTPUT/local}. */
    private static void assertBadOutput(ToolDef def, ToolResult result) {
        McpFailure failure = assertThrows(McpFailure.class, () -> McpValidation.result(def, result));
        assertEquals("BAD_OUTPUT", failure.code());
        assertEquals("local", failure.traceId());
    }

    /** Encodes {@code {"n":[0,0,...,0]}} with {@code zeros} array elements. */
    private static String zeroArrayJson(int zeros) {
        StringBuilder sb = new StringBuilder(10 + zeros * 2);
        sb.append("{\"n\":[");
        for (int i = 0; i < zeros; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('0');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** Computes lowercase hexadecimal SHA-256 of {@code bytes}. */
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
