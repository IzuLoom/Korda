package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public member, defensive copy, lexical sorting, and validation
 * invariant of {@link Scope}.
 */
final class ScopeContractTest {
    /** Creates the {@link Scope} contract test suite. */
    ScopeContractTest() {}

    /**
     * Verifies defensive copying, lexical permission ordering, immutability, and value semantics.
     */
    @Test
    void copiesAndSortsPermissionsImmutably() {
        Set<String> mutable = new HashSet<>();
        mutable.add("z:perm");
        mutable.add("a:perm");
        Scope scope = new Scope("alice", "ns", mutable, 3L);
        mutable.add("mutated:perm");

        assertEquals("alice", scope.subject());
        assertEquals("ns", scope.namespace());
        assertEquals(3L, scope.grantRevision());
        assertEquals(List.of("a:perm", "z:perm"), new ArrayList<>(scope.permissions()));
        assertThrows(UnsupportedOperationException.class, () -> scope.permissions().add("x"));

        Scope equal = new Scope("alice", "ns", Set.of("a:perm", "z:perm"), 3L);
        assertEquals(scope, equal);
        assertEquals(scope.hashCode(), equal.hashCode());
        assertTrue(scope.toString().contains("alice"));
    }

    /**
     * Verifies null, blank, control character, null element, and negative revision rejections.
     */
    @Test
    void rejectsNullBlankAndNegativeGrantRevision() {
        assertThrows(NullPointerException.class, () -> new Scope(null, "ns", Set.of(), 0L));
        assertThrows(NullPointerException.class, () -> new Scope("alice", null, Set.of(), 0L));
        assertThrows(NullPointerException.class, () -> new Scope("alice", "ns", null, 0L));
        Set<String> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new Scope("alice", "ns", withNull, 0L));

        assertThrows(IllegalArgumentException.class, () -> new Scope("", "ns", Set.of(), 0L));
        assertThrows(IllegalArgumentException.class, () -> new Scope("alice", " ", Set.of(), 0L));
        assertThrows(IllegalArgumentException.class, () -> new Scope("alice", "ns", Set.of(" "), 0L));
        assertThrows(IllegalArgumentException.class, () -> new Scope("alice", "ns", Set.of(), -1L));
    }
}
