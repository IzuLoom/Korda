package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import java.net.URI;
import java.time.Clock;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for all public value types, validation bounds, redaction, and immutability of
 * {@code io.github.izuloom.korda.mcp.server}.
 */
class ServerContractTest {

    /** Verifies ResourceDef requires absolute korda: URI, valid MCP name, and exact text/plain mediaType. */
    @Test
    void resourceDefValidationAndRedaction() {
        ResourceDef valid = new ResourceDef(URI.create("korda:sample"), "sample", "text/plain");
        assertEquals("ResourceDef", valid.toString());
        assertThrows(NullPointerException.class, () -> new ResourceDef(null, "sample", "text/plain"));
        assertThrows(NullPointerException.class, () -> new ResourceDef(URI.create("korda:sample"), null, "text/plain"));
        assertThrows(NullPointerException.class, () -> new ResourceDef(URI.create("korda:sample"), "sample", null));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDef(URI.create("https://example.invalid/a"), "sample", "text/plain"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDef(URI.create("korda:sample#frag"), "sample", "text/plain"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDef(URI.create("korda://user@host/a"), "sample", "text/plain"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDef(URI.create("korda:sample"), "sample", "application/json"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDef(URI.create("korda:sample"), "bad name", "text/plain"));
    }

    /** Verifies PromptDef snapshots requiredArguments, enforces 16-arg and 2048-byte bounds, and redacts toString. */
    @Test
    void promptDefValidationAndSnapshot() {
        Set<String> mutable = new HashSet<>();
        mutable.add("name");
        PromptDef valid = new PromptDef("welcome", "Greet user", mutable);
        mutable.add("extra");
        assertEquals(Set.of("name"), valid.requiredArguments());
        assertEquals("PromptDef", valid.toString());
        assertThrows(UnsupportedOperationException.class, () -> valid.requiredArguments().add("x"));

        Set<String> seventeen = new HashSet<>();
        for (int i = 0; i < 17; i++) {
            seventeen.add("arg_" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> new PromptDef("p", "d", seventeen));
        assertThrows(IllegalArgumentException.class, () -> new PromptDef("p", "a".repeat(2049), Set.of()));
        assertThrows(NullPointerException.class, () -> new PromptDef("p", "d", null));
    }

    /** Verifies Message enforces lowercase user/assistant roles, 65536-byte text cap, and redacts toString. */
    @Test
    void messageValidationAndRedaction() {
        Message u = new Message("user", "Hi A");
        Message a = new Message("assistant", "Hello");
        assertEquals("Message", u.toString());
        assertEquals("Message", a.toString());
        assertThrows(IllegalArgumentException.class, () -> new Message("USER", "Hi"));
        assertThrows(IllegalArgumentException.class, () -> new Message("system", "Hi"));
        assertThrows(IllegalArgumentException.class, () -> new Message("user", "x".repeat(65_537)));
        assertThrows(NullPointerException.class, () -> new Message(null, "Hi"));
        assertThrows(NullPointerException.class, () -> new Message("user", null));
    }

    /** Verifies McpServerBuilder and McpGateway reject null collaborators synchronously without I/O. */
    @Test
    void builderAndGatewayRejectNulls() {
        ToolPolicy policy = new ToolPolicy() {
            /** Marks no keys visible. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return false;
            }

            /** Denies all invocations. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.DENY);
            }
        };
        assertThrows(NullPointerException.class, () -> new McpServerBuilder(null, Runnable::run, Clock.systemUTC()));
        assertThrows(NullPointerException.class, () -> new McpServerBuilder(policy, null, Clock.systemUTC()));
        assertThrows(NullPointerException.class, () -> new McpServerBuilder(policy, Runnable::run, null));
        assertThrows(NullPointerException.class, () -> new McpGateway(null));
    }
}
