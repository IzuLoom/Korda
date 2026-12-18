package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Comprehensive acceptance tests for ML02, ML05, ML06, ML09, ML11, and ML12 covering 16-permit
 * saturation, progress coalescing, 100-iteration terminal race, double-pass directory fencing,
 * cursor single-consumer race, silent mutation detection, resource/prompt reads, and revocation.
 */
class ClientAcceptanceTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies ML02: 16 held calls saturate peer; 17th resolves REFUSED before write; progress coalesces to latest 10. */
    @Test
    void permitSaturationProgressCoalescingAndHundredCycleRace() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ServerSpec spec = new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_ml02"), id, Duration.ofSeconds(30));
        BlockingCallsAdapter adapter = new BlockingCallsAdapter("orig");
        PeerState peer = new PeerState(
                spec,
                Partition.create(spec),
                new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")),
                adapter,
                null,
                allowAll(),
                executor,
                clock);

        Page<ToolDef> page = peer.listTools(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        ToolDef echo = page.items().getFirst();
        String rev = peer.directoryRevision();

        List<ToolCall> held = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            held.add(peer.call(new ToolRequest(
                    echo.key(), "{\"text\":\"ok\"}", "c_" + i, "k_" + i, clock.instant().plusSeconds(20)), rev));
        }
        assertTrue(adapter.awaitStarted(16, 5, TimeUnit.SECONDS));

        // 17th concurrent call must resolve REFUSED before any write.
        ToolCall seventeenth = peer.call(new ToolRequest(
                echo.key(), "{\"text\":\"ok\"}", "c_17", "k_17", clock.instant().plusSeconds(20)), rev);
        assertEquals(Outcome.REFUSED, seventeenth.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        assertEquals(16, adapter.writeCount.get());

        // ML02 progress coalescing: emit 1..10 without demand on call 0, then request 1 -> latest 10.
        SingleCall firstCall = adapter.capturedCalls.getFirst();
        List<Progress> observed = new ArrayList<>();
        CountDownLatch gotOne = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        firstCall.progress().subscribe(new Flow.Subscriber<>() {
            /** Saves subscription without requesting demand yet. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subRef.set(subscription);
            }

            /** Records delivered progress sample. */
            @Override
            public void onNext(Progress item) {
                observed.add(item);
                gotOne.countDown();
            }

            /** Fails on unexpected error. */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError(throwable);
            }

            /** Signals stream completion. */
            @Override
            public void onComplete() {
                completed.countDown();
            }
        });
        for (int p = 1; p <= 10; p++) {
            firstCall.offerProgress(p, Optional.of(10.0), Optional.of("step " + p));
        }
        subRef.get().request(1);
        assertTrue(gotOne.await(5, TimeUnit.SECONDS));
        assertEquals(1, observed.size());
        assertEquals(10.0, observed.getFirst().value());

        adapter.releaseAllSuccess();
        for (ToolCall c : held) {
            assertEquals(Outcome.SUCCESS, c.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        }
        assertTrue(completed.await(5, TimeUnit.SECONDS));

        // 100-iteration barrier race of completion vs two cancels vs deadline.
        for (int round = 0; round < 100; round++) {
            AtomicInteger cancelStarts = new AtomicInteger();
            AtomicInteger permitReleases = new AtomicInteger();
            SingleCall raceCall = new SingleCall(executor, permitReleases::incrementAndGet);
            raceCall.markHandedOff(() -> {
                cancelStarts.incrementAndGet();
                return CompletableFuture.completedFuture(CancelStatus.REQUESTED);
            });
            CyclicBarrier barrier = new CyclicBarrier(4);
            CompletableFuture<Void> t1 = CompletableFuture.runAsync(() -> {
                awaitBarrier(barrier);
                raceCall.finish(new ToolResult(Outcome.SUCCESS, List.of(), Optional.empty(), Optional.empty()));
            }, executor);
            CompletableFuture<Void> t2 = CompletableFuture.runAsync(() -> {
                awaitBarrier(barrier);
                raceCall.cancel();
            }, executor);
            CompletableFuture<Void> t3 = CompletableFuture.runAsync(() -> {
                awaitBarrier(barrier);
                raceCall.cancel();
            }, executor);
            CompletableFuture<Void> t4 = CompletableFuture.runAsync(() -> {
                awaitBarrier(barrier);
                raceCall.finishByWriteBoundary();
            }, executor);
            CompletableFuture.allOf(t1, t2, t3, t4).get(5, TimeUnit.SECONDS);
            ToolResult terminal = raceCall.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(terminal.outcome() == Outcome.SUCCESS || terminal.outcome() == Outcome.UNKNOWN);
            assertTrue(cancelStarts.get() <= 1, "At most one cancel sent");
            assertEquals(1, permitReleases.get(), "Permit released exactly once");
        }
        peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Verifies ML06/ML09/ML11: differing page cuts commit, silent mutation rotates once with zero writes, and cursor race allows one winner. */
    @Test
    void doublePassDirectoryFencingSilentMutationAndCursorRace() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ServerSpec spec = new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_ml11"), id, Duration.ofSeconds(30));
        PaginatedMutationAdapter adapter = new PaginatedMutationAdapter("orig");
        PeerState peer = new PeerState(
                spec,
                Partition.create(spec),
                new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")),
                adapter,
                null,
                allowAll(),
                executor,
                clock);

        String rev1 = peer.directoryRevision();
        // First traversal: page 1 returns [a, b] with cursor "c1"; page 2 returns [c].
        // Internal second pass returns [a] with cursor "x1", then [b, c]. Different cuts, same set -> commits!
        Page<ToolDef> p1 = peer.listTools(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(2, p1.items().size());
        assertTrue(p1.next().isPresent());
        String localCursor = p1.next().get();

        // ML11: race two consumers for the single valid local cursor -> at most one proceeds, other BAD_CURSOR.
        CyclicBarrier cursorBarrier = new CyclicBarrier(2);
        CompletableFuture<String> r1 = CompletableFuture.supplyAsync(() -> {
            awaitBarrier(cursorBarrier);
            try {
                Page<ToolDef> p2 = peer.listTools(Optional.of(localCursor))
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                return "OK:" + p2.items().size();
            } catch (Exception e) {
                Throwable c = ClientChecks.unwrap(e);
                return c instanceof McpFailure f ? f.code() : "ERR:" + c;
            }
        }, executor);
        CompletableFuture<String> r2 = CompletableFuture.supplyAsync(() -> {
            awaitBarrier(cursorBarrier);
            try {
                Page<ToolDef> p2 = peer.listTools(Optional.of(localCursor))
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                return "OK:" + p2.items().size();
            } catch (Exception e) {
                Throwable c = ClientChecks.unwrap(e);
                return c instanceof McpFailure f ? f.code() : "ERR:" + c;
            }
        }, executor);
        List<String> outcomes = List.of(r1.get(5, TimeUnit.SECONDS), r2.get(5, TimeUnit.SECONDS));
        assertTrue(outcomes.contains("OK:1") && outcomes.contains("BAD_CURSOR"), "Observed: " + outcomes);
        assertEquals(rev1, peer.directoryRevision(), "Stable traversal must not rotate revision");

        // Mutate tool b's description before call -> pre-dispatch check detects drift, rotates once, zero tool writes!
        adapter.mutated.set(true);
        ToolDef toolA = p1.items().getFirst();
        ToolCall refused = peer.call(new ToolRequest(
                toolA.key(), "{\"text\":\"ok\"}", "c1", "k1", clock.instant().plusSeconds(20)), rev1);
        assertEquals(Outcome.REFUSED, refused.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        assertEquals(0, adapter.toolWrites.get(), "Silent catalog change must send zero tool calls");
        String rev2 = peer.directoryRevision();
        assertNotEquals(rev1, rev2, "Observed drift must rotate revision");

        // Old token still fails REFUSED.
        ToolCall oldTokenCall = peer.call(new ToolRequest(
                toolA.key(), "{\"text\":\"ok\"}", "c2", "k2", clock.instant().plusSeconds(20)), rev1);
        assertEquals(Outcome.REFUSED, oldTokenCall.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());

        // Fresh matching traversal under rev2 commits new baseline and allows one fresh call.
        Page<ToolDef> fresh = peer.listTools(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(3, fresh.items().size());
        assertEquals(rev2, peer.directoryRevision());
        ToolCall freshCall = peer.call(new ToolRequest(
                toolA.key(), "{\"text\":\"ok\"}", "c3", "k3", clock.instant().plusSeconds(20)), rev2);
        assertEquals(Outcome.SUCCESS, freshCall.result().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        assertEquals(1, adapter.toolWrites.get());

        peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Verifies ML12 progress filtering: older/non-increasing values ignored, delayed demand receives latest sequence. */
    @Test
    void progressValidationAndLateSamplesDiscarded() throws Exception {
        SingleCall call = new SingleCall(executor, () -> {});
        List<Progress> received = new ArrayList<>();
        CountDownLatch gotOne = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();

        call.progress().subscribe(new Flow.Subscriber<>() {
            /** Captures subscription without requesting immediately. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subRef.set(subscription);
            }

            /** Records delivered sample. */
            @Override
            public void onNext(Progress item) {
                received.add(item);
                gotOne.countDown();
            }

            /** Fails on unexpected error. */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError(throwable);
            }

            /** Signals stream completion. */
            @Override
            public void onComplete() {
                done.countDown();
            }
        });

        // Emit 1 (seq 1), 2 (seq 2), older 1 (ignored), matching 4 (seq 3).
        call.offerProgress(1.0, Optional.of(10.0), Optional.empty());
        call.offerProgress(2.0, Optional.of(10.0), Optional.empty());
        call.offerProgress(1.0, Optional.of(10.0), Optional.empty());
        call.offerProgress(4.0, Optional.of(10.0), Optional.empty());

        subRef.get().request(1);
        assertTrue(gotOne.await(5, TimeUnit.SECONDS));
        call.finish(new ToolResult(Outcome.SUCCESS, List.of(), Optional.empty(), Optional.empty()));
        call.offerProgress(5.0, Optional.of(10.0), Optional.empty());
        assertTrue(done.await(5, TimeUnit.SECONDS));

        assertEquals(1, received.size());
        assertEquals(3L, received.getFirst().sequence());
        assertEquals(4.0, received.getFirst().value());
        assertEquals(1L, call.invalidProgressCount());

        // Missing wire ID on cancel yields UNSUPPORTED without claiming stop.
        SingleCall noCancelCall = new SingleCall(executor, () -> {});
        noCancelCall.markHandedOff(null);
        assertEquals(CancelStatus.UNSUPPORTED, noCancelCall.cancel().toCompletableFuture().get(5, TimeUnit.SECONDS));
        noCancelCall.finishByWriteBoundary();
    }

    /** Verifies ML05 resources, prompts, revocation refusal, and cursor loop rejection. */
    @Test
    void resourcesPromptsRevocationAndCursorLoop() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        ServerSpec spec = new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_ml05"), id, Duration.ofSeconds(30));
        AtomicBoolean allowed = new AtomicBoolean(true);
        ToolPolicy togglePolicy = new ToolPolicy() {
            /** Returns current toggle state. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return allowed.get();
            }

            /** Returns ALLOW while toggle is true, DENY after revocation. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(allowed.get() ? Decision.ALLOW : Decision.DENY);
            }
        };
        ResourcePromptAdapter adapter = new ResourcePromptAdapter();
        PeerState peer = new PeerState(
                spec,
                Partition.create(spec),
                new Capabilities(Profile.MODERN_20260728,
                        Set.of("tools/list", "resources/list", "resources/read", "prompts/list", "prompts/get")),
                adapter,
                null,
                togglePolicy,
                executor,
                clock);

        assertEquals(List.of(URI.create("korda:sample")),
                peer.listResources(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS).items());
        List<Block> resBlocks = peer.readResource(URI.create("korda:sample"))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("{\"type\":\"text\",\"text\":\"sample\"}", resBlocks.getFirst().json());

        assertEquals(List.of("welcome"),
                peer.listPrompts(Optional.empty()).toCompletableFuture().get(5, TimeUnit.SECONDS).items());
        List<Block> promptBlocks = peer.getPrompt("welcome", Map.of("name", "A"))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(promptBlocks.getFirst().json().contains("Hi A"));

        // Revoke policy -> reads must fail AUTH with zero additional transport calls.
        allowed.set(false);
        int readsBefore = adapter.reads.get();
        RuntimeException authEx = assertThrows(RuntimeException.class,
                () -> peer.readResource(URI.create("korda:sample")).toCompletableFuture().join());
        assertEquals("AUTH", ((McpFailure) authEx.getCause()).code());
        assertEquals(readsBefore, adapter.reads.get());

        // Cursor loop fails BAD_CURSOR.
        RuntimeException loopEx = assertThrows(RuntimeException.class, () -> {
            Page<ToolDef> first = peer.listTools(Optional.empty()).toCompletableFuture().join();
            peer.listTools(first.next()).toCompletableFuture().join();
        });
        assertEquals("BAD_CURSOR", ((McpFailure) loopEx.getCause()).code());

        peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Awaits a CyclicBarrier wrapping checked exceptions. */
    private static void awaitBarrier(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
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

    /** Adapter holding up to 16 calls open until explicitly released. */
    private static final class BlockingCallsAdapter implements ClientTransportAdapter {
        private final ToolDef echoDef;
        private final AtomicInteger writeCount = new AtomicInteger();
        private final List<SingleCall> capturedCalls = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<CompletableFuture<ToolResult>> pending = java.util.Collections.synchronizedList(new ArrayList<>());

        /** Creates a blocking adapter for {@code origin}. */
        private BlockingCallsAdapter(String origin) {
            this.echoDef = new ToolDef(
                    new ToolKey(origin, "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        }

        /** Waits until at least {@code count} calls have been handed off. */
        private boolean awaitStarted(int count, long timeout, TimeUnit unit) throws InterruptedException {
            long end = System.nanoTime() + unit.toNanos(timeout);
            while (System.nanoTime() < end) {
                if (writeCount.get() >= count) {
                    return true;
                }
                Thread.sleep(5);
            }
            return writeCount.get() >= count;
        }

        /** Completes all held calls with SUCCESS. */
        private void releaseAllSuccess() {
            ToolResult ok = new ToolResult(
                    Outcome.SUCCESS, List.of(ClientChecks.textBlock("ok")), Optional.empty(), Optional.empty());
            synchronized (pending) {
                for (CompletableFuture<ToolResult> cf : pending) {
                    cf.complete(ok);
                }
            }
        }

        /** Returns modern tools capability. */
        @Override
        public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(
                    new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")));
        }

        /** Returns one echo tool. */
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

        /** Fails unsupported read. */
        @Override
        public CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId) {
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
        public CompletionStage<List<Block>> getPrompt(
                String name, Map<String, String> arguments, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Holds the call future open and records the SingleCall handle. */
        @Override
        public CompletionStage<ToolResult> callTool(
                ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId) {
            capturedCalls.add(call);
            CompletableFuture<ToolResult> cf = new CompletableFuture<>();
            pending.add(cf);
            writeCount.incrementAndGet();
            return cf;
        }

        /** Completes close immediately. */
        @Override
        public CompletionStage<Void> closeGracefully(Instant deadline) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Adapter serving differing page cuts for ML11 and flipping tool b's description when mutated. */
    private static final class PaginatedMutationAdapter implements ClientTransportAdapter {
        private final ToolDef toolA;
        private final ToolDef toolBOriginal;
        private final ToolDef toolBMutated;
        private final ToolDef toolC;
        private final AtomicBoolean mutated = new AtomicBoolean();
        private final AtomicInteger listRootCalls = new AtomicInteger();
        private final AtomicInteger toolWrites = new AtomicInteger();

        /** Creates the three-tool paginated adapter. */
        private PaginatedMutationAdapter(String origin) {
            this.toolA = new ToolDef(new ToolKey(origin, "a", ECHO_VERSION), "Tool A", ECHO_SCHEMA, Optional.empty(), true);
            this.toolBOriginal = new ToolDef(new ToolKey(origin, "b", ECHO_VERSION), "Tool B v1", ECHO_SCHEMA, Optional.empty(), true);
            this.toolBMutated = new ToolDef(new ToolKey(origin, "b", ECHO_VERSION), "Tool B v2", ECHO_SCHEMA, Optional.empty(), true);
            this.toolC = new ToolDef(new ToolKey(origin, "c", ECHO_VERSION), "Tool C", ECHO_SCHEMA, Optional.empty(), true);
        }

        /** Returns tools capabilities. */
        @Override
        public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(
                    new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call")));
        }

        /** Returns [a,b]+[c] on first pass, [a]+[b,c] on internal second pass, and mutated set after flip. */
        @Override
        public CompletionStage<RawPage<ToolDef>> listToolsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            ToolDef curB = mutated.get() ? toolBMutated : toolBOriginal;
            if (mutated.get()) {
                return CompletableFuture.completedFuture(new RawPage<>(List.of(toolA, curB, toolC), Optional.empty()));
            }
            if (upstreamCursor.isEmpty()) {
                int n = listRootCalls.incrementAndGet();
                if (n == 1) {
                    return CompletableFuture.completedFuture(new RawPage<>(List.of(toolA, curB), Optional.of("c1")));
                }
                return CompletableFuture.completedFuture(new RawPage<>(List.of(toolA), Optional.of("x1")));
            }
            if ("c1".equals(upstreamCursor.get())) {
                return CompletableFuture.completedFuture(new RawPage<>(List.of(toolC), Optional.empty()));
            }
            return CompletableFuture.completedFuture(new RawPage<>(List.of(curB, toolC), Optional.empty()));
        }

        /** Returns empty resources. */
        @Override
        public CompletionStage<RawPage<RemoteResource>> listResourcesPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(List.of(), Optional.empty()));
        }

        /** Fails unsupported resource read. */
        @Override
        public CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Returns empty prompts. */
        @Override
        public CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(List.of(), Optional.empty()));
        }

        /** Fails unsupported prompt get. */
        @Override
        public CompletionStage<List<Block>> getPrompt(
                String name, Map<String, String> arguments, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Counts tool writes and returns echo success. */
        @Override
        public CompletionStage<ToolResult> callTool(
                ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId) {
            toolWrites.incrementAndGet();
            return CompletableFuture.completedFuture(new ToolResult(
                    Outcome.SUCCESS, List.of(ClientChecks.textBlock("ok")), Optional.empty(), Optional.empty()));
        }

        /** Completes close immediately. */
        @Override
        public CompletionStage<Void> closeGracefully(Instant deadline) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Adapter providing korda:sample resource, welcome prompt, and looping tool cursors. */
    private static final class ResourcePromptAdapter implements ClientTransportAdapter {
        private final AtomicInteger reads = new AtomicInteger();

        /** Returns full capability set. */
        @Override
        public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new Capabilities(Profile.MODERN_20260728,
                    Set.of("tools/list", "resources/list", "resources/read", "prompts/list", "prompts/get")));
        }

        /** Emits a repeating upstream cursor "loop" to verify BAD_CURSOR loop detection. */
        @Override
        public CompletionStage<RawPage<ToolDef>> listToolsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            String name = upstreamCursor.isEmpty() ? "t1" : "t2";
            ToolDef def = new ToolDef(new ToolKey("orig", name, ECHO_VERSION), "T", ECHO_SCHEMA, Optional.empty(), true);
            return CompletableFuture.completedFuture(new RawPage<>(List.of(def), Optional.of("loop")));
        }

        /** Lists korda:sample resource. */
        @Override
        public CompletionStage<RawPage<RemoteResource>> listResourcesPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(
                    List.of(new RemoteResource(URI.create("korda:sample"), "sample", "text/plain")), Optional.empty()));
        }

        /** Returns text block "sample" and increments read count. */
        @Override
        public CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId) {
            reads.incrementAndGet();
            return CompletableFuture.completedFuture(List.of(ClientChecks.textBlock("sample")));
        }

        /** Lists welcome prompt requiring argument name. */
        @Override
        public CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
                Optional<String> upstreamCursor, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(new RawPage<>(
                    List.of(new RemotePrompt("welcome", "Welcome", Set.of("name"))), Optional.empty()));
        }

        /** Returns synthetic user block "Hi <name>". */
        @Override
        public CompletionStage<List<Block>> getPrompt(
                String name, Map<String, String> arguments, Deadline deadline, String traceId) {
            return CompletableFuture.completedFuture(
                    List.of(ClientChecks.promptMessageBlock("user", "Hi " + arguments.get("name"))));
        }

        /** Fails unsupported tool call. */
        @Override
        public CompletionStage<ToolResult> callTool(
                ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", traceId));
        }

        /** Completes close immediately. */
        @Override
        public CompletionStage<Void> closeGracefully(Instant deadline) {
            return CompletableFuture.completedFuture(null);
        }
    }
}
