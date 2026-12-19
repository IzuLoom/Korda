package io.github.izuloom.korda.signalr.spring.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises terminal WebSocket events independently of container scheduling. */
final class JakartaUpgradeLifecycleTest implements SocketListener {

    private final ExecutorService io = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
    private Runnable expireGrace;
    private final ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1) {
        /**
         * Captures the five-second grace for deterministic expiry while scheduling retries normally.
         *
         * @param command timer action
         * @param delay initial wait
         * @param unit delay unit
         * @return cancellable timer
         */
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (unit.toMillis(delay) == 5_000L) {
                expireGrace = command;
            }
            return super.schedule(command, delay, unit);
        }
    };
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final List<Runnable> hooks = new CopyOnWriteArrayList<>();
    private final List<SendHandler> pending = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Thread> closeThread = new CompletableFuture<>();
    private final AtomicInteger closeCalls = new AtomicInteger();
    private final SignalRSecurity security = new SignalRSecurity(Set.of(), false, false);
    private int status = 200;
    private boolean committed;
    private boolean failHandler;
    private boolean failUpgrade;
    private boolean errorBeforeOpen;
    private boolean rejectUpgrade;
    private Endpoint endpoint;
    private final RemoteEndpoint.Async remote = stub(RemoteEndpoint.Async.class, (proxy, method, args) -> {
        switch (method.getName()) {
            case "setSendTimeout" -> assertEquals(10_000L, args[0]);
            case "sendBinary" -> pending.add((SendHandler) args[1]);
            default -> throw new UnsupportedOperationException(method.getName());
        }
        return null;
    });
    private final Session session = stub(Session.class, (proxy, method, args) -> switch (method.getName()) {
        case "getAsyncRemote" -> remote;
        case "isOpen" -> !closeThread.isDone();
        case "addMessageHandler" -> {
            if (failHandler && args[0] == ByteBuffer.class) {
                throw new IllegalStateException("cannot install binary handler");
            }
            yield null;
        }
        case "close" -> {
            closeCalls.incrementAndGet();
            closeThread.complete(Thread.currentThread());
            yield null;
        }
        default -> throw new UnsupportedOperationException(method.getName());
    });
    private final ServerContainer container = stub(ServerContainer.class, (proxy, method, args) -> {
        ServerEndpointConfig config = (ServerEndpointConfig) args[2];
        endpoint = config.getConfigurator().getEndpointInstance(Endpoint.class);
        if (errorBeforeOpen) {
            endpoint.onError(session, new IOException("pre-open failure"));
            if (!failUpgrade) {
                return null;
            }
        }
        if (failUpgrade) {
            throw new IOException("container upgrade failed");
        }
        if (rejectUpgrade) {
            status = 403;
            return null;
        }
        status = 101;
        committed = true;
        endpoint.onOpen(session, config);
        return null;
    });
    private final ServletContext context = stub(ServletContext.class, (proxy, method, args) -> container);
    private final HttpServletRequest request = stub(HttpServletRequest.class, (proxy, method, args) -> context);
    private final HttpServletResponse response = stub(HttpServletResponse.class, (proxy, method, args) ->
            switch (method.getName()) {
                case "isCommitted" -> committed;
                case "getStatus" -> status;
                case "setStatus" -> {
                    status = (Integer) args[0];
                    yield null;
                }
                case "setHeader", "setContentLengthLong" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });

    /**
     * Constructs a typed test double for one container interface.
     *
     * @param type container interface class
     * @param handler deterministic method implementation
     * @param <T> Jakarta API interface
     * @return proxy confined to this test
     */
    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    /** Stops all per-test workers and discards any remaining timers. */
    @AfterEach
    void stopWorkers() {
        scheduler.shutdownNow();
        io.shutdownNow();
    }

    /**
     * Initiates one synthetic HTTP upgrade.
     *
     * @return the adapter stage, independent of whether the container calls onOpen
     */
    private CompletableFuture<SocketWriter> upgrade() {
        return JakartaUpgrade.upgrade(
                        request, response, "/chat", this, null, security, io, scheduler, hooks::add, hooks::remove)
                .toCompletableFuture();
    }

    /** Checks that a synchronous exception leaves no default 200 and preserves a previous commitment. */
    @Test
    void containerExceptionOnlyChangesUncommittedResponse() {
        failUpgrade = true;
        assertTrue(upgrade().isCompletedExceptionally());
        assertEquals(500, status);
        status = 101;
        committed = true;
        assertTrue(upgrade().isCompletedExceptionally());
        assertEquals(101, status);
        assertTrue(events.isEmpty());
    }

    /** A refusal returned normally by the container must release the pending upgrade claim. */
    @Test
    void containerRefusalSettlesUpgradeWithoutOpening() {
        rejectUpgrade = true;
        assertTrue(upgrade().isCompletedExceptionally());
        assertEquals(403, status);
        assertTrue(events.isEmpty());
    }

    /**
     * A failure callback that precedes the return of the container upgrade must settle HTTP too.
     *
     * @param throwsAfterError whether the container also throws after the callback
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preOpenErrorNeverFallsThroughToDefaultHttpSuccess(boolean throwsAfterError) {
        errorBeforeOpen = true;
        failUpgrade = throwsAfterError;
        assertTrue(upgrade().isCompletedExceptionally());
        assertEquals(500, status);
        assertTrue(events.isEmpty());
    }

    /**
     * Ensures a partially configured endpoint cannot deliver a usable writer or retain a shutdown hook.
     *
     * @throws Exception if disposal does not complete in time
     */
    @Test
    void handlerRegistrationFailureDisposesSessionWithoutOpening() throws Exception {
        failHandler = true;
        assertTrue(upgrade().isCompletedExceptionally());
        assertEquals(101, status);
        assertTrue(events.isEmpty());
        assertTrue(hooks.isEmpty());
        assertNotSame(Thread.currentThread(), closeThread.get(5, TimeUnit.SECONDS));
        endpoint.onError(session, new IOException());
        assertTrue(events.isEmpty());
    }

    /** Ensures a peer close wins over the failure of an outstanding send and a stale native success. */
    @Test
    void peerCloseFailsActiveAndQueuedSendsBeforeLateSuccess() {
        SocketWriter writer = upgrade().join();
        var active = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        var queued = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        active.whenComplete((ignored, error) -> events.add("send"));
        endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
        assertTrue(active.isCompletedExceptionally());
        assertTrue(queued.isCompletedExceptionally());
        pending.getFirst().onResult(new SendResult(session));
        endpoint.onError(session, new IOException());
        assertTrue(active.isCompletedExceptionally());
        assertEquals(List.of("open", "close", "send"), events);
        assertEquals(1, pending.size());
        assertTrue(hooks.isEmpty());
    }

    /** Ensures a transport error fails the active send even if the remote never invokes its callback. */
    @Test
    void transportFailureSettlesActiveSendAndRejectsFurtherWrites() {
        SocketWriter writer = upgrade().join();
        var active = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        endpoint.onError(session, new IOException());
        assertTrue(active.isCompletedExceptionally());
        assertTrue(writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture().isCompletedExceptionally());
        assertEquals(List.of("open", "error"), events);
        assertTrue(hooks.isEmpty());
    }

    /**
     * An abort during a stalled send must also release a close waiting for that send.
     *
     * @throws Exception if the deferred close hangs
     */
    @Test
    void abortWhileCloseIsDeferredStillDisposesSession() throws Exception {
        SocketWriter writer = upgrade().join();
        var active = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        var closing = writer.close(1000, "").toCompletableFuture();
        hooks.getFirst().run();
        assertTrue(active.isCompletedExceptionally());
        assertNotSame(Thread.currentThread(), closeThread.get(5, TimeUnit.SECONDS));
        closing.get(5, TimeUnit.SECONDS);
        pending.getFirst().onResult(new SendResult(session));
        assertTrue(hooks.isEmpty());
        assertEquals(List.of("open", "error"), events);
    }

    /**
     * A duplicate native completion must leave the subsequent send in flight.
     *
     * @throws Exception if a completion callback fails to release its send
     */
    @Test
    void staleCallbackDoesNotAdvanceNextSend() throws Exception {
        SocketWriter writer = upgrade().join();
        var first = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        var second = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        var third = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        pending.getFirst().onResult(new SendResult(session));
        first.get(5, TimeUnit.SECONDS);
        pending.getFirst().onResult(new SendResult(session));
        assertEquals(2, pending.size());
        pending.get(1).onResult(new SendResult(session));
        second.get(5, TimeUnit.SECONDS);
        pending.get(2).onResult(new SendResult(session));
        third.get(5, TimeUnit.SECONDS);
        endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
        assertTrue(hooks.isEmpty());
    }

    /**
     * Verifies forced shutdown schedules native close outside the lifecycle thread.
     *
     * @throws Exception if the I/O worker does not close the session
     */
    @Test
    void forcedAbortReleasesPendingSendAndUsesIoPool() throws Exception {
        SocketWriter writer = upgrade().join();
        var active = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        hooks.getFirst().run();
        assertTrue(active.isCompletedExceptionally());
        assertNotSame(Thread.currentThread(), closeThread.get(5, TimeUnit.SECONDS));
        assertTrue(hooks.isEmpty());
        assertEquals(List.of("open", "error"), events);
    }

    /**
     * Verifies the core abort path retires the upgraded socket once even with late send and close callbacks.
     *
     * @throws Exception if a native close does not reach the I/O worker
     */
    @Test
    void exchangeAbortRetiresNativeSocketOnce() throws Exception {
        TransportRequest snapshot = new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of(), Map.of(), true, true, HubIdentity.anonymous());
        ServletExchange exchange = new ServletExchange(
                request, response, snapshot, null, security, io, scheduler, hooks::add, hooks::remove);
        SocketWriter writer = exchange.upgrade(this).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(1, hooks.size());
        var active = writer.send(Format.BINARY, ByteBuffer.allocate(1)).toCompletableFuture();
        exchange.abort();
        exchange.abort();
        assertTrue(active.isCompletedExceptionally());
        assertTrue(exchange.disconnected().toCompletableFuture().isDone());
        assertNotSame(Thread.currentThread(), closeThread.get(5, TimeUnit.SECONDS));
        pending.getFirst().onResult(new SendResult(session));
        endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
        assertTrue(hooks.isEmpty());
        assertEquals(1, closeCalls.get());
        assertEquals(List.of("open", "error"), events);
    }

    /**
     * Fills the single worker and its queue so a close cannot be executed immediately.
     *
     * @throws Exception if close fails to resume on the I/O worker when capacity returns
     */
    @Test
    void saturatedIoPoolDoesNotRunNativeCloseOnCaller() throws Exception {
        SocketWriter writer = upgrade().join();
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        io.execute(() -> {
            worker.complete(Thread.currentThread());
            release.join();
        });
        try {
            worker.get(5, TimeUnit.SECONDS);
            io.execute(release::join);
            var closing = writer.close(1000, "").toCompletableFuture();
            assertFalse(closeThread.isDone());
            release.complete(null);
            closing.get(5, TimeUnit.SECONDS);
            assertEquals(worker.join(), closeThread.get(5, TimeUnit.SECONDS));
            endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
            assertTrue(hooks.isEmpty());
        } finally {
            release.complete(null);
        }
    }

    /**
     * Expiring the observable close stage must not discard native disposal when the I/O pool recovers.
     *
     * @param fillQueue whether the initial close is rejected instead of queued
     * @throws Exception if the I/O worker does not resume disposal
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graceExpiryStillDisposesQueuedOrRejectedSession(boolean fillQueue) throws Exception {
        SocketWriter writer = upgrade().join();
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        io.execute(() -> {
            worker.complete(Thread.currentThread());
            release.join();
        });
        try {
            worker.get(5, TimeUnit.SECONDS);
            if (fillQueue) {
                io.execute(release::join);
            }
            var closing = writer.close(1000, "").toCompletableFuture();
            expireGrace.run();
            assertTrue(closing.isCompletedExceptionally());
            assertTrue(writer.close(1000, "").toCompletableFuture().isCompletedExceptionally());
            assertFalse(closeThread.isDone());
            release.complete(null);
            assertEquals(worker.join(), closeThread.get(2, TimeUnit.SECONDS));
            assertEquals(1, closeCalls.get());
            assertEquals(List.of("open", "error"), events);
            assertTrue(hooks.isEmpty());
        } finally {
            release.complete(null);
        }
    }

    /**
     * Records successful opens.
     *
     * @param writer newly opened writer
     */
    @Override
    public void onOpen(SocketWriter writer) {
        events.add("open");
    }

    /**
     * Records unexpected deliveries.
     *
     * @param format received format
     * @param bytes borrowed bytes
     * @param last final fragment indicator
     */
    @Override
    public void onFragment(Format format, ByteBuffer bytes, boolean last) {
        events.add("fragment");
    }

    /**
     * Records peer closure.
     *
     * @param code received close code
     * @param reason public reason
     */
    @Override
    public void onClose(int code, String reason) {
        events.add("close");
    }

    /**
     * Records post-open errors.
     *
     * @param failure underlying container failure
     */
    @Override
    public void onError(Throwable failure) {
        events.add("error");
    }
}
