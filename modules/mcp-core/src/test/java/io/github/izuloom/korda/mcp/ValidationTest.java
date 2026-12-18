package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.izuloom.korda.mcp.internal.SchemaSet;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Validation suite covering MC02, MC03, and MC06: strict JSON preflight, offline schema subset
 * enforcement, zero external resolution against a live loopback server, framed schema digest
 * sensitivity, and 257-entry concurrent LRU cache eviction across 16 threads.
 */
final class ValidationTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /** Ensures every validation entry point interprets bytes exclusively as UTF-8 JSON. */
    @Test
    void rejectsRawNulPaddingWithoutReinterpretingTheDocument() {
        ToolKey key = new ToolKey("origin-a", "echo", "1");
        ToolDef def = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        String json = "{\"text\":\"ok\"}";
        for (var charset : List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE,
                StandardCharsets.UTF_32LE, StandardCharsets.UTF_32BE)) {
            String padded = new String(json.getBytes(charset), StandardCharsets.UTF_8);
            String schema = new String(ECHO_SCHEMA.getBytes(charset), StandardCharsets.UTF_8);
            ToolDef invalid = new ToolDef(key, "Echo", schema, Optional.empty(), true);
            ToolRequest request = new ToolRequest(key, padded, "call", "op", DEADLINE);
            ToolResult result = new ToolResult(Outcome.SUCCESS, List.of(), Optional.of(padded), Optional.empty());
            assertEquals("BAD_SCHEMA", assertThrows(McpFailure.class, () -> McpValidation.definition(invalid)).code());
            assertEquals("BAD_INPUT", assertThrows(McpFailure.class, () -> McpValidation.arguments(def, request)).code());
            assertEquals("BAD_OUTPUT", assertThrows(McpFailure.class, () -> McpValidation.result(def, result)).code());
        }
        McpValidation.arguments(def, new ToolRequest(key, "{\"text\":\"\\u0000\"}", "call", "op", DEADLINE));
    }

    /**
     * Executes MC02: accepts {@code {"text":"ok"}} and rejects empty object, literal null, five
     * letters, undeclared field, duplicate text keys, and trailing input with {@code BAD_INPUT},
     * zero handler calls, and zero leaked argument values.
     */
    @Test
    void mc02ValidatesEchoArgumentsAndRedactsFailures() {
        ToolKey key = new ToolKey("origin-a", "echo", ECHO_VERSION);
        ToolDef echoDef = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.empty(), true);
        McpValidation.definition(echoDef);

        assertDoesNotThrow(() -> McpValidation.arguments(
                echoDef, new ToolRequest(key, "{\"text\":\"ok\"}", "c1", "i1", DEADLINE)));

        String secret = "SECRET_ARG_LEAK_CHECK";
        List<String> invalidInputs = List.of(
                "{}",
                "null",
                "{\"text\":\"12345\"}",
                "{\"text\":\"ok\",\"extra\":1}",
                "{\"text\":\"ok\",\"text\":\"no\"}",
                "{\"text\":\"ok\"} {\"trailing\":true}",
                "{\"text\":\"" + secret + "\"}");

        AtomicInteger handlerCalls = new AtomicInteger();
        for (int i = 0; i < invalidInputs.size(); i++) {
            String raw = invalidInputs.get(i);
            McpFailure failure = assertThrows(McpFailure.class, () -> {
                McpValidation.arguments(echoDef, new ToolRequest(key, raw, "c-inv", "i-inv", DEADLINE));
                handlerCalls.incrementAndGet();
            });
            assertEquals("BAD_INPUT", failure.code());
            assertEquals("local", failure.traceId());
            assertNull(failure.getCause());
            assertFalse(failure.getMessage().contains(secret));
            assertFalse(failure.getMessage().contains("12345"));
            assertFalse(failure.getMessage().contains("extra"));
        }
        assertEquals(0, handlerCalls.get());
    }

    /**
     * Executes MC03: rejects network {@code $ref}, regex {@code pattern}, and {@code x-mcp-header}
     * with {@code BAD_SCHEMA} and zero requests to a live loopback HTTP server; then mounts 257
     * distinct valid schemas, revisits the first after eviction, and repeats across 16 threads.
     */
    @Test
    void mc03RejectsForbiddenSchemasOfflineAndSurvivesConcurrentEviction() throws Exception {
        AtomicInteger httpRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            httpRequests.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String remoteRef = "{\"type\":\"object\",\"$ref\":\"http://127.0.0.1:" + port + "/schema.json\"}";
            String regexSchema = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\","
                    + "\"pattern\":\"^[a-z]+$\"}},\"additionalProperties\":false}";
            String headerSchema = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\","
                    + "\"x-mcp-header\":\"Authorization\"}},\"additionalProperties\":false}";

            ToolKey key = new ToolKey("origin-a", "bad", "1");
            for (String forbidden : List.of(remoteRef, regexSchema, headerSchema)) {
                McpFailure failure = assertThrows(
                        McpFailure.class,
                        () -> McpValidation.definition(new ToolDef(key, "Bad", forbidden, Optional.empty(), false)));
                assertEquals("BAD_SCHEMA", failure.code());
                assertEquals("local", failure.traceId());
            }
            assertEquals(0, httpRequests.get(), "Offline schema validation must issue zero network requests");
        } finally {
            server.stop(0);
        }

        // Mount 257 distinct valid schemas, verify cache cap <= 256, revisit first, and run on 16 threads.
        List<ToolDef> defs = new ArrayList<>(257);
        for (int i = 0; i < 257; i++) {
            String prop = "p" + i;
            String schema = "{\"type\":\"object\",\"properties\":{\"" + prop
                    + "\":{\"type\":\"string\",\"maxLength\":6}},\"required\":[\"" + prop
                    + "\"],\"additionalProperties\":false}";
            ToolDef def = new ToolDef(new ToolKey("origin-a", "t" + i, "v" + i), "T" + i, schema,
                    Optional.empty(), true);
            McpValidation.definition(def);
            defs.add(def);
        }
        assertTrue(SchemaSet.cacheSize() <= SchemaSet.MAX_CACHE_ENTRIES);

        // Revisit evicted first schema.
        ToolDef first = defs.get(0);
        assertDoesNotThrow(() -> McpValidation.arguments(
                first, new ToolRequest(first.key(), "{\"p0\":\"ok\"}", "c0", "i0", DEADLINE)));

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int tid = t;
                futures.add(pool.submit(new ConcurrentValidationWorker(defs, tid)));
            }
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(SchemaSet.cacheSize() <= SchemaSet.MAX_CACHE_ENTRIES);
    }

    /**
     * Executes MC06: framed 120-byte echo schema digest vs appended ASCII space, forbidden keywords
     * nested under inner objects, duplicate nested keys, trailing document, 65-character number,
     * 33-level object, ordinary property named {@code text}, and escaped Unicode crossing UTF-8 bounds.
     */
    @Test
    void mc06VerifiesFramedDigestNestedForbiddenKeywordsAndStrictLimits() {
        assertEquals(120, ECHO_SCHEMA.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(ECHO_VERSION, SchemaSet.framedSchemaVersion(ECHO_SCHEMA, Optional.empty()));
        String spacedVersion = SchemaSet.framedSchemaVersion(ECHO_SCHEMA + " ", Optional.empty());
        assertNotEquals(ECHO_VERSION, spacedVersion);

        ToolKey key = new ToolKey("origin-a", "nested", "1");
        List<String> nestedForbidden = List.of(
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\",\"$ref\":\"#/$defs/x\"}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\",\"properties\":"
                        + "{\"s\":{\"type\":\"string\",\"pattern\":\"a+\"}},\"additionalProperties\":false}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\",\"properties\":"
                        + "{\"s\":{\"type\":\"string\",\"format\":\"uri\"}},\"additionalProperties\":false}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\",\"x-mcp-header\":\"X-Secret\","
                        + "\"additionalProperties\":false}},\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"object\",\"oneOf\":[]}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"arr\":{\"type\":\"array\"}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"s\":{\"type\":\"string\",\"minLength\":5,\"maxLength\":2}},"
                        + "\"additionalProperties\":false}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"required\":[\"missing\"]}");
        for (String badSchema : nestedForbidden) {
            McpFailure failure = assertThrows(
                    McpFailure.class,
                    () -> McpValidation.definition(new ToolDef(key, "Nested", badSchema, Optional.empty(), false)));
            assertEquals("BAD_SCHEMA", failure.code());
            assertEquals("local", failure.traceId());
        }

        // Duplicate nested keys, trailing document, 65-char number, 33-level object -> BAD_INPUT.
        ToolDef nestedDef = new ToolDef(
                key,
                "Nested",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"object\",\"properties\":"
                        + "{\"k\":{\"type\":\"integer\"}},\"additionalProperties\":false}},"
                        + "\"additionalProperties\":false}",
                Optional.empty(),
                true);
        McpValidation.definition(nestedDef);

        assertBadInput(nestedDef, "{\"a\":{\"k\":1,\"k\":2}}");
        assertBadInput(nestedDef, "{\"a\":{\"k\":1}}{}");
        assertBadInput(nestedDef, "{\"a\":{\"k\":" + "9".repeat(65) + "}}");

        // 32 nested objects accepted, 33 nested objects rejected with BAD_INPUT.
        String openObjectSchema = "{\"type\":\"object\",\"properties\":{}}";
        ToolDef depthDef = new ToolDef(new ToolKey("origin-a", "depth", "1"), "Depth", openObjectSchema,
                Optional.empty(), true);
        McpValidation.definition(depthDef);
        assertDoesNotThrow(() -> McpValidation.arguments(
                depthDef, new ToolRequest(depthDef.key(), buildNestedObjectJson(32), "d32", "i32", DEADLINE)));
        assertBadInput(depthDef, buildNestedObjectJson(33));

        // Schema itself exceeding JSON depth 32 (17 nested schema levels = 33 JSON containers) fails BAD_SCHEMA.
        McpFailure deepSchemaFailure = assertThrows(
                McpFailure.class,
                () -> McpValidation.definition(
                        new ToolDef(key, "DeepSchema", buildNestedObjectSchema(17), Optional.empty(), false)));
        assertEquals("BAD_SCHEMA", deepSchemaFailure.code());
        assertEquals("local", deepSchemaFailure.traceId());

        // Ordinary property named "text" and escaped Unicode crossing UTF-8 byte boundary.
        ToolDef echoDef = new ToolDef(new ToolKey("origin-a", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA,
                Optional.empty(), true);
        // "\u00e9" is 1 scalar (2 UTF-8 bytes), 4 of them = 4 scalars (8 UTF-8 bytes) <= maxLength 4.
        assertDoesNotThrow(() -> McpValidation.arguments(
                echoDef, new ToolRequest(echoDef.key(), "{\"text\":\"\\u00e9\\u00e9\\u00e9\\u00e9\"}", "u1", "i1", DEADLINE)));
        // 5 escaped scalars exceeds maxLength 4.
        assertBadInput(echoDef, "{\"text\":\"\\u00e9\\u00e9\\u00e9\\u00e9\\u00e9\"}");
        // Escaped unpaired surrogate rejected.
        assertBadInput(echoDef, "{\"text\":\"\\uD800\"}");
    }

    /** Asserts that validating {@code argsJson} against {@code def} fails with {@code BAD_INPUT/local}. */
    private static void assertBadInput(ToolDef def, String argsJson) {
        McpFailure failure = assertThrows(
                McpFailure.class,
                () -> McpValidation.arguments(def, new ToolRequest(def.key(), argsJson, "c1", "i1", DEADLINE)));
        assertEquals("BAD_INPUT", failure.code());
        assertEquals("local", failure.traceId());
    }

    /** Builds a nested closed object schema of {@code levels} container levels. */
    private static String buildNestedObjectSchema(int levels) {
        String current = "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";
        for (int i = 1; i < levels; i++) {
            current = "{\"type\":\"object\",\"properties\":{\"a\":" + current + "},\"additionalProperties\":false}";
        }
        return current;
    }

    /** Builds a nested JSON object of {@code levels} open braces. */
    private static String buildNestedObjectJson(int levels) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < levels; i++) {
            sb.append("{\"a\":");
        }
        sb.append("{}");
        for (int i = 1; i < levels; i++) {
            sb.append('}');
        }
        return sb.toString();
    }

    /** Worker validating matching and mismatched schemas across 16 concurrent threads. */
    private static final class ConcurrentValidationWorker implements Callable<Void> {
        private final List<ToolDef> defs;
        private final int threadId;

        /** Creates a worker targeting {@code defs} with stride determined by {@code threadId}. */
        private ConcurrentValidationWorker(List<ToolDef> defs, int threadId) {
            this.defs = defs;
            this.threadId = threadId;
        }

        /** Executes positive and cross-schema negative validations concurrently. */
        @Override
        public Void call() {
            for (int round = 0; round < 32; round++) {
                int idx = (threadId * 19 + round) % defs.size();
                ToolDef target = defs.get(idx);
                McpValidation.arguments(
                        target,
                        new ToolRequest(target.key(), "{\"p" + idx + "\":\"ok\"}", "c-" + threadId, "i-" + round, DEADLINE));

                int other = (idx + 1) % defs.size();
                McpFailure mismatch = assertThrows(
                        McpFailure.class,
                        () -> McpValidation.arguments(
                                target,
                                new ToolRequest(target.key(), "{\"p" + other + "\":\"ok\"}", "cx", "ix", DEADLINE)));
                assertEquals("BAD_INPUT", mismatch.code());
                assertEquals("local", mismatch.traceId());
            }
            return null;
        }
    }
}
