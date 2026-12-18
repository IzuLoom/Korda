package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.server.internal.Dispatch;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests MS01, MS02, MS07, MS08, and MS11: 32-thread 100-round identity isolation, 65-alias modern
 * pagination vs legacy LIMIT refusal, 1025-cursor LRU eviction and 60s expiry, synthetic policy
 * key SHA-256 vectors, and 62-byte Hi A prompt block digest.
 */
class DirectoryTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(32);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies MS01: 32-thread 100-round concurrent identity isolation and identical error for hidden vs missing tool. */
    @Test
    void concurrentIdentityIsolationAndHiddenToolNonDisclosure() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity userA = new Identity("d1", "A", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        Identity userB = new Identity("d1", "B", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ToolPolicy policy = new ToolPolicy() {
            /** Grants A [aa, bb] and B only [bb]. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                if ("A".equals(identity.subjectRef())) {
                    return "aa".equals(key.name()) || "bb".equals(key.name());
                }
                return "bb".equals(key.name());
            }

            /** Allows visible invocations only. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(
                        visible(invocation.identity(), invocation.request().key()) ? Decision.ALLOW : Decision.DENY);
            }
        };
        Registry registry = new Registry(policy, executor, clock);
        AtomicInteger handlerCalls = new AtomicInteger();
        ToolHandler countingHandler = inv -> {
            handlerCalls.incrementAndGet();
            throw new AssertionError("Should not be called for hidden or missing tool");
        };
        registry.registerTool(new ToolDef(new ToolKey("server", "bb", ECHO_VERSION), "B", ECHO_SCHEMA, Optional.empty(), true), countingHandler);
        registry.registerTool(new ToolDef(new ToolKey("server", "aa", ECHO_VERSION), "A", ECHO_SCHEMA, Optional.empty(), true), countingHandler);

        for (int round = 0; round < 100; round++) {
            CyclicBarrier barrier = new CyclicBarrier(32);
            List<CompletableFuture<Void>> futures = new ArrayList<>(32);
            for (int t = 0; t < 32; t++) {
                boolean isA = (t % 2 == 0);
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    Identity id = isA ? userA : userB;
                    Page<ToolDef> page = registry.directory().listFor(id, Optional.empty());
                    List<String> names = page.items().stream().map(d -> d.key().name()).toList();
                    assertEquals(isA ? List.of("aa", "bb") : List.of("bb"), names);
                }, executor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(15, TimeUnit.SECONDS);
        }

        // Hidden "aa" and missing "zz" as B yield identical sanitized -32602 error and zero handler starts.
        Dispatch.ToolDispatchOutcome hiddenOut = registry.dispatch()
                .invokeTool(userB, "aa", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        Dispatch.ToolDispatchOutcome missingOut = registry.dispatch()
                .invokeTool(userB, "zz", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.PROTOCOL_ERROR, hiddenOut.kind());
        assertEquals(hiddenOut.kind(), missingOut.kind());
        assertEquals(-32602, hiddenOut.jsonRpcErrorCode());
        assertEquals(hiddenOut.jsonRpcErrorCode(), missingOut.jsonRpcErrorCode());
        assertEquals(hiddenOut.safeCode(), missingOut.safeCode());
        assertEquals(0, handlerCalls.get());
    }

    /** Verifies MS02 & MS08: 65-alias modern pagination, 1025-cursor LRU eviction, 60s expiry, cross-subject refusal, and legacy LIMIT refusal. */
    @Test
    void paginationSixtyFiveAliasesCursorEvictionExpiryAndLegacyCap() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T12:00:00Z"));
        Identity userA = new Identity("d1", "A", Set.of("read"), 1L, clock.instant().plusSeconds(600));
        Identity userB = new Identity("d1", "B", Set.of("read"), 1L, clock.instant().plusSeconds(600));
        Registry registry = new Registry(allowAll(), executor, clock);
        List<Registration> regs = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            ToolDef def = new ToolDef(
                    new ToolKey("server", String.format("a_%02d", i), ECHO_VERSION),
                    "Tool " + i, ECHO_SCHEMA, Optional.empty(), true);
            regs.add(registry.registerTool(def, inv -> {
                throw new UnsupportedOperationException();
            }));
        }

        // Legacy profile must refuse over-capacity 65-alias catalog with LIMIT.
        McpFailure legacyOver = assertThrows(McpFailure.class,
                () -> registry.configureEndpointMode(Profile.LEGACY_20251125, false, "t1"));
        assertEquals("LIMIT", legacyOver.code());

        // Modern profile accepts 65 aliases and paginates 64 + 1.
        registry.configureEndpointMode(Profile.MODERN_20260728, false, "t2");

        // MS08: Issue 1025 unconsumed first-page cursors at one instant -> cursor 1 evicted, 1024 & 1025 retained.
        List<String> issued = new ArrayList<>(1025);
        for (int i = 0; i < 1025; i++) {
            Page<ToolDef> p1 = registry.directory().listFor(userA, Optional.empty());
            assertEquals(64, p1.items().size());
            assertTrue(p1.next().isPresent());
            issued.add(p1.next().get());
        }
        assertEquals(1024, registry.directory().cursorCount());

        // Eldest cursor 1 was evicted -> BAD_CURSOR.
        assertEquals("BAD_CURSOR", assertThrows(McpFailure.class,
                () -> registry.directory().listFor(userA, Optional.of(issued.get(0)))).code());

        // Crossing cursor 1025 as subject B fails BAD_CURSOR without consuming it.
        String cursor1025 = issued.get(1024);
        assertEquals("BAD_CURSOR", assertThrows(McpFailure.class,
                () -> registry.directory().listFor(userB, Optional.of(cursor1025))).code());

        // Original subject A consumes cursor 1025 once -> succeeds with 1 remaining item.
        Page<ToolDef> p2 = registry.directory().listFor(userA, Optional.of(cursor1025));
        assertEquals(1, p2.items().size());
        assertTrue(p2.next().isEmpty());

        // Replaying consumed cursor 1025 fails BAD_CURSOR.
        assertEquals("BAD_CURSOR", assertThrows(McpFailure.class,
                () -> registry.directory().listFor(userA, Optional.of(cursor1025))).code());

        // Advance exactly 60 seconds -> untouched cursor 1024 is expired (exclusive UTC expiry).
        clock.advance(Duration.ofSeconds(60));
        assertEquals("BAD_CURSOR", assertThrows(McpFailure.class,
                () -> registry.directory().listFor(userA, Optional.of(issued.get(1023)))).code());

        // Removing an unseen alias invalidates fresh cursors immediately.
        Page<ToolDef> freshP1 = registry.directory().listFor(userA, Optional.empty());
        String freshCursor = freshP1.next().orElseThrow();
        assertTrue(regs.get(64).unregister());
        assertEquals("BAD_CURSOR", assertThrows(McpFailure.class,
                () -> registry.directory().listFor(userA, Optional.of(freshCursor))).code());
    }

    /** Verifies MS07 & MS11: exact synthetic key hashes, 62-byte Hi A block SHA-256, unknown arg rejection, and post-barrier revocation. */
    @Test
    void syntheticPolicyKeysPromptBlockDigestAndBarrierRevocation() throws Exception {
        ToolKey resKey = ServerChecks.syntheticKey(ServerChecks.RESOURCE_READ_OP, "korda:sample");
        assertEquals("server", resKey.origin());
        assertEquals("resource_read", resKey.name());
        assertEquals("a5a360a8857f10b73db745dda12df650f4a4f172e37c8ec32f7b3fbfc0305621", resKey.version());

        ToolKey promptKey = ServerChecks.syntheticKey(ServerChecks.PROMPT_GET_OP, "welcome");
        assertEquals("server", promptKey.origin());
        assertEquals("prompt_get", promptKey.name());
        assertEquals("38361520efa188de03ba5997c511a531f8e209d45b1175fd2c03bcf2f440bf9c", promptKey.version());

        Block hiA = ServerChecks.promptMessageBlock("user", "Hi A");
        byte[] hiABytes = hiA.json().getBytes(StandardCharsets.UTF_8);
        assertEquals(62, hiABytes.length);
        assertEquals("6330a83f65a1fad25cbb8966d3e90ad9264429988849492cffbf8b8b2b6b6769",
                ServerChecks.sha256Hex(hiABytes));

        // Flip one byte of URI or prompt -> completely different synthetic version.
        assertTrue(!resKey.version().equals(
                ServerChecks.syntheticKey(ServerChecks.RESOURCE_READ_OP, "korda:samplf").version()));

        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "A", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        AtomicBoolean permitted = new AtomicBoolean(true);
        AtomicInteger providerCalls = new AtomicInteger();
        ToolPolicy policy = new ToolPolicy() {
            /** Grants access only to exact synthetic keys while permitted is true. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return permitted.get() && (key.equals(resKey) || key.equals(promptKey));
            }

            /** Authorizes exact synthetic key invocations while permitted is true. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(
                        visible(invocation.identity(), invocation.request().key()) ? Decision.ALLOW : Decision.DENY);
            }
        };

        Registry registry = new Registry(policy, executor, clock);
        registry.registerResource(new ResourceDef(URI.create("korda:sample"), "sample", "text/plain"),
                (id, uri) -> CompletableFuture.completedFuture("sample"));
        CompletableFuture<List<Message>> barrierGate = new CompletableFuture<>();
        AtomicBoolean holdNextPrompt = new AtomicBoolean(false);
        registry.registerPrompt(new PromptDef("welcome", "Welcome", Set.of("name")), (id, args) -> {
            providerCalls.incrementAndGet();
            if (holdNextPrompt.get()) {
                return barrierGate;
            }
            return CompletableFuture.completedFuture(List.of(new Message("user", "Hi " + args.get("name"))));
        });

        assertEquals("sample", registry.dispatch().readResource(user, "korda:sample")
                .toCompletableFuture().get(5, TimeUnit.SECONDS));
        List<Message> msgs = registry.dispatch().getPrompt(user, "welcome", Map.of("name", "A"))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of(new Message("user", "Hi A")), msgs);

        // Unknown argument or renamed case variant fails with zero provider calls.
        int callsBefore = providerCalls.get();
        RuntimeException extraArg = assertThrows(RuntimeException.class,
                () -> registry.dispatch().getPrompt(user, "welcome", Map.of("name", "A", "extra", "x"))
                        .toCompletableFuture().join());
        assertEquals("BAD_INPUT", ((McpFailure) extraArg.getCause()).code());
        RuntimeException caseVariant = assertThrows(RuntimeException.class,
                () -> registry.dispatch().getPrompt(user, "Welcome", Map.of("name", "A"))
                        .toCompletableFuture().join());
        assertEquals("AUTH", ((McpFailure) caseVariant.getCause()).code());
        assertEquals(callsBefore, providerCalls.get());

        // MS11: Revoke permission while provider is paused at barrier -> disclosure suppressed!
        holdNextPrompt.set(true);
        CompletionStage<List<Message>> held = registry.dispatch().getPrompt(user, "welcome", Map.of("name", "A"));
        permitted.set(false);
        barrierGate.complete(List.of(new Message("user", "Hi A")));
        RuntimeException revokedEx = assertThrows(RuntimeException.class, () -> held.toCompletableFuture().join());
        assertEquals("AUTH", ((McpFailure) revokedEx.getCause()).code());
    }

    /** Returns an allow-all ToolPolicy. */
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

    /** Mutable UTC clock for cursor expiry tests. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        /** Initializes clock at {@code start}. */
        private MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        /** Advances clock forward by {@code d}. */
        private void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        /** Returns UTC zone. */
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** Returns this clock. */
        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        /** Returns current instant. */
        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
