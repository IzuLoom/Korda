package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link Identity} covering MC01 and MC05 immutability, bounds, and redaction. */
final class IdentityContractTest {
    private static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies defensive snapshotting, immutability, equality, hashCode, and redacted toString. */
    @Test
    void snapshotsScopesAndRedactsDiagnostics() {
        Set<String> mutable = new HashSet<>();
        mutable.add("read");
        mutable.add("mcp:tools.echo/v1");
        Identity first = new Identity("d1", "u1", mutable, 2L, EXPIRY);
        mutable.clear();

        assertEquals("d1", first.domain());
        assertEquals("u1", first.subjectRef());
        assertEquals(Set.of("read", "mcp:tools.echo/v1"), first.scopes());
        assertEquals(2L, first.policyEpoch());
        assertEquals(EXPIRY, first.expiresAt());
        assertEquals("Identity", first.toString());
        assertThrows(UnsupportedOperationException.class, () -> first.scopes().add("write"));

        Identity equal = new Identity("d1", "u1", Set.of("read", "mcp:tools.echo/v1"), 2L, EXPIRY);
        Identity different = new Identity("d1", "u2", Set.of("read", "mcp:tools.echo/v1"), 2L, EXPIRY);
        assertEquals(first, equal);
        assertEquals(first.hashCode(), equal.hashCode());
        assertNotEquals(first, different);
    }

    /** Verifies epoch 0 vs -1, empty and 64 vs 65 scopes, identifier bounds, and null rejections. */
    @Test
    void enforcesBoundsAndNullRejections() {
        Identity emptyScopes = new Identity("d1", "u1", Set.of(), 0L, EXPIRY);
        assertEquals(0L, emptyScopes.policyEpoch());
        assertEquals(Set.of(), emptyScopes.scopes());
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "u1", Set.of(), -1L, EXPIRY));

        Set<String> maxScopes = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            maxScopes.add("scope:" + i);
        }
        assertEquals(64, new Identity("d1", "u1", maxScopes, 1L, EXPIRY).scopes().size());

        maxScopes.add("scope:64");
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "u1", maxScopes, 1L, EXPIRY));

        Set<String> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new Identity(null, "u1", Set.of(), 0L, EXPIRY));
        assertThrows(NullPointerException.class, () -> new Identity("d1", null, Set.of(), 0L, EXPIRY));
        assertThrows(NullPointerException.class, () -> new Identity("d1", "u1", null, 0L, EXPIRY));
        assertThrows(NullPointerException.class, () -> new Identity("d1", "u1", withNull, 0L, EXPIRY));
        assertThrows(NullPointerException.class, () -> new Identity("d1", "u1", Set.of(), 0L, null));

        assertThrows(IllegalArgumentException.class, () -> new Identity("", "u1", Set.of(), 0L, EXPIRY));
        assertThrows(IllegalArgumentException.class, () -> new Identity("a".repeat(129), "u1", Set.of(), 0L, EXPIRY));
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "bad.sub", Set.of(), 0L, EXPIRY));
        assertThrows(IllegalArgumentException.class, () -> new Identity("d1", "u1", Set.of("bad scope"), 0L, EXPIRY));
    }
}
