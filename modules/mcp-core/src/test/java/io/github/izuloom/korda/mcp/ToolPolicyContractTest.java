package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolPolicy} covering MS01 separation of visibility and execution grants. */
final class ToolPolicyContractTest {
    private static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");

    /** Verifies a visible tool can still be denied or require approval at authorize time. */
    @Test
    void separatesVisibilityFromExecutionGrants() {
        ToolKey visibleKey = new ToolKey("o1", "bb", "1");
        ToolKey hiddenKey = new ToolKey("o1", "aa", "1");
        Identity subjectB = new Identity("d1", "uB", Set.of("list:bb"), 1L, EXPIRY);
        Identity subjectA = new Identity("d1", "uA", Set.of("list:bb", "exec:bb"), 1L, EXPIRY);

        ToolPolicy policy = new ScopedPolicy();
        assertTrue(policy.visible(subjectB, visibleKey));
        assertFalse(policy.visible(subjectB, hiddenKey));

        ToolRequest req = new ToolRequest(visibleKey, "{}", "c1", "i1", EXPIRY);
        assertEquals(
                Decision.DENY,
                policy.authorize(new Invocation(subjectB, "r1", "t1", req)).toCompletableFuture().join());
        assertEquals(
                Decision.ALLOW,
                policy.authorize(new Invocation(subjectA, "r2", "t2", req)).toCompletableFuture().join());
        assertEquals(
                Decision.APPROVAL_REQUIRED,
                policy.authorize(new Invocation(
                                new Identity("d1", "uC", Set.of("list:bb", "approve:bb"), 1L, EXPIRY),
                                "r3", "t3", req))
                        .toCompletableFuture()
                        .join());
    }

    /** Policy fixture separating {@code list:<name>} visibility from {@code exec:<name>} grants. */
    private static final class ScopedPolicy implements ToolPolicy {
        /** Checks synchronous visibility via {@code list:<name>} scope. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(key, "key");
            return identity.scopes().contains("list:" + key.name());
        }

        /** Evaluates execution grants independently of visibility. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            Objects.requireNonNull(invocation, "invocation");
            String name = invocation.request().key().name();
            Set<String> scopes = invocation.identity().scopes();
            if (scopes.contains("exec:" + name)) {
                return CompletableFuture.completedFuture(Decision.ALLOW);
            }
            if (scopes.contains("approve:" + name)) {
                return CompletableFuture.completedFuture(Decision.APPROVAL_REQUIRED);
            }
            return CompletableFuture.completedFuture(Decision.DENY);
        }
    }
}
