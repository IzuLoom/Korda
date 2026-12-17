package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link McpValidation} covering all three static entry points and non-instantiability. */
final class McpValidationContractTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final ToolKey KEY = new ToolKey("o1", "echo", "v1");
    private static final ToolDef DEF = new ToolDef(KEY, "Echo", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
    private static final Instant DEADLINE = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies definition, arguments, and result null checks, VERSION precedence, and happy paths. */
    @Test
    void verifiesStaticValidationEntryPoints() {
        assertDoesNotThrow(() -> McpValidation.definition(DEF));
        assertDoesNotThrow(() -> McpValidation.arguments(
                DEF, new ToolRequest(KEY, "{\"text\":\"ok\"}", "c1", "i1", DEADLINE)));
        assertDoesNotThrow(() -> McpValidation.result(
                DEF,
                new ToolResult(
                        Outcome.SUCCESS,
                        List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                        Optional.of("{\"text\":\"ok\"}"),
                        Optional.of("rcpt-1"))));

        // Null checks raise synchronous NullPointerException.
        assertThrows(NullPointerException.class, () -> McpValidation.definition(null));
        assertThrows(NullPointerException.class, () -> McpValidation.arguments(null,
                new ToolRequest(KEY, "{\"text\":\"ok\"}", "c1", "i1", DEADLINE)));
        assertThrows(NullPointerException.class, () -> McpValidation.arguments(DEF, null));
        assertThrows(NullPointerException.class, () -> McpValidation.result(null,
                new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty())));
        assertThrows(NullPointerException.class, () -> McpValidation.result(DEF, null));

        // Exact key mismatch throws VERSION BEFORE inspecting invalid arguments JSON.
        ToolKey otherKey = new ToolKey("o1", "echo", "v2");
        McpFailure versionFailure = assertThrows(
                McpFailure.class,
                () -> McpValidation.arguments(DEF, new ToolRequest(otherKey, "not-json", "c2", "i2", DEADLINE)));
        assertEquals("VERSION", versionFailure.code());
        assertEquals("local", versionFailure.traceId());
    }

    /** Verifies the private constructor refuses reflective instantiation. */
    @Test
    void preventsInstantiation() throws Exception {
        Constructor<McpValidation> ctor = McpValidation.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        InvocationTargetException ex = assertThrows(InvocationTargetException.class, ctor::newInstance);
        assertInstanceOf(UnsupportedOperationException.class, ex.getCause());
    }
}
