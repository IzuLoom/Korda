package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import io.github.izuloom.korda.mcp.client.internal.ClientTransportAdapter;
import io.github.izuloom.korda.mcp.client.internal.Deadline;
import io.github.izuloom.korda.mcp.client.internal.Partition;
import io.github.izuloom.korda.mcp.client.internal.PeerState;
import io.github.izuloom.korda.mcp.client.internal.SingleCall;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests ML03 and ML07 credential isolation, fake-clock deadline expiration during held token
 * resolution, zero writes for expired/refused peers, invalid bearer token rejection, and lost
 * post-write replies resolving to {@link Outcome#UNKNOWN}.
 */
class CredentialIsolationTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies ML07: held token resolution for peer A expires while peer B succeeds with zero writes for A. */
    @Test
    void heldTokenExpiresPeerAWithZeroWritesWhilePeerBSucceedsIndependently() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T12:00:00Z"));
        CompletableFuture<String> peerAToken = new CompletableFuture<>();
        AtomicInteger writes = new AtomicInteger();

        CredentialSource creds = (id, uri, ref) -> {
            if ("cred_A".equals(ref)) {
                return peerAToken;
            }
            return CompletableFuture.completedFuture("tok_B_" + id.policyEpoch());
        };
        McpClientFactory factory = new McpClientFactory(creds, Optional.empty(), allowAll(), executor, clock);

        Identity idA = new Identity("d1", "userA", Set.of("read"), 1L, clock.instant().plusSeconds(10));
        ServerSpec specA = new ServerSpec(
                "origA",
                Profile.MODERN_20260728,
                new HttpTarget(URI.create("https://127.0.0.1:1/mcp/2026"), "cred_A"),
                idA,
                Duration.ofSeconds(5));
        CompletionStage<McpPeer> stageA = factory.connect(specA);

        // Establish peer B in an independent partition using a mock adapter.
        Identity idB = new Identity("d1", "userB", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ServerSpec specB = new ServerSpec(
                "origB", Profile.MODERN_20260728, new ChildTarget("spec_B"), idB, Duration.ofSeconds(20));
        PeerState peerB = new PeerState(
                specB,
                Partition.create(specB),
                new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")),
                new CountingAdapter(specB.origin(), writes, false),
                null,
                allowAll(),
                executor,
                clock);

        // Advance clock past peer A's deadline and identity expiry, then release peer A's old token.
        clock.advance(Duration.ofSeconds(15));
        peerAToken.complete("stale_tok_A");

        RuntimeException exA = assertThrows(RuntimeException.class, () -> stageA.toCompletableFuture().join());
        Throwable causeA = exA.getCause() != null ? exA.getCause() : exA;
        assertTrue(causeA instanceof McpFailure f && ("DEADLINE".equals(f.code()) || "AUTH".equals(f.code())));
        assertEquals(0, writes.get(), "Expired peer A must perform zero writes");

        // Peer B lists and calls successfully with its own distinct directory revision.
        String revB = peerB.directoryRevision();
        Page<ToolDef> tools = peerB.listTools(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        ToolDef echo = tools.items().getFirst();
        ToolCall callB = peerB.call(new ToolRequest(
                echo.key(), "{\"text\":\"ok\"}", "c1", "k1", clock.instant().plusSeconds(20)), revB);
        assertEquals(Outcome.SUCCESS, callB.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        assertEquals(1, writes.get());

        // Rotating peer B's directory (grant change) invalidates old revision token.
        peerB.invalidateDirectory(revB);
        assertNotEquals(revB, peerB.directoryRevision());
        ToolCall staleB = peerB.call(new ToolRequest(
                echo.key(), "{\"text\":\"ok\"}", "c2", "k2", clock.instant().plusSeconds(20)), revB);
        assertEquals(Outcome.REFUSED, staleB.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        assertEquals(1, writes.get(), "Stale revision after grant rotation must perform zero writes");
        peerB.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Verifies ML03 bearer token validation rejects empty, prefixed, and control-character tokens as AUTH. */
    @Test
    void invalidBearerTokensRejectedAsAuth() {
        assertEquals("AUTH", assertThrows(McpFailure.class,
                () -> ClientChecks.requireBearerToken("", "t1")).code());
        assertEquals("AUTH", assertThrows(McpFailure.class,
                () -> ClientChecks.requireBearerToken("Bearer rawtok", "t1")).code());
        assertEquals("AUTH", assertThrows(McpFailure.class,
                () -> ClientChecks.requireBearerToken("tok\r\nInjected: 1", "t1")).code());
        assertEquals("AUTH", assertThrows(McpFailure.class,
                () -> ClientChecks.requireBearerToken("tok with space", "t1")).code());
        assertEquals("valid_tok.123", ClientChecks.requireBearerToken("valid_tok.123", "t1"));
    }

    /** Verifies ML03 lost reply after write resolves UNKNOWN without replaying a second invocation. */
    @Test
    void lostReplyAfterWriteResolvesUnknownWithSingleWrite() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T12:00:00Z"));
        AtomicInteger writes = new AtomicInteger();
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ServerSpec spec = new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_drop"), id, Duration.ofSeconds(20));
        PeerState peer = new PeerState(
                spec,
                Partition.create(spec),
                new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")),
                new CountingAdapter(spec.origin(), writes, true),
                null,
                allowAll(),
                executor,
                clock);
        Page<ToolDef> tools = peer.listTools(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        ToolDef echo = tools.items().getFirst();
        ToolCall call = peer.call(new ToolRequest(
                echo.key(), "{\"text\":\"ok\"}", "c1", "k1", clock.instant().plusSeconds(20)));
        ToolResult result = call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Outcome.UNKNOWN, result.outcome());
        assertEquals(1, writes.get(), "Lost reply must never trigger a second invocation");
        peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Returns an allow-all ToolPolicy for credential isolation tests. */
    private static ToolPolicy allowAll() {
        return new ToolPolicy() {
            /** Marks all keys visible. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return true;
            }

            /** Allows all invocations. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.ALLOW);
            }
        };
    }

    /** Mutable UTC clock for deterministic deadline and expiry tests. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        /** Initializes the clock at {@code initial}. */
        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        /** Advances the clock forward by {@code delta}. */
        private void advance(Duration delta) {
            current.updateAndGet(i -> i.plus(delta));
        }

        /** Returns UTC zone. */
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** Returns this clock for UTC. */
        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        /** Returns the current deterministic instant. */
        @Override
        public Instant instant() {
            return current.get();
        }
    }

    /** Deterministic adapter counting tool writes and optionally dropping replies after write. */
    private static final class CountingAdapter implements ClientTransportAdapter {
        private final ToolDef echoDef;
        private final AtomicInteger writes;
        private final boolean dropReply;

        /** Creates a counting adapter for {@code origin}. */
        private CountingAdapter(String origin, AtomicInteger writes, boolean dropReply) {
            this.echoDef = new ToolDef(
                    new ToolKey(origin, "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
            this.writes = writes;
            this.dropReply = dropReply;
        }

        /** Returns modern tools capability. */
        @Override
        public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(
                    new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")));
        }

        /** Returns one echo tool page. */
        @Override
        public CompletionStage<RawPage<ToolDef>> listToolsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(List.of(echoDef), Optional.empty()));
        }

        /** Returns empty resource page. */
        @Override
        public CompletionStage<RawPage<RemoteResource>> listResourcesPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(List.of(), Optional.empty()));
        }

        /** Fails unsupported resource read. */
        @Override
        public CompletionStage<List<io.github.izuloom.korda.mcp.Block>> readResource(
                URI uri, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Returns empty prompt page. */
        @Override
        public CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(List.of(), Optional.empty()));
        }

        /** Fails unsupported prompt get. */
        @Override
        public CompletionStage<List<io.github.izuloom.korda.mcp.Block>> getPrompt(
                String name, Map<String, String> arguments, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Increments write count and either returns echo success or simulates socket drop. */
        @Override
        public CompletionStage<ToolResult> callTool(
                ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId) {
            writes.incrementAndGet();
            if (dropReply) {
                return CompletableFuture.failedFuture(new java.io.IOException("Socket closed before reply"));
            }
            return CompletableFuture.completedFuture(new ToolResult(
                    Outcome.SUCCESS,
                    List.of(ClientChecks.textBlock("ok")),
                    Optional.empty(),
                    Optional.empty()));
        }

        /** Completes close immediately. */
        @Override
        public CompletionStage<Void> closeGracefully(Instant deadline) {
            return CompletableFuture.completedFuture(null);
        }
    }
}
