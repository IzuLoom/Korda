package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolDirectory} covering MS01 filtering, ASCII ordering, and BAD_CURSOR. */
final class ToolDirectoryContractTest {
    private static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

    /** Verifies visibility filtering before ASCII sorting, exact resolve, and BAD_CURSOR rejection. */
    @Test
    void filtersBeforeSortingAndRejectsInvalidCursor() {
        ToolDef defB = new ToolDef(new ToolKey("o1", "bb", "1"), "B", SCHEMA, Optional.empty(), true);
        ToolDef defA = new ToolDef(new ToolKey("o1", "aa", "1"), "A", SCHEMA, Optional.empty(), true);

        Identity userA = new Identity("d1", "uA", Set.of("tool:aa", "tool:bb"), 1L, EXPIRY);
        Identity userB = new Identity("d1", "uB", Set.of("tool:bb"), 1L, EXPIRY);

        ToolPolicy policy = new NameScopePolicy();
        ToolDirectory directory = new InMemoryDirectory(List.of(defB, defA), policy);

        Page<ToolDef> pageA = directory.listFor(userA, Optional.empty());
        assertEquals(List.of("aa", "bb"), pageA.items().stream().map(d -> d.key().name()).toList());
        assertEquals(Optional.empty(), pageA.next());

        Page<ToolDef> pageB = directory.listFor(userB, Optional.empty());
        assertEquals(List.of("bb"), pageB.items().stream().map(d -> d.key().name()).toList());

        // Hidden and missing tools both resolve to Optional.empty() identically.
        assertEquals(Optional.empty(), directory.resolve(userB, defA.key()));
        assertEquals(Optional.empty(), directory.resolve(userB, new ToolKey("o1", "missing", "1")));
        assertEquals(Optional.of(defB), directory.resolve(userB, defB.key()));
        // Wrong version fails full key equality.
        assertEquals(Optional.empty(), directory.resolve(userB, new ToolKey("o1", "bb", "2")));

        McpFailure badCursor = assertThrows(
                McpFailure.class, () -> directory.listFor(userB, Optional.of("stale-cursor")));
        assertEquals("BAD_CURSOR", badCursor.code());
        assertTrue(!badCursor.traceId().isEmpty());
    }

    /** Policy granting visibility for {@code tool:<name>} scopes while denying execution. */
    private static final class NameScopePolicy implements ToolPolicy {
        /** Returns true iff {@code identity} holds {@code tool:<key.name()>}. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return identity.scopes().contains("tool:" + key.name());
        }

        /** Always denies execution to reinforce visibility/grant separation. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(Decision.DENY);
        }
    }

    /** Local immutable {@link ToolDirectory} double enforcing filtering before ASCII sort. */
    private static final class InMemoryDirectory implements ToolDirectory {
        private final List<ToolDef> catalog;
        private final ToolPolicy policy;

        /** Creates a directory backed by an immutable snapshot of {@code defs}. */
        private InMemoryDirectory(List<ToolDef> defs, ToolPolicy policy) {
            this.catalog = List.copyOf(defs);
            this.policy = policy;
        }

        /** Filters visible tools, sorts by ASCII name, and rejects unknown cursors with BAD_CURSOR. */
        @Override
        public Page<ToolDef> listFor(Identity identity, Optional<String> cursor) {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(cursor, "cursor");
            if (cursor.isPresent()) {
                throw new McpFailure("BAD_CURSOR", "local");
            }
            List<ToolDef> visible = catalog.stream()
                    .filter(d -> policy.visible(identity, d.key()))
                    .sorted(Comparator.comparing(d -> d.key().name()))
                    .toList();
            return new Page<>(visible, Optional.empty());
        }

        /** Resolves exact key equality under current visibility. */
        @Override
        public Optional<ToolDef> resolve(Identity identity, ToolKey key) {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(key, "key");
            if (!policy.visible(identity, key)) {
                return Optional.empty();
            }
            return catalog.stream().filter(d -> d.key().equals(key)).findFirst();
        }
    }
}
