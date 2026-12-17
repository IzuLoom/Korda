package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link Invocation} covering MC01/MC05 immutability, identifiers, and redaction. */
final class InvocationContractTest {
    private static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies Invocation preserves snapshotted identity, correlation IDs, equality, and redaction. */
    @Test
    void verifiesInvocationImmutabilityAndRedaction() {
        Set<String> callerScopes = new HashSet<>();
        callerScopes.add("read");
        Identity identity = new Identity("d1", "u1", callerScopes, 2L, EXPIRY);
        ToolRequest request = new ToolRequest(new ToolKey("o1", "echo", "1"), "{\"text\":\"ok\"}", "c1", "i1", EXPIRY);
        Invocation inv = new Invocation(identity, "req_1", "trace-1", request);
        callerScopes.clear();

        assertEquals(Set.of("read"), inv.identity().scopes());
        assertEquals("req_1", inv.requestRef());
        assertEquals("trace-1", inv.traceId());
        assertEquals(request, inv.request());
        assertEquals("Invocation", inv.toString());

        Invocation same = new Invocation(identity, "req_1", "trace-1", request);
        Invocation diff = new Invocation(identity, "req_2", "trace-1", request);
        assertEquals(inv, same);
        assertEquals(inv.hashCode(), same.hashCode());
        assertNotEquals(inv, diff);

        assertThrows(NullPointerException.class, () -> new Invocation(null, "req_1", "trace-1", request));
        assertThrows(NullPointerException.class, () -> new Invocation(identity, null, "trace-1", request));
        assertThrows(NullPointerException.class, () -> new Invocation(identity, "req_1", null, request));
        assertThrows(NullPointerException.class, () -> new Invocation(identity, "req_1", "trace-1", null));

        assertThrows(IllegalArgumentException.class, () -> new Invocation(identity, "", "trace-1", request));
        assertThrows(IllegalArgumentException.class, () -> new Invocation(identity, "req_1", "bad.trace", request));
    }
}
