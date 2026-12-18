package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolPolicy;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for all public value types, sealed transport permits, redaction, immutability,
 * and constructor boundaries of {@code io.github.izuloom.korda.mcp.client}.
 */
class ClientContractTest {

    /** Verifies sealed Transport permits exactly HttpTarget and ChildTarget. */
    @Test
    void transportPermitsExactlyTwoSubtypes() {
        assertTrue(Transport.class.isSealed());
        Set<Class<?>> permitted = Arrays.stream(Transport.class.getPermittedSubclasses())
                .collect(Collectors.toSet());
        assertEquals(Set.of(HttpTarget.class, ChildTarget.class), permitted);
    }

    /** Verifies HttpTarget accepts valid HTTPS URIs and rejects unsafe schemes, fragments, userinfo, and secret queries. */
    @Test
    void httpTargetValidationAndRedaction() {
        HttpTarget valid = new HttpTarget(URI.create("https://mcp.example.invalid/mcp/2026"), "cred_ref-1");
        assertEquals("HttpTarget", valid.toString());
        assertThrows(NullPointerException.class, () -> new HttpTarget(null, "cred_1"));
        assertThrows(NullPointerException.class, () -> new HttpTarget(URI.create("https://a.invalid/mcp"), null));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("http://mcp.example.invalid/mcp"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://user:pass@mcp.example.invalid/mcp"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://mcp.example.invalid/mcp#frag"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://mcp.example.invalid/mcp?token=secret"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://mcp.example.invalid/mcp?api_key=abc"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://mcp.example.invalid"), "cred_1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpTarget(URI.create("https://mcp.example.invalid/mcp"), "bad/ref"));
    }

    /** Verifies ChildTarget enforces opaque identifier rules and rejects paths or commands. */
    @Test
    void childTargetValidationAndRedaction() {
        ChildTarget valid = new ChildTarget("approved_spec-01");
        assertEquals("ChildTarget", valid.toString());
        assertThrows(NullPointerException.class, () -> new ChildTarget(null));
        assertThrows(IllegalArgumentException.class, () -> new ChildTarget(""));
        assertThrows(IllegalArgumentException.class, () -> new ChildTarget("/usr/bin/echo"));
        assertThrows(IllegalArgumentException.class, () -> new ChildTarget("cmd --arg"));
        assertThrows(IllegalArgumentException.class, () -> new ChildTarget("a".repeat(129)));
    }

    /** Verifies ServerSpec bounds timeout to (0, 120s] and redacts toString. */
    @Test
    void serverSpecValidationAndBounds() {
        Identity id = new Identity("d1", "u1", Set.of("read"), 0L, Instant.parse("2028-01-01T00:00:00Z"));
        ChildTarget target = new ChildTarget("spec_1");
        ServerSpec valid = new ServerSpec("origin_1", Profile.MODERN_20260728, target, id, Duration.ofSeconds(120));
        assertEquals("ServerSpec", valid.toString());
        assertThrows(IllegalArgumentException.class,
                () -> new ServerSpec("origin_1", Profile.MODERN_20260728, target, id, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new ServerSpec("origin_1", Profile.MODERN_20260728, target, id, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> new ServerSpec("origin_1", Profile.MODERN_20260728, target, id, Duration.ofSeconds(121)));
        assertThrows(NullPointerException.class,
                () -> new ServerSpec(null, Profile.MODERN_20260728, target, id, Duration.ofSeconds(20)));
    }

    /** Verifies Capabilities defensively snapshots methods and rejects malformed method names. */
    @Test
    void capabilitiesSnapshotAndRedaction() {
        Set<String> mutable = new HashSet<>();
        mutable.add("tools/list");
        Capabilities caps = new Capabilities(Profile.LEGACY_20251125, mutable);
        mutable.add("tools/call");
        assertEquals(Set.of("tools/list"), caps.methods());
        assertEquals("Capabilities", caps.toString());
        assertThrows(UnsupportedOperationException.class, () -> caps.methods().add("prompts/list"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capabilities(Profile.MODERN_20260728, Set.of("bad method")));
        assertThrows(NullPointerException.class, () -> new Capabilities(Profile.MODERN_20260728, null));
    }

    /** Verifies McpClientFactory rejects null collaborators synchronously without I/O. */
    @Test
    void factoryRejectsNullCollaboratorsSynchronously() {
        CredentialSource creds = (i, u, r) -> CompletableFuture.completedFuture("tok");
        ToolPolicy policy = new ToolPolicy() {
            /** Marks no tools visible. */
            @Override
            public boolean visible(Identity identity, io.github.izuloom.korda.mcp.ToolKey key) {
                return false;
            }

            /** Denies all invocations. */
            @Override
            public java.util.concurrent.CompletionStage<io.github.izuloom.korda.mcp.Decision> authorize(
                    io.github.izuloom.korda.mcp.Invocation invocation) {
                return CompletableFuture.completedFuture(io.github.izuloom.korda.mcp.Decision.DENY);
            }
        };
        assertThrows(NullPointerException.class,
                () -> new McpClientFactory(null, Optional.empty(), policy, Runnable::run, Clock.systemUTC()));
        assertThrows(NullPointerException.class,
                () -> new McpClientFactory(creds, null, policy, Runnable::run, Clock.systemUTC()));
        assertThrows(NullPointerException.class,
                () -> new McpClientFactory(creds, Optional.empty(), null, Runnable::run, Clock.systemUTC()));
        assertThrows(NullPointerException.class,
                () -> new McpClientFactory(creds, Optional.empty(), policy, null, Clock.systemUTC()));
        assertThrows(NullPointerException.class,
                () -> new McpClientFactory(creds, Optional.empty(), policy, Runnable::run, null));
        McpClientFactory factory = new McpClientFactory(creds, Optional.empty(), policy, Runnable::run, Clock.systemUTC());
        assertThrows(NullPointerException.class, () -> factory.connect(null));
        assertFalse(factory.toString().isEmpty());
        assertNotEquals("null", factory.toString());
    }
}
