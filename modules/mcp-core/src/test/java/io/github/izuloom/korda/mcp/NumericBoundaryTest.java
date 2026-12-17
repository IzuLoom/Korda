package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Rehearsal test suite covering MC08 exact numeric boundary enforcement, duplicate enum rejection,
 * and Unicode scalar string length accounting.
 */
final class NumericBoundaryTest {
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");
    private static final String INTEGER_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"integer\"}},"
                    + "\"required\":[\"v\"],\"additionalProperties\":false}";
    private static final String NUMBER_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"number\"}},"
                    + "\"required\":[\"v\"],\"additionalProperties\":false}";
    private static final String EMOJI_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"s\":{\"type\":\"string\",\"maxLength\":1}},"
                    + "\"required\":[\"s\"],\"additionalProperties\":false}";

    /**
     * Executes MC08 verbatim: tests {@code 1}, {@code 1.0}, {@code 1e0}, {@code 1.5},
     * {@code 1e-999}, {@code 1e309}, and {@code 0.12345678901234567891} against integer and number
     * schemas, duplicate {@code enum: [1, 1.0]}, and {@code maxLength: 1} with {@code U+1F642}.
     */
    @Test
    void mc08EnforcesExactNumericRoundTripDuplicateEnumsAndUnicodeScalars() {
        ToolKey intKey = new ToolKey("origin-a", "num.int", "1");
        ToolDef intDef = new ToolDef(intKey, "Int", INTEGER_SCHEMA, Optional.empty(), true);
        ToolKey numKey = new ToolKey("origin-a", "num.dec", "1");
        ToolDef numDef = new ToolDef(numKey, "Num", NUMBER_SCHEMA, Optional.empty(), true);
        McpValidation.definition(intDef);
        McpValidation.definition(numDef);

        // First three (1, 1.0, 1e0) satisfy both integer and number schemas.
        for (String exactInt : List.of("1", "1.0", "1e0")) {
            assertDoesNotThrow(() -> McpValidation.arguments(
                    intDef, new ToolRequest(intKey, "{\"v\":" + exactInt + "}", "ci", "ii", DEADLINE)));
            assertDoesNotThrow(() -> McpValidation.arguments(
                    numDef, new ToolRequest(numKey, "{\"v\":" + exactInt + "}", "cn", "in", DEADLINE)));
        }

        // 1.5 satisfies number only, rejected by integer.
        assertDoesNotThrow(() -> McpValidation.arguments(
                numDef, new ToolRequest(numKey, "{\"v\":1.5}", "cn15", "in15", DEADLINE)));
        AtomicInteger invocations = new AtomicInteger();
        assertRejectedInput(intDef, "{\"v\":1.5}", invocations);

        // 1e-999, 1e309, 0.12345678901234567891, and exponent > 1024 fail at the Korda boundary.
        for (String lossy : List.of("1e-999", "1e309", "0.12345678901234567891", "1e1025", "1e-1025")) {
            assertRejectedInput(intDef, "{\"v\":" + lossy + "}", invocations);
            assertRejectedInput(numDef, "{\"v\":" + lossy + "}", invocations);
        }
        assertEquals(0, invocations.get(), "Zero invocations permitted for rejected numeric values");

        // Duplicate mathematical enum [1, 1.0] fails BAD_SCHEMA.
        String dupEnumSchema = "{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"number\","
                + "\"enum\":[1,1.0]}},\"additionalProperties\":false}";
        McpFailure dupEnumFailure = assertThrows(
                McpFailure.class,
                () -> McpValidation.definition(
                        new ToolDef(new ToolKey("origin-a", "dup", "1"), "Dup", dupEnumSchema, Optional.empty(), true)));
        assertEquals("BAD_SCHEMA", dupEnumFailure.code());
        assertEquals("local", dupEnumFailure.traceId());

        // Single U+1F642 emoji (two UTF-16 code units, four UTF-8 bytes) counts as one Unicode scalar.
        ToolKey emojiKey = new ToolKey("origin-a", "emoji", "1");
        ToolDef emojiDef = new ToolDef(emojiKey, "Emoji", EMOJI_SCHEMA, Optional.empty(), true);
        McpValidation.definition(emojiDef);
        String oneEmoji = "\uD83D\uDE42";
        assertDoesNotThrow(() -> McpValidation.arguments(
                emojiDef, new ToolRequest(emojiKey, "{\"s\":\"" + oneEmoji + "\"}", "ce1", "ie1", DEADLINE)));
        assertRejectedInput(emojiDef, "{\"s\":\"" + oneEmoji + oneEmoji + "\"}", invocations);
        assertEquals(0, invocations.get());
    }

    /** Verifies {@code json} is rejected with {@code BAD_INPUT/local} without incrementing {@code calls}. */
    private static void assertRejectedInput(ToolDef def, String json, AtomicInteger calls) {
        McpFailure failure = assertThrows(McpFailure.class, () -> {
            McpValidation.arguments(def, new ToolRequest(def.key(), json, "c-rej", "i-rej", DEADLINE));
            calls.incrementAndGet();
        });
        assertEquals("BAD_INPUT", failure.code());
        assertEquals("local", failure.traceId());
    }
}
