package io.github.izuloom.korda.signalr.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackend;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackendBridge;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link CancellationSource}, {@link CancellationToken}, {@link TransportRequest},
 * {@link BodyTooLargeException}, and API-04 scripted {@link Exchange} bridge contracts.
 */
final class CancellationAndSpiBridgeTest {

    /**
     * Verifies cancellation lifecycle, immediate post-cancel invocation on the registering thread, reentrancy,
     * listener exception isolation, VirtualMachineError propagation, and concurrent cancel-vs-close arbitration.
     *
     * @throws Exception if concurrent arbitration threads are interrupted
     */
    @Test
    void cancellationSourceArbitrationReentrancyAndExceptionIsolation() throws Exception {
        CancellationSource source = new CancellationSource();
        CancellationToken token = source.token();
        assertFalse(token.isCancelled());
        assertThrows(NullPointerException.class, () -> token.onCancel(null));

        List<String> events = new ArrayList<>();
        AtomicReference<CancellationToken.Registration> selfReg = new AtomicReference<>();
        CancellationToken.Registration reg1 = token.onCancel(() -> {
            events.add("first");
            throw new RuntimeException("isolated runtime error");
        });
        CancellationToken.Registration reg2 = token.onCancel(() -> {
            events.add("second");
            throw new AssertionError("isolated assertion error");
        });
        CancellationToken.Registration regRemoved = token.onCancel(() -> events.add("removed"));
        regRemoved.close();
        regRemoved.close();

        selfReg.set(token.onCancel(() -> {
            events.add("third");
            selfReg.get().close();
            assertFalse(source.cancel());
            token.onCancel(() -> events.add("reentrant-inline"));
        }));

        assertTrue(source.cancel());
        assertFalse(source.cancel());
        assertTrue(token.isCancelled());
        reg1.close();
        reg2.close();
        assertEquals(List.of("first", "second", "third", "reentrant-inline"), events);

        Thread current = Thread.currentThread();
        AtomicReference<Thread> postCancelThread = new AtomicReference<>();
        CancellationToken.Registration postReg = token.onCancel(() -> postCancelThread.set(Thread.currentThread()));
        assertSame(current, postCancelThread.get());
        postReg.close();

        // close() cancels a live source
        CancellationSource closeSource = new CancellationSource();
        AtomicBoolean closeFired = new AtomicBoolean();
        closeSource.token().onCancel(() -> closeFired.set(true));
        closeSource.close();
        assertTrue(closeSource.token().isCancelled());
        assertTrue(closeFired.get());

        // VirtualMachineError propagates out of cancel()
        CancellationSource vmSource = new CancellationSource();
        vmSource.token().onCancel(() -> {
            throw new OutOfMemoryError("simulated vm error");
        });
        assertThrows(OutOfMemoryError.class, vmSource::cancel);

        // Concurrent cancel() vs Registration.close() race: callback runs at most once per trial
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int trial = 0; trial < 500; trial++) {
                CancellationSource raceSource = new CancellationSource();
                AtomicInteger runs = new AtomicInteger();
                CancellationToken.Registration reg = raceSource.token().onCancel(runs::incrementAndGet);
                CountDownLatch start = new CountDownLatch(1);
                CompletableFuture<Void> f1 = CompletableFuture.runAsync(() -> {
                    awaitLatch(start);
                    raceSource.cancel();
                }, pool);
                CompletableFuture<Void> f2 = CompletableFuture.runAsync(() -> {
                    awaitLatch(start);
                    reg.close();
                }, pool);
                start.countDown();
                CompletableFuture.allOf(f1, f2).get(5, TimeUnit.SECONDS);
                assertTrue(runs.get() == 0 || runs.get() == 1, "Callback ran " + runs.get() + " times");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Verifies {@link TransportRequest} HTTP token, version, path, query/header allowlist, deep immutability,
     * null precedence, and redacted {@code toString()}, plus {@link BodyTooLargeException}.
     */
    @Test
    void transportRequestValidationImmutabilityAndRedaction() {
        Map<String, List<String>> queryIn = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>(List.of("secret-token-123"));
        queryIn.put("id", ids);
        queryIn.put("negotiateversion", List.of("1"));
        queryIn.put("usestatefulreconnect", List.of("true"));

        Map<String, List<String>> headersIn = new LinkedHashMap<>();
        List<String> accepts = new ArrayList<>(List.of("text/event-stream"));
        headersIn.put("accept", accepts);
        headersIn.put("content-type", List.of("application/json"));

        TransportRequest req = new TransportRequest(
                "POST", "HTTP/1.1", "/secret-hub/negotiate", queryIn, headersIn, true, false, HubIdentity.anonymous());
        ids.add("mutated");
        accepts.add("mutated");
        queryIn.put("extra", List.of("x"));
        headersIn.put("authorization", List.of("Bearer secret"));

        assertEquals(List.of("secret-token-123"), req.query().get("id"));
        assertEquals(List.of("text/event-stream"), req.headers().get("accept"));
        assertEquals(List.of("id", "negotiateversion", "usestatefulreconnect"), new ArrayList<>(req.query().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> req.query().put("id", List.of("x")));
        assertThrows(UnsupportedOperationException.class, () -> req.headers().get("accept").add("x"));

        String rendered = req.toString();
        assertFalse(rendered.contains("secret-token-123"));
        assertFalse(rendered.contains("/secret-hub/negotiate"));
        assertFalse(rendered.contains("text/event-stream"));
        assertFalse(rendered.contains("application/json"));

        // Null precedence before format checks
        assertThrows(NullPointerException.class, () -> new TransportRequest(
                null, "", "bad", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(NullPointerException.class, () -> new TransportRequest(
                "BAD METHOD", "HTTP/1.1", "/ok", Map.of(), Map.of(), false, false, null));
        assertThrows(NullPointerException.class, () -> new TransportRequest(
                "POST", "HTTP/1.1", "/ok", Map.of("id", Arrays.asList("a", null)), Map.of(), false, false, HubIdentity.anonymous()));

        // Malformed method, version, path, disallowed/uppercase query & header keys
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "", "HTTP/1.1", "/ok", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET HTTP", "HTTP/1.1", "/ok", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP 1.1", "/ok", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "no-leading-slash", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "/ok\n", Map.of(), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "/ok", Map.of("access_token", List.of("secret")), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "/ok", Map.of("ID", List.of("1")), Map.of(), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "/ok", Map.of(), Map.of("authorization", List.of("Bearer x")), false, false, HubIdentity.anonymous()));
        assertThrows(IllegalArgumentException.class, () -> new TransportRequest(
                "GET", "HTTP/1.1", "/ok", Map.of(), Map.of("Accept", List.of("text/plain")), false, false, HubIdentity.anonymous()));

        BodyTooLargeException btle = new BodyTooLargeException();
        assertInstanceOf(RuntimeException.class, btle);
        assertEquals(Format.TEXT, Format.valueOf("TEXT"));
        assertEquals(Format.BINARY, Format.valueOf("BINARY"));
    }

    /**
     * Exercises API-04 scripted {@link Exchange} bridge contracts through {@link SignalRServer#handle(Exchange)}:
     * caller-thread synchronous upgrade-vs-reject decision, reentrant {@code onOpen}, {@code cancelRead} races
     * leaving 408 output writable and fencing stale delivery from affecting a later POST, and empty flush writes.
     *
     * @throws Exception if executor cleanup fails
     */
    @Test
    void api04ScriptedExchangeCallerThreadDecisionAndCancelReadRaces() throws Exception {
        ExecutorService appExec = Executors.newSingleThreadExecutor();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            HubEndpoint endpoint = HubEndpoint.builder("/ws", allowAllAccess()).build();
            AtomicBoolean permitHeld = new AtomicBoolean();
            AtomicInteger admittedBytes = new AtomicInteger();

            SignalRServer server = ServerBackendBridge.withFactory(
                    (catalog, options, exec, sched, factory) -> new ServerBackend() {
                        /**
                         * Exercises synchronous WS upgrade/rejection and cancelRead timeout/408 fencing.
                         *
                         * @param exchange scripted host exchange
                         * @return observation-only completion stage
                         */
                        @Override
                        public CompletionStage<Void> handle(Exchange exchange) {
                            TransportRequest req = exchange.request();
                            if (req.webSocketUpgrade()) {
                                if (!req.webSocketAvailable()) {
                                    return exchange.start(400, Map.of()).toCompletableFuture().minimalCompletionStage();
                                }
                                CompletableFuture<Void> done = new CompletableFuture<>();
                                exchange.upgrade(new SocketListener() {
                                    /**
                                     * Closes cleanly on open.
                                     *
                                     * @param writer active socket writer
                                     */
                                    @Override
                                    public void onOpen(SocketWriter writer) {
                                        writer.send(Format.TEXT, ByteBuffer.wrap("{}".getBytes(StandardCharsets.UTF_8)));
                                        done.complete(null);
                                    }

                                    /**
                                     * Ignores inbound fragments in this bridge test.
                                     *
                                     * @param format payload format
                                     * @param bytes borrowed slice
                                     * @param last final fragment flag
                                     */
                                    @Override
                                    public void onFragment(Format format, ByteBuffer bytes, boolean last) {}

                                    /**
                                     * Completes on peer close.
                                     *
                                     * @param code close code
                                     * @param reason close reason
                                     */
                                    @Override
                                    public void onClose(int code, String reason) {
                                        done.complete(null);
                                    }

                                    /**
                                     * Fails on transport error.
                                     *
                                     * @param failure error cause
                                     */
                                    @Override
                                    public void onError(Throwable failure) {
                                        done.completeExceptionally(failure);
                                    }
                                });
                                return done.minimalCompletionStage();
                            }

                            // POST body read with explicit timeout/cancelRead fence
                            if (!permitHeld.compareAndSet(false, true)) {
                                return exchange.start(409, Map.of()).toCompletableFuture().minimalCompletionStage();
                            }
                            AtomicBoolean outcomeClaimed = new AtomicBoolean();
                            CompletableFuture<Void> done = new CompletableFuture<>();
                            CompletionStage<ByteBuffer> readStage = exchange.readBody(16);
                            if (req.query().containsKey("id") && req.query().get("id").contains("timeout")) {
                                if (outcomeClaimed.compareAndSet(false, true)) {
                                    exchange.cancelRead();
                                    exchange.cancelRead();
                                    permitHeld.set(false);
                                    exchange.start(408, Map.of())
                                            .thenCompose(ignored -> exchange.write(ByteBuffer.allocate(0), true))
                                            .whenComplete((v, err) -> {
                                                if (err != null) {
                                                    done.completeExceptionally(err);
                                                } else {
                                                    done.complete(null);
                                                }
                                            });
                                }
                            }
                            readStage.whenComplete((buf, err) -> {
                                if (!outcomeClaimed.compareAndSet(false, true)) {
                                    return;
                                }
                                permitHeld.set(false);
                                if (err != null) {
                                    int status = (err instanceof BodyTooLargeException || err.getCause() instanceof BodyTooLargeException)
                                            ? 413 : 400;
                                    exchange.start(status, Map.of()).whenComplete((v, e) -> done.complete(null));
                                } else {
                                    admittedBytes.addAndGet(buf.remaining());
                                    exchange.start(200, Map.of()).whenComplete((v, e) -> done.complete(null));
                                }
                            });
                            return done.minimalCompletionStage();
                        }

                        /**
                         * Unused in API-04 bridge test.
                         *
                         * @param path endpoint path
                         * @return never returns
                         */
                        @Override
                        public HubClients clients(String path) {
                            throw new UnsupportedOperationException();
                        }

                        /**
                         * Unused in API-04 bridge test.
                         *
                         * @param path endpoint path
                         * @return never returns
                         */
                        @Override
                        public HubGroups groups(String path) {
                            throw new UnsupportedOperationException();
                        }

                        /**
                         * Completes immediately on shutdown.
                         *
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> shutdown() {
                            return CompletableFuture.completedStage(null);
                        }
                    },
                    () -> SignalRServer.create(List.of(endpoint), ServerOptions.defaults(), appExec, scheduler));

            // 1. Synchronous WebSocket upgrade decision with reentrant onOpen on caller thread
            ScriptedExchange wsAccept = new ScriptedExchange(new TransportRequest(
                    "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()), true);
            server.handle(wsAccept).toCompletableFuture().join();
            wsAccept.assertSingleDecisionOnRequestThread();
            assertEquals("upgrade", wsAccept.decision);
            assertEquals(1, wsAccept.sentMessages.get());

            // 2. Synchronous pre-upgrade rejection on caller thread
            ScriptedExchange wsReject = new ScriptedExchange(new TransportRequest(
                    "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), false, true, HubIdentity.anonymous()), false);
            server.handle(wsReject).toCompletableFuture().join();
            wsReject.assertSingleDecisionOnRequestThread();
            assertEquals("start", wsReject.decision);
            assertEquals(400, wsReject.status);

            // 3. Timed-out POST: cancelRead x2, writable 408 + empty flush, permit released, late read fenced
            ScriptedExchange timedOutPost = new ScriptedExchange(new TransportRequest(
                    "POST", "HTTP/1.1", "/ws", Map.of("id", List.of("timeout")), Map.of(), true, false,
                    HubIdentity.anonymous()), false);
            server.handle(timedOutPost).toCompletableFuture().join();
            assertEquals(408, timedOutPost.status);
            assertEquals(1, timedOutPost.emptyFlushWrites.get());
            assertEquals(2, timedOutPost.cancelReadCalls.get());
            assertFalse(permitHeld.get());
            assertEquals(0, admittedBytes.get());

            // Stale body completion after cancelRead fails with CancellationException and cannot deliver bytes
            timedOutPost.deliverLateBody(ByteBuffer.wrap("late-prefix".getBytes(StandardCharsets.UTF_8)));
            assertThrows(CancellationException.class, () -> timedOutPost.bodyStage.join());
            assertEquals(0, admittedBytes.get());

            // cancelRead() firing a synchronous callback on readStage cannot claim 200 or release permit twice
            ScriptedExchange syncCallbackPost = new ScriptedExchange(new TransportRequest(
                    "POST", "HTTP/1.1", "/ws", Map.of("id", List.of("timeout")), Map.of(), true, false,
                    HubIdentity.anonymous()), false);
            AtomicInteger syncCallbackCount = new AtomicInteger();
            syncCallbackPost.bodyStage.whenComplete((buf, err) -> {
                if (err instanceof CancellationException) {
                    syncCallbackCount.incrementAndGet();
                }
            });
            server.handle(syncCallbackPost).toCompletableFuture().join();
            assertEquals(408, syncCallbackPost.status);
            assertEquals(1, syncCallbackCount.get());
            assertFalse(permitHeld.get());
            syncCallbackPost.abort();
            syncCallbackPost.disconnected().toCompletableFuture().join();

            // Subsequent fresh POST succeeds cleanly with its own permit and bytes
            ScriptedExchange freshPost = new ScriptedExchange(new TransportRequest(
                    "POST", "HTTP/1.1", "/ws", Map.of("id", List.of("fresh")), Map.of(), true, false,
                    HubIdentity.anonymous()), false);
            CompletionStage<Void> freshStage = server.handle(freshPost);
            freshPost.deliverLateBody(ByteBuffer.wrap("fresh".getBytes(StandardCharsets.UTF_8)));
            freshStage.toCompletableFuture().join();
            assertEquals(200, freshPost.status);
            assertEquals(5, admittedBytes.get());
            assertFalse(permitHeld.get());

            server.close();
        } finally {
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Waits on a start latch during multithreaded race tests.
     *
     * @param latch countdown latch to await
     */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Creates a permissive test access policy.
     *
     * @return permissive {@link HubAccess}
     */
    private static HubAccess allowAllAccess() {
        return new HubAccess() {
            /**
             * Permits all connections.
             *
             * @param path hub path
             * @param identity caller identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Permits all invocations.
             *
             * @param call hub call
             * @param target canonical target
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Scripted host {@link Exchange} double verifying API-04 caller-thread decisions, reentrant open,
     * {@code cancelRead} retirement, and zero-byte flushes.
     */
    private static final class ScriptedExchange implements Exchange {

        private final TransportRequest request;
        private final boolean reentrantOpen;
        private final Thread requestThread = Thread.currentThread();
        final CompletableFuture<ByteBuffer> bodyStage = new CompletableFuture<>();
        final CompletableFuture<Void> disconnectedStage = new CompletableFuture<>();
        final AtomicInteger cancelReadCalls = new AtomicInteger();
        final AtomicInteger emptyFlushWrites = new AtomicInteger();
        final AtomicInteger sentMessages = new AtomicInteger();
        final AtomicBoolean readCancelled = new AtomicBoolean();
        String decision;
        Thread decisionThread;
        int status = -1;

        /**
         * Creates a scripted exchange bound to the current caller thread.
         *
         * @param request immutable request snapshot
         * @param reentrantOpen whether {@link #upgrade(SocketListener)} fires {@code onOpen} reentrantly
         */
        private ScriptedExchange(TransportRequest request, boolean reentrantOpen) {
            this.request = request;
            this.reentrantOpen = reentrantOpen;
        }

        /**
         * Returns the immutable request snapshot.
         *
         * @return request snapshot
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Starts a body read that fails immediately if {@link #cancelRead()} has already retired the read generation.
         *
         * @param limit positive byte limit
         * @return body completion stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            if (readCancelled.get()) {
                bodyStage.completeExceptionally(new CancellationException("Read cancelled before start"));
            }
            return bodyStage;
        }

        /**
         * Synchronously retires input reading while keeping response output writable.
         */
        @Override
        public void cancelRead() {
            cancelReadCalls.incrementAndGet();
            if (readCancelled.compareAndSet(false, true)) {
                bodyStage.completeExceptionally(new CancellationException("Read cancelled"));
            }
        }

        /**
         * Records response start status and decision thread.
         *
         * @param status HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int status, Map<String, String> headers) {
            recordDecision("start");
            this.status = status;
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records response writes including empty flush writes.
         *
         * @param bytes borrowed buffer
         * @param flush whether to flush
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            if (bytes.remaining() == 0 && flush) {
                emptyFlushWrites.incrementAndGet();
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records WebSocket upgrade on the caller thread and optionally invokes {@code onOpen} reentrantly.
         *
         * @param listener server socket listener
         * @return stage yielding a recording {@link SocketWriter}
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            recordDecision("upgrade");
            SocketWriter writer = new SocketWriter() {
                /**
                 * Records outbound socket sends.
                 *
                 * @param format frame format
                 * @param bytes frame payload
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
                    sentMessages.incrementAndGet();
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Records socket close.
                 *
                 * @param code close code
                 * @param reason close reason
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> close(int code, String reason) {
                    return CompletableFuture.completedStage(null);
                }
            };
            if (reentrantOpen) {
                listener.onOpen(writer);
            }
            return CompletableFuture.completedStage(writer);
        }

        /**
         * Returns the disconnect observation stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnectedStage;
        }

        /**
         * Completes the disconnect stage on abort.
         */
        @Override
        public void abort() {
            disconnectedStage.complete(null);
        }

        /**
         * Attempts to complete the body stage with a read-only buffer (ignored if already retired by {@code cancelRead}).
         *
         * @param bytes delivered body bytes
         */
        void deliverLateBody(ByteBuffer bytes) {
            if (!readCancelled.get()) {
                bodyStage.complete(bytes.asReadOnlyBuffer());
            }
        }

        /**
         * Asserts that exactly one decision occurred synchronously on the requesting thread.
         */
        void assertSingleDecisionOnRequestThread() {
            assertSame(requestThread, decisionThread, "Upgrade or rejection decision must run on caller thread");
        }

        /**
         * Records the single HTTP response or upgrade decision and rejects conflicting second decisions.
         *
         * @param kind decision label
         */
        private void recordDecision(String kind) {
            if (decision != null) {
                throw new IllegalStateException("Duplicate exchange decision: " + decision + " then " + kind);
            }
            decision = kind;
            decisionThread = Thread.currentThread();
        }
    }
}
