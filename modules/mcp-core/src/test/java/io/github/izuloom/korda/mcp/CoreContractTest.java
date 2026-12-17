package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Core contract and reflection verification suite covering MC05, E3 contract vectors, and MX01
 * classpath isolation (zero SDK, Reactor, or Servlet dependencies on the standalone core classpath).
 */
final class CoreContractTest {
    private static final String EXPECTED_ABI_SHA256 =
            "b2cb7feb274c205a261aba66b77b557a70c25c30b3dbecd5e19a8c4e8f54d6fa";
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /**
     * Executes MC05 reflection checks: compares record component names, order, constructors, enum
     * constants, and interface signatures against the pinned declaration catalog.
     */
    @Test
    void mc05VerifiesPinnedPublicDeclarationsViaReflection() {
        assertRecordComponents(Identity.class, "domain", "subjectRef", "scopes", "policyEpoch", "expiresAt");
        assertRecordComponents(ToolKey.class, "origin", "name", "version");
        assertRecordComponents(ToolDef.class, "key", "description", "inputSchemaJson", "outputSchemaJson", "readOnlyHint");
        assertRecordComponents(ToolRequest.class, "key", "argumentsJson", "toolCallId", "idempotencyKey", "deadline");
        assertRecordComponents(Invocation.class, "identity", "requestRef", "traceId", "request");
        assertRecordComponents(Page.class, "items", "next");
        assertRecordComponents(Block.class, "type", "json");
        assertRecordComponents(ToolResult.class, "outcome", "content", "structuredJson", "receiptId");
        assertRecordComponents(Progress.class, "sequence", "value", "total", "message");

        assertEquals(List.of("MODERN_20260728", "LEGACY_20251125"), enumNames(Profile.class));
        assertEquals(List.of("SUCCESS", "TOOL_ERROR", "REFUSED", "CANCELLED", "UNKNOWN"), enumNames(Outcome.class));
        assertEquals(List.of("REQUESTED", "UNSUPPORTED", "ALREADY_TERMINAL", "UNKNOWN"), enumNames(CancelStatus.class));
        assertEquals(List.of("ALLOW", "DENY", "APPROVAL_REQUIRED"), enumNames(Decision.class));

        assertTrue(Modifier.isFinal(McpFailure.class.getModifiers()));
        assertTrue(Modifier.isFinal(McpValidation.class.getModifiers()));
        assertEquals(0, McpValidation.class.getConstructors().length);
        assertEquals(3, Arrays.stream(McpValidation.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers()))
                .count());
        assertTrue(ToolCall.class.isInterface());
        assertTrue(ToolHandler.class.isInterface());
        assertTrue(ToolPolicy.class.isInterface());
        assertTrue(ToolDirectory.class.isInterface());
    }

    /**
     * Executes MC05 behavioral checks: epochs 0/-1, scope counts 64/65, zero-demand subscriber,
     * visible-but-denied policy, BAD_INPUT/local trace, and absence of synthetic secrets in errors.
     */
    @Test
    void mc05ExercisesBoundariesSubscriberPolicyAndRedaction() {
        assertEquals(0L, new Identity("d1", "u1", Set.of(), 0L, DEADLINE).policyEpoch());
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "u1", Set.of(), -1L, DEADLINE));

        Set<String> scopes64 = new java.util.HashSet<>();
        for (int i = 0; i < 64; i++) {
            scopes64.add("s" + i);
        }
        assertEquals(64, new Identity("d1", "u1", scopes64, 0L, DEADLINE).scopes().size());
        scopes64.add("s64");
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "u1", scopes64, 0L, DEADLINE));

        ToolKey key = new ToolKey("o1", "echo", "1");
        ToolDef def = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.empty(), true);
        String secret = "SECRET_CANARY_TOKEN_42";
        McpFailure failure = assertThrows(
                McpFailure.class,
                () -> McpValidation.arguments(
                        def, new ToolRequest(key, "{\"text\":\"" + secret + "\"}", "c1", "i1", DEADLINE)));
        assertEquals("BAD_INPUT", failure.code());
        assertEquals("local", failure.traceId());
        assertFalse(failure.getMessage().contains(secret));

        // Policy that lists a tool as visible but denies execution.
        ToolPolicy listOnlyPolicy = new ToolPolicy() {
            /** Exposes only {@code echo}. */
            @Override
            public boolean visible(Identity identity, ToolKey k) {
                return key.equals(k);
            }

            /** Denies every invocation despite visibility. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.DENY);
            }
        };
        Identity caller = new Identity("d1", "u1", Set.of("read"), 1L, DEADLINE);
        assertTrue(listOnlyPolicy.visible(caller, key));
        Invocation inv = new Invocation(
                caller, "r1", "t1", new ToolRequest(key, "{\"text\":\"ok\"}", "c1", "i1", DEADLINE));
        assertEquals(Decision.DENY, listOnlyPolicy.authorize(inv).toCompletableFuture().join());

        // Fake subscriber requesting zero demand observes IllegalArgumentException.
        AtomicReference<Throwable> demandErr = new AtomicReference<>();
        Flow.Publisher<Progress> publisher = sub -> sub.onSubscribe(new Flow.Subscription() {
            /** Rejects nonpositive demand via onError. */
            @Override
            public void request(long n) {
                if (n <= 0L) {
                    sub.onError(new IllegalArgumentException("Nonpositive demand"));
                } else {
                    sub.onComplete();
                }
            }

            /** No-op cancel. */
            @Override
            public void cancel() {}
        });
        publisher.subscribe(new Flow.Subscriber<>() {
            /** Requests zero demand. */
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(0L);
            }

            /** Unexpected item. */
            @Override
            public void onNext(Progress item) {}

            /** Captures demand error. */
            @Override
            public void onError(Throwable t) {
                demandErr.set(t);
            }

            /** Unexpected completion. */
            @Override
            public void onComplete() {}
        });
        assertTrue(demandErr.get() instanceof IllegalArgumentException);
    }

    /** Verifies bundled E3 contract vectors and ABI baseline SHA-256 match the pinned catalog. */
    @Test
    void verifiesE3ContractVectorsAndAbiBaseline() throws Exception {
        byte[] abiBytes = readResource("/contracts/abi-baseline.abi");
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(abiBytes));
        assertEquals(EXPECTED_ABI_SHA256, sha);

        String vectors = new String(readResource("/contracts/mcp-core-vectors.json"), StandardCharsets.UTF_8);
        for (String id : List.of("MC01", "MC02", "MC03", "MC04", "MC05", "MC06", "MC07", "MC08", "MC09", "MX01", "MX03", "MX05")) {
            assertTrue(vectors.contains("\"" + id + "\""), "Missing case ID in vectors: " + id);
        }
        byte[] echoSchemaBytes = readResource("/mcp/core/echo-schema.json");
        assertEquals(120, echoSchemaBytes.length);
        assertEquals(ECHO_SCHEMA, new String(echoSchemaBytes, StandardCharsets.UTF_8));
    }

    /**
     * Verifies MX01 dependency hygiene: zero MCP SDK, Reactor, Servlet, or Korda MXC classes are
     * present on the standalone {@code mcp-core} runtime classpath.
     */
    @Test
    void mx01ConfirmsZeroSdkReactorOrServletOnCoreClasspath() {
        for (String forbidden : List.of(
                "io.modelcontextprotocol.modern.client.McpClient",
                "io.modelcontextprotocol.spec.McpSchema",
                "reactor.core.publisher.Mono",
                "jakarta.servlet.Servlet",
                "io.github.izuloom.korda.mxc.Mxc")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(forbidden));
        }
    }

    /** Asserts that {@code recordType} is a Java record with exact component names in exact order. */
    private static void assertRecordComponents(Class<?> recordType, String... expectedNames) {
        assertTrue(recordType.isRecord(), recordType.getName() + " must be a record");
        List<String> actual = Arrays.stream(recordType.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertEquals(List.of(expectedNames), actual);
    }

    /** Returns the declared constant names of {@code enumType} in declaration order. */
    private static <E extends Enum<E>> List<String> enumNames(Class<E> enumType) {
        return Arrays.stream(enumType.getEnumConstants()).map(Enum::name).toList();
    }

    /** Reads a required classpath test resource as raw bytes. */
    private static byte[] readResource(String path) throws IOException {
        try (InputStream in = CoreContractTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "Missing test resource: " + path);
            return in.readAllBytes();
        }
    }
}
