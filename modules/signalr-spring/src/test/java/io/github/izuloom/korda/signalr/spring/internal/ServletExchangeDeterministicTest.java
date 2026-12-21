package io.github.izuloom.korda.signalr.spring.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spi.BodyTooLargeException;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit tests verifying {@link ServletExchange} async lifecycle, {@link ReadListener} and
 * {@link WriteListener} readiness boundaries, {@code cancelRead()} generation fencing, {@code BodyTooLargeException},
 * I/O-pool-serialized flushes, competing terminal races, and {@link JakartaUpgrade} surrogate and send serialization.
 */
final class ServletExchangeDeterministicTest {

    private ExecutorService ioExecutor;
    private ScheduledExecutorService scheduler;

    /**
     * Initializes dedicated test executors prior to each test case.
     */
    @BeforeEach
    void setUp() {
        ioExecutor = Executors.newFixedThreadPool(4);
        scheduler = Executors.newScheduledThreadPool(2);
    }

    /**
     * Tears down test executors after each test case.
     */
    @AfterEach
    void tearDown() {
        ioExecutor.shutdownNow();
        scheduler.shutdownNow();
    }

    /**
     * Verifies single {@code startAsync} with timeout 0, {@link AsyncListener} registration before admission,
     * {@code onStartAsync} re-registration, single atomic {@code complete()}, and zero access to recycled request
     * or response objects after completion.
     */
    @Test
    void asyncLifecycleSingleStartTimeoutZeroReRegistrationAndNoRecycledAccess() {
        FakeServletHarness harness = new FakeServletHarness("POST", "/chat", Map.of());
        ServletExchange exchange = new ServletExchange(
                harness.request,
                harness.response,
                sampleRequest("POST", "/chat", false),
                null,
                new SignalRSecurity(Set.of(), false, false),
                ioExecutor,
                scheduler,
                null,
                null,
                16);

        assertEquals(1, harness.startAsyncCalls.get());
        assertEquals(0L, harness.asyncTimeout.get());
        assertEquals(1, harness.asyncListeners.size());

        // Simulate container starting a new async cycle -> listener re-registers on new AsyncContext
        AsyncListener original = harness.asyncListeners.getFirst();
        FakeAsyncContext secondCycle = new FakeAsyncContext(harness);
        try {
            original.onStartAsync(new AsyncEvent(secondCycle));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertEquals(1, secondCycle.listeners.size());
        assertEquals(0L, secondCycle.timeout);

        // Competing error, timeout, abort, and handle completion -> single complete(), zero recycled access
        exchange.start(200, Map.of("Content-Type", "text/plain")).toCompletableFuture().join();
        assertEquals(200, harness.status.get());
        assertEquals(0, harness.sendErrorCalls.get());
        assertEquals("no-store", harness.responseHeaders.get("Cache-Control"));
        assertFalse(harness.writeListenerInstalled.get());

        exchange.abort();
        exchange.abort();
        exchange.onHandleComplete(null);
        try {
            original.onTimeout(new AsyncEvent(secondCycle));
            original.onError(new AsyncEvent(secondCycle, new IOException("late")));
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        assertEquals(1, secondCycle.completeCalls.get());
        assertTrue(exchange.disconnected().toCompletableFuture().isDone());
        harness.markRecycled();
        // Further abort or complete calls must never touch recycled request/response
        exchange.abort();
        assertEquals(0, harness.recycledAccesses.get());
    }

    /**
     * Verifies {@link ReadListener} respects {@code isReady() == false} with zero extra reads, rejects compressed
     * and ambiguous framing, and enforces exact 65,536 versus 65,537 limits for declared and chunked bodies.
     */
    @Test
    void readListenerReadinessFramingChecksAnd65536Vs65537Boundary() {
        // 1. Compressed Content-Encoding rejected before reading
        FakeServletHarness gzip = new FakeServletHarness(
                "POST", "/chat", Map.of("Content-Encoding", List.of("gzip"), "Content-Length", List.of("5")));
        ServletExchange gzipEx = newExchange(gzip, "POST", "/chat", false);
        assertThrows(CompletionException.class, () -> gzipEx.readBody(65_536).toCompletableFuture().join());
        assertEquals(0, gzip.inputStream.readCalls.get());

        // 2. Ambiguous Transfer-Encoding + Content-Length rejected
        FakeServletHarness ambiguous = new FakeServletHarness(
                "POST",
                "/chat",
                Map.of("Transfer-Encoding", List.of("chunked"), "Content-Length", List.of("10")));
        ServletExchange ambEx = newExchange(ambiguous, "POST", "/chat", false);
        assertThrows(CompletionException.class, () -> ambEx.readBody(65_536).toCompletableFuture().join());
        assertEquals(0, ambiguous.inputStream.readCalls.get());

        // 3. Declared Content-Length 65,537 -> BodyTooLargeException with zero reads
        FakeServletHarness declaredOver = new FakeServletHarness(
                "POST", "/chat", Map.of("Content-Length", List.of("65537")));
        ServletExchange overEx = newExchange(declaredOver, "POST", "/chat", false);
        CompletionException overErr = assertThrows(
                CompletionException.class, () -> overEx.readBody(65_536).toCompletableFuture().join());
        assertInstanceOf(BodyTooLargeException.class, overErr.getCause());
        assertEquals(0, declaredOver.inputStream.readCalls.get());

        // 4. Chunked 65,536 bytes across isReady() == false boundaries succeeds with zero extra reads
        FakeServletHarness chunked65536 = new FakeServletHarness(
                "POST", "/chat", Map.of("Transfer-Encoding", List.of("chunked")));
        ServletExchange ex65536 = newExchange(chunked65536, "POST", "/chat", false);
        CompletionStage<ByteBuffer> stage65536 = ex65536.readBody(65_536);
        assertNotNull(chunked65536.inputStream.listener);

        byte[] part1 = new byte[32_768];
        byte[] part2 = new byte[32_768];
        for (int i = 0; i < part1.length; i++) {
            part1[i] = (byte) (i & 0xFF);
            part2[i] = (byte) ((i + 7) & 0xFF);
        }
        chunked65536.inputStream.enqueueChunk(part1);
        chunked65536.inputStream.ready = true;
        chunked65536.inputStream.fireDataAvailable();
        int readsAfterPart1 = chunked65536.inputStream.readCalls.get();
        // Now stream is not ready; firing onDataAvailable must perform zero reads
        chunked65536.inputStream.ready = false;
        chunked65536.inputStream.fireDataAvailable();
        assertEquals(readsAfterPart1, chunked65536.inputStream.readCalls.get());
        assertFalse(stage65536.toCompletableFuture().isDone());

        chunked65536.inputStream.enqueueChunk(part2);
        chunked65536.inputStream.ready = true;
        chunked65536.inputStream.fireDataAvailable();
        chunked65536.inputStream.fireAllDataRead();

        ByteBuffer result = stage65536.toCompletableFuture().join();
        assertTrue(result.isReadOnly());
        assertEquals(0, result.position());
        assertEquals(65_536, result.remaining());
        byte[] got = new byte[65_536];
        result.get(got);
        byte[] expected = new byte[65_536];
        System.arraycopy(part1, 0, expected, 0, 32_768);
        System.arraycopy(part2, 0, expected, 32_768, 32_768);
        assertArrayEquals(expected, got);

        // 5. Chunked 65,537 bytes fails with BodyTooLargeException and admits zero bytes
        FakeServletHarness chunked65537 = new FakeServletHarness(
                "POST", "/chat", Map.of("Transfer-Encoding", List.of("chunked")));
        ServletExchange ex65537 = newExchange(chunked65537, "POST", "/chat", false);
        CompletionStage<ByteBuffer> stage65537 = ex65537.readBody(65_536);
        chunked65537.inputStream.enqueueChunk(new byte[65_536]);
        chunked65537.inputStream.enqueueChunk(new byte[] {1});
        chunked65537.inputStream.ready = true;
        chunked65537.inputStream.fireDataAvailable();
        CompletionException chunkOver = assertThrows(
                CompletionException.class, () -> stage65537.toCompletableFuture().join());
        assertInstanceOf(BodyTooLargeException.class, chunkOver.getCause());
    }

    /**
     * Verifies {@link ServletExchange#cancelRead()} atomically retires the read generation before failing the
     * pending read stage with {@link CancellationException}, fences late data/EOF/error callbacks, leaves output
     * writable for empty 408 without completing {@link AsyncContext} or triggering {@link ServletExchange#disconnected()}.
     */
    @Test
    void cancelReadRetiresGenerationFencesLateCallbacksAndLeavesWritable408() {
        FakeServletHarness harness = new FakeServletHarness(
                "POST", "/chat", Map.of("Transfer-Encoding", List.of("chunked")));
        ServletExchange exchange = newExchange(harness, "POST", "/chat", false);

        CompletionStage<ByteBuffer> readStage = exchange.readBody(65_536);
        harness.inputStream.enqueueChunk("partial-prefix".getBytes(StandardCharsets.UTF_8));
        harness.inputStream.ready = true;
        harness.inputStream.fireDataAvailable();
        assertFalse(readStage.toCompletableFuture().isDone());

        // Cancel read on simulated 10,000 ms deadline
        exchange.cancelRead();
        exchange.cancelRead(); // idempotent

        CompletionException cancelled = assertThrows(
                CompletionException.class, () -> readStage.toCompletableFuture().join());
        assertInstanceOf(CancellationException.class, cancelled.getCause());
        assertFalse(exchange.disconnected().toCompletableFuture().isDone());
        assertEquals(0, harness.asyncContext.completeCalls.get());

        // Force late data, EOF, and error callbacks: must be completely fenced with zero reads
        int readsBeforeLate = harness.inputStream.readCalls.get();
        harness.inputStream.enqueueChunk("late-tail".getBytes(StandardCharsets.UTF_8));
        harness.inputStream.ready = true;
        harness.inputStream.fireDataAvailable();
        harness.inputStream.fireAllDataRead();
        harness.inputStream.fireError(new IOException("late read error"));
        assertEquals(readsBeforeLate, harness.inputStream.readCalls.get());
        assertFalse(exchange.disconnected().toCompletableFuture().isDone());

        // Response remains writable for empty 408
        exchange.start(408, Map.of("Content-Type", "text/plain", "Content-Length", "0")).toCompletableFuture().join();
        assertEquals(408, harness.status.get());
        assertEquals("no-store", harness.responseHeaders.get("Cache-Control"));
        assertFalse(harness.writeListenerInstalled.get());

        exchange.onHandleComplete(null);
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /**
     * Verifies {@link WriteListener} respects {@code isReady() == false} boundaries, resumes at the exact saved
     * offset, signals newly queued writes while ready, preserves engine {@code Cache-Control}, handles empty flush,
     * and keeps the write stage pending while an explicit flush stalls on the I/O pool.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void writeListenerReadinessSavedOffsetsAndStalledFlushOnIoPool() throws Exception {
        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exchange = new ServletExchange(
                harness.request,
                harness.response,
                sampleRequest("GET", "/chat", false),
                "https://app.example.org",
                new SignalRSecurity(Set.of("https://app.example.org"), true, false),
                ioExecutor,
                scheduler,
                null,
                null,
                8); // 8-byte chunks to force multi-chunk readiness pause

        exchange.start(200, Map.of(
                        "Content-Type", "text/event-stream",
                        "Cache-Control", "no-cache,no-store"))
                .toCompletableFuture()
                .join();

        assertEquals("no-cache,no-store", harness.responseHeaders.get("Cache-Control"));
        assertEquals("https://app.example.org", harness.responseHeaders.get("Access-Control-Allow-Origin"));
        assertEquals("true", harness.responseHeaders.get("Access-Control-Allow-Credentials"));
        assertEquals("Origin", harness.responseHeaders.get("Vary"));
        assertFalse(harness.writeListenerInstalled.get());

        // Stall flush behind a latch to confirm write stage stays pending until flush completes
        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch allowFlushReturn = new CountDownLatch(1);
        harness.outputStream.onFlushHook = () -> {
            flushEntered.countDown();
            try {
                allowFlushReturn.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8); // 16 bytes -> two 8-byte chunks
        ByteBuffer borrowed = ByteBuffer.wrap(payload).asReadOnlyBuffer();
        // First write makes stream not-ready after 1 write call (8 bytes)
        harness.outputStream.flipUnreadyAfterWrites.set(1);

        CompletionStage<Void> write1 = exchange.write(borrowed, true);
        // Caller's borrowed ByteBuffer position must never be mutated
        assertEquals(0, borrowed.position());
        assertTrue(harness.writeListenerInstalled.get());

        // Container fires first onWritePossible -> writes first 8 bytes and stops when isReady() == false
        harness.outputStream.ready = true;
        harness.outputStream.fireWritePossible();
        assertEquals(8, harness.outputStream.written.size());
        assertEquals(1, harness.outputStream.writeCalls.get());
        assertFalse(write1.toCompletableFuture().isDone());

        // While isReady() == false, no further writes happen
        assertEquals(1, harness.outputStream.writeCalls.get());

        // Resume at saved offset 8 -> writes remaining 8 bytes, then dispatches flush on ioExecutor
        harness.outputStream.flipUnreadyAfterWrites.set(0);
        harness.outputStream.ready = true;
        harness.outputStream.fireWritePossible();

        assertTrue(flushEntered.await(5, TimeUnit.SECONDS));
        assertEquals(16, harness.outputStream.written.size());
        assertFalse(write1.toCompletableFuture().isDone(), "Write stage must remain pending while flush is stalled");

        allowFlushReturn.countDown();
        write1.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertArrayEquals(payload, harness.outputStream.written.toByteArray());

        // Empty write with flush=true when stream is already ready schedules drain + flush on ioExecutor
        harness.outputStream.onFlushHook = null;
        int flushesBefore = harness.outputStream.flushCalls.get();
        exchange.write(ByteBuffer.allocate(0).asReadOnlyBuffer(), true)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        assertEquals(flushesBefore + 1, harness.outputStream.flushCalls.get());
    }

    /**
     * Checks the status and body visible to a failed flush observer before its reentrant abort completes
     * the exchange. A committed response must keep the original bytes and status.
     */
    @Test
    void flushRejectionReplacesOnlyUncommittedOutputBeforeAbort() {
        ioExecutor.shutdown();
        for (boolean committed : List.of(false, true)) {
            FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
            ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
            exchange.start(200, Map.of("Content-Length", "1")).toCompletableFuture().join();
            var write = exchange.write(ByteBuffer.wrap(new byte[] {42}), true);
            AtomicInteger observedStatus = new AtomicInteger();
            write.whenComplete((ignored, failure) -> {
                observedStatus.set(harness.status.get());
                exchange.abort();
            });
            harness.committed = committed;
            harness.outputStream.ready = true;
            harness.outputStream.fireWritePossible();

            var failure = assertThrows(CompletionException.class, () -> write.toCompletableFuture().join());
            assertInstanceOf(RejectedExecutionException.class, failure.getCause());
            assertEquals(committed ? 200 : 503, observedStatus.get());
            assertEquals(observedStatus.get(), harness.status.get());
            assertEquals(committed ? "1" : "0", harness.responseHeaders.get("Content-Length"));
            assertArrayEquals(committed ? new byte[] {42} : new byte[0], harness.outputStream.written.toByteArray());
            assertEquals(1, harness.asyncContext.completeCalls.get());
            assertTrue(exchange.disconnected().toCompletableFuture().isDone());
        }
    }

    /** Verifies that input readiness observed after cancellation cannot authorize another Servlet read. */
    @Test
    void cancellationDuringInputReadinessPreventsReadAndKeepsOutputWritable() {
        FakeServletHarness harness = new FakeServletHarness("POST", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "POST", "/chat", false);
        var body = exchange.readBody(65_536);
        harness.inputStream.enqueueChunk(new byte[] {1});
        harness.inputStream.ready = true;
        harness.inputStream.onReadyHook = exchange::cancelRead;
        harness.inputStream.fireDataAvailable();
        assertEquals(0, harness.inputStream.readCalls.get());
        var failure = assertThrows(CompletionException.class, () -> body.toCompletableFuture().join());
        assertInstanceOf(CancellationException.class, failure.getCause());
        exchange.start(408, Map.of()).toCompletableFuture().join();
        exchange.onHandleComplete(null);
        assertEquals(408, harness.status.get());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /** Verifies that a stale positive readiness result cannot allow a write after cancellation. */
    @Test
    void abortDuringWriteReadinessPreventsOutput() {
        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
        exchange.start(200, Map.of()).toCompletableFuture().join();
        var write = exchange.write(ByteBuffer.wrap(new byte[] {42}), false);
        harness.outputStream.ready = true;
        harness.outputStream.customIsReadyHook = () -> {
            exchange.abort();
            return true;
        };
        harness.outputStream.fireWritePossible();
        assertTrue(write.toCompletableFuture().isCompletedExceptionally());
        assertEquals(0, harness.outputStream.writeCalls.get());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /** Verifies a timeout after container commitment retires the exchange without starting a second response. */
    @Test
    void readTimeoutAfterCommitAbortsWithoutASecondStatus() {
        FakeServletHarness harness = new FakeServletHarness("POST", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "POST", "/chat", false);
        var read = exchange.readBody(65_536);
        harness.committed = true;
        exchange.cancelRead();
        assertTrue(read.toCompletableFuture().isCompletedExceptionally());
        var response = exchange.start(408, Map.of("Content-Length", "0"));
        assertTrue(response.toCompletableFuture().isCompletedExceptionally());
        assertEquals(200, harness.status.get());
        assertTrue(harness.responseHeaders.isEmpty());
        assertTrue(exchange.disconnected().toCompletableFuture().isDone());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /**
     * Ensures container failure retires the request before the read continuation can initiate another response.
     *
     * @throws IOException if the simulated async event fails
     */
    @Test
    void asyncErrorPreventsReentrantResponseBeforeReadFailureDelivery() throws IOException {
        FakeServletHarness harness = new FakeServletHarness("POST", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "POST", "/chat", false);
        var read = exchange.readBody(65_536);
        AtomicBoolean responseRejected = new AtomicBoolean();
        read.whenComplete((ignored, failure) -> {
            responseRejected.set(exchange.start(400, Map.of()).toCompletableFuture().isCompletedExceptionally());
            exchange.onHandleComplete(null);
        });
        harness.asyncListeners.getFirst().onError(new AsyncEvent(harness.asyncContext, new IOException("closed")));
        assertTrue(responseRejected.get());
        assertEquals(200, harness.status.get());
        assertTrue(exchange.disconnected().toCompletableFuture().isDone());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /**
     * Aborts in the I/O worker's readiness probe. No flush may follow the terminal transition.
     *
     * @throws InterruptedException if the worker cannot be joined
     */
    @Test
    void abortDuringFlushReadinessPreventsFlush() throws InterruptedException {
        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
        exchange.start(200, Map.of()).toCompletableFuture().join();
        var write = exchange.write(ByteBuffer.allocate(0), true);
        Thread caller = Thread.currentThread();
        harness.outputStream.ready = true;
        harness.outputStream.customIsReadyHook = () -> {
            if (Thread.currentThread() != caller) {
                exchange.abort();
            }
            return true;
        };
        harness.outputStream.fireWritePossible();
        ioExecutor.shutdown();
        assertTrue(ioExecutor.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(write.toCompletableFuture().isCompletedExceptionally());
        assertEquals(0, harness.outputStream.flushCalls.get());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /**
     * Ensures abort fails the write immediately but lets an active I/O operation return before Servlet recycling.
     *
     * @throws InterruptedException if the worker cannot be joined
     */
    @Test
    void abortDefersContextCompletionUntilFlushReturns() throws InterruptedException {
        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
        exchange.start(200, Map.of()).toCompletableFuture().join();
        var write = exchange.write(ByteBuffer.allocate(0), true);
        AtomicInteger completionsDuringFlush = new AtomicInteger(-1);
        harness.outputStream.ready = true;
        harness.outputStream.onFlushHook = () -> {
            exchange.abort();
            completionsDuringFlush.set(harness.asyncContext.completeCalls.get());
        };
        harness.outputStream.fireWritePossible();
        ioExecutor.shutdown();
        assertTrue(ioExecutor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(0, completionsDuringFlush.get());
        assertTrue(write.toCompletableFuture().isCompletedExceptionally());
        assertEquals(1, harness.asyncContext.completeCalls.get());
    }

    /**
     * Verifies container {@link WriteListener#onError(Throwable)} and unexpected
     * {@link AsyncListener#onComplete(AsyncEvent)} fence an in-flight {@code ioExecutor} flush before
     * returning to container request/response recycling, while still failing pending writes and signalling
     * {@link ServletExchange#disconnected()} promptly.
     *
     * @throws Exception if thread coordination fails
     */
    @Test
    void containerErrorAndCompletionFenceInFlightIoPoolFlushBeforeContainerRecycle() throws Exception {
        // 1. WriteListener.onError must fence an in-flight ioExecutor flush before container recycle.
        FakeServletHarness errorHarness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange errorExchange = newExchange(errorHarness, "GET", "/chat", false);
        errorExchange.start(200, Map.of("Content-Type", "text/event-stream")).toCompletableFuture().join();

        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch allowFlushReturn = new CountDownLatch(1);
        errorHarness.outputStream.onFlushHook = () -> {
            flushEntered.countDown();
            try {
                allowFlushReturn.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            errorHarness.outputStream.touchAfterFlush();
        };

        CompletionStage<Void> write = errorExchange.write(
                ByteBuffer.wrap("data: hi\n\n".getBytes(StandardCharsets.UTF_8)), true);
        errorHarness.outputStream.ready = true;
        errorHarness.outputStream.fireWritePossible();
        assertTrue(flushEntered.await(5, TimeUnit.SECONDS), "Expected ioExecutor flush to enter");

        Thread containerErr = new Thread(() -> {
            errorHarness.outputStream.fireError(new IOException("Broken pipe"));
            errorHarness.markRecycled();
        }, "container-write-error");
        containerErr.start();

        try {
            assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> write.toCompletableFuture().get(5, TimeUnit.SECONDS));
            errorExchange.disconnected().toCompletableFuture().get(5, TimeUnit.SECONDS);
            containerErr.join(100);
            assertTrue(containerErr.isAlive(), "Container onError must not return while ioExecutor flush is in flight");
            assertFalse(errorHarness.recycled.get(), "Container must not recycle stream before flush returns");
        } finally {
            allowFlushReturn.countDown();
        }
        containerErr.join(5_000);
        assertFalse(containerErr.isAlive(), "Container onError must finish once flush returns");
        assertTrue(errorHarness.recycled.get());
        assertEquals(0, errorHarness.recycledAccesses.get());
        assertEquals(1, errorHarness.asyncContext.completeCalls.get());

        // 2. Unexpected AsyncListener.onComplete must also fence an in-flight ioExecutor flush before recycle.
        FakeServletHarness completeHarness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange completeExchange = newExchange(completeHarness, "GET", "/chat", false);
        completeExchange.start(200, Map.of("Content-Type", "text/event-stream")).toCompletableFuture().join();

        CountDownLatch flushEntered2 = new CountDownLatch(1);
        CountDownLatch allowFlushReturn2 = new CountDownLatch(1);
        completeHarness.outputStream.onFlushHook = () -> {
            flushEntered2.countDown();
            try {
                allowFlushReturn2.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            completeHarness.outputStream.touchAfterFlush();
        };

        CompletionStage<Void> write2 = completeExchange.write(
                ByteBuffer.wrap("data: hi2\n\n".getBytes(StandardCharsets.UTF_8)), true);
        completeHarness.outputStream.ready = true;
        completeHarness.outputStream.fireWritePossible();
        assertTrue(flushEntered2.await(5, TimeUnit.SECONDS), "Expected second ioExecutor flush to enter");

        Thread containerComplete = new Thread(() -> {
            try {
                completeHarness.asyncListeners.getFirst().onComplete(new AsyncEvent(completeHarness.asyncContext));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            completeHarness.markRecycled();
        }, "container-async-complete");
        containerComplete.start();

        try {
            assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> write2.toCompletableFuture().get(5, TimeUnit.SECONDS));
            completeExchange.disconnected().toCompletableFuture().get(5, TimeUnit.SECONDS);
            containerComplete.join(100);
            assertTrue(
                    containerComplete.isAlive(),
                    "Container onComplete must not return while ioExecutor flush is in flight");
            assertFalse(completeHarness.recycled.get(), "Container must not recycle stream before flush returns");
        } finally {
            allowFlushReturn2.countDown();
        }
        containerComplete.join(5_000);
        assertFalse(containerComplete.isAlive(), "Container onComplete must finish once flush returns");
        assertTrue(completeHarness.recycled.get());
        assertEquals(0, completeHarness.recycledAccesses.get());
        assertEquals(0, completeHarness.asyncContext.completeCalls.get(),
                "The last flush must not complete a context already completed by the container");
    }

    /**
     * Regression test for the Tomcat 11 ABBA deadlock between {@code SocketWrapperBase.getLock()} (held across
     * container callbacks and acquired by {@code DISPATCH_EXECUTE} inside {@code setWriteListener}/{@code setReadListener})
     * and {@link ServletExchange}'s per-exchange lock. Proves {@code setWriteListener} and {@code setReadListener}
     * never hold {@code servletAccessLock} when invoking container dispatch hooks concurrently with
     * {@code onWritePossible}, {@code WriteListener.onError}, {@code onDataAvailable}, or {@code ReadListener.onError}.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void listenerRegistrationDoesNotDeadlockWithContainerLockInCallbacks() throws Exception {
        // 1. setWriteListener() vs container onWritePossible() holding outer container lock.
        {
            FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
            ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
            exchange.start(200, Map.of("Content-Type", "text/event-stream")).toCompletableFuture().join();

            java.util.concurrent.locks.ReentrantLock containerLock = new java.util.concurrent.locks.ReentrantLock();
            CountDownLatch setListenerEntered = new CountDownLatch(1);
            CountDownLatch containerLocked = new CountDownLatch(1);
            harness.outputStream.ready = true;
            harness.outputStream.onSetWriteListenerHook = () -> {
                setListenerEntered.countDown();
                try {
                    assertTrue(containerLocked.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                // Simulate Tomcat DISPATCH_EXECUTE -> AbstractProcessor.executeDispatches() -> socketWrapper.getLock().
                containerLock.lock();
                containerLock.unlock();
            };

            AtomicReference<CompletionStage<Void>> writeStage = new AtomicReference<>();
            Thread worker = new Thread(
                    () -> writeStage.set(exchange.write(
                            ByteBuffer.wrap("hi".getBytes(StandardCharsets.UTF_8)), false)),
                    "worker-set-write-listener");
            worker.setDaemon(true);
            worker.start();
            assertTrue(setListenerEntered.await(5, TimeUnit.SECONDS));

            Thread container = new Thread(() -> {
                containerLock.lock();
                try {
                    containerLocked.countDown();
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    harness.outputStream.fireWritePossible();
                } finally {
                    containerLock.unlock();
                }
            }, "container-on-write-possible");
            container.setDaemon(true);
            container.start();

            worker.join(3_000);
            container.join(3_000);
            boolean deadlocked = worker.isAlive() || container.isAlive();
            if (deadlocked) {
                worker.interrupt();
                container.interrupt();
            }
            assertFalse(deadlocked, "ABBA deadlock between setWriteListener() and onWritePossible()");
            writeStage.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        // 2. setWriteListener() vs container WriteListener.onError() holding outer container lock.
        {
            FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
            ServletExchange exchange = newExchange(harness, "GET", "/chat", false);
            exchange.start(200, Map.of("Content-Type", "text/event-stream")).toCompletableFuture().join();

            java.util.concurrent.locks.ReentrantLock containerLock = new java.util.concurrent.locks.ReentrantLock();
            CountDownLatch setListenerEntered = new CountDownLatch(1);
            CountDownLatch containerLocked = new CountDownLatch(1);
            harness.outputStream.onSetWriteListenerHook = () -> {
                setListenerEntered.countDown();
                try {
                    assertTrue(containerLocked.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                containerLock.lock();
                containerLock.unlock();
            };

            AtomicReference<CompletionStage<Void>> writeStage = new AtomicReference<>();
            Thread worker = new Thread(
                    () -> writeStage.set(exchange.write(
                            ByteBuffer.wrap("hi".getBytes(StandardCharsets.UTF_8)), false)),
                    "worker-set-write-listener-err");
            worker.setDaemon(true);
            worker.start();
            assertTrue(setListenerEntered.await(5, TimeUnit.SECONDS));

            Thread container = new Thread(() -> {
                containerLock.lock();
                try {
                    containerLocked.countDown();
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    harness.outputStream.fireError(new IOException("Broken pipe"));
                } finally {
                    containerLock.unlock();
                }
            }, "container-on-write-error");
            container.setDaemon(true);
            container.start();

            worker.join(3_000);
            container.join(3_000);
            boolean deadlocked = worker.isAlive() || container.isAlive();
            if (deadlocked) {
                worker.interrupt();
                container.interrupt();
            }
            assertFalse(deadlocked, "ABBA deadlock between setWriteListener() and WriteListener.onError()");
            assertTrue(writeStage.get().toCompletableFuture().isCompletedExceptionally());
        }

        // 3. setReadListener() vs container ReadListener.onDataAvailable() and onError() holding outer container lock.
        {
            FakeServletHarness harness = new FakeServletHarness(
                    "POST", "/chat", Map.of("Transfer-Encoding", List.of("chunked")));
            ServletExchange exchange = newExchange(harness, "POST", "/chat", false);

            java.util.concurrent.locks.ReentrantLock containerLock = new java.util.concurrent.locks.ReentrantLock();
            CountDownLatch setListenerEntered = new CountDownLatch(1);
            CountDownLatch containerLocked = new CountDownLatch(1);
            harness.inputStream.enqueueChunk("hello".getBytes(StandardCharsets.UTF_8));
            harness.inputStream.ready = true;
            harness.inputStream.onSetReadListenerHook = () -> {
                setListenerEntered.countDown();
                try {
                    assertTrue(containerLocked.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                containerLock.lock();
                containerLock.unlock();
            };

            AtomicReference<CompletionStage<ByteBuffer>> readStage = new AtomicReference<>();
            Thread worker = new Thread(() -> readStage.set(exchange.readBody(1024)), "worker-set-read-listener");
            worker.setDaemon(true);
            worker.start();
            assertTrue(setListenerEntered.await(5, TimeUnit.SECONDS));

            Thread container = new Thread(() -> {
                containerLock.lock();
                try {
                    containerLocked.countDown();
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    harness.inputStream.fireDataAvailable();
                    harness.inputStream.fireAllDataRead();
                } finally {
                    containerLock.unlock();
                }
            }, "container-on-data-available");
            container.setDaemon(true);
            container.start();

            worker.join(3_000);
            container.join(3_000);
            boolean deadlocked = worker.isAlive() || container.isAlive();
            if (deadlocked) {
                worker.interrupt();
                container.interrupt();
            }
            assertFalse(deadlocked, "ABBA deadlock between setReadListener() and ReadListener.onDataAvailable()");
            ByteBuffer buf = readStage.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            assertEquals("hello", new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /**
     * Verifies WebSocket pre-upgrade rejection enters async mode synchronously on the request thread, installs
     * {@link WriteListener} only for nonempty refusal bodies, and never leaves an undecided request as empty 200.
     */
    @Test
    void webSocketPreUpgradeRejectionEntersAsyncOnRequestThreadAndHandlesUndecidedFallback() {
        // Non-empty 403 refusal enters async on request thread and installs WriteListener for body
        FakeServletHarness refusal403 = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange ex403 = newExchange(refusal403, "GET", "/chat", true);
        assertEquals(0, refusal403.startAsyncCalls.get(), "Must not startAsync before handle() for WS");

        ex403.start(403, Map.of("Content-Type", "text/plain", "Content-Length", "49"))
                .toCompletableFuture()
                .join();
        assertEquals(1, refusal403.startAsyncCalls.get());
        assertEquals(1, refusal403.asyncListeners.size());
        assertFalse(refusal403.writeListenerInstalled.get(), "No WriteListener until write() is called");

        CompletionStage<Void> w = ex403.write(
                ByteBuffer.wrap("The user associated with this connection changed.".getBytes(StandardCharsets.UTF_8)),
                true);
        assertTrue(refusal403.writeListenerInstalled.get());
        refusal403.outputStream.ready = true;
        refusal403.outputStream.fireWritePossible();
        w.toCompletableFuture().join();
        ex403.finishWebSocketDispatchOnRequestThread(CompletableFuture.completedStage(null), null);
        assertEquals(1, refusal403.asyncContext.completeCalls.get());
        assertEquals("The user associated with this connection changed.",
                refusal403.outputStream.written.toString(StandardCharsets.UTF_8));

        // Undecided WS exchange (e.g. shutdown failure before start/upgrade) emits 503 synchronously, never empty 200
        FakeServletHarness undecided = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exUndecided = newExchange(undecided, "GET", "/chat", true);
        exUndecided.finishWebSocketDispatchOnRequestThread(
                CompletableFuture.failedStage(new java.util.concurrent.RejectedExecutionException("full")), null);
        assertEquals(503, undecided.status.get());
        assertEquals(0, undecided.startAsyncCalls.get());
    }

    /**
     * Verifies {@link JakartaUpgrade} reassembles split UTF-16 surrogate pairs across partial text callbacks,
     * rejects unfinished surrogates at message end, copies pooled binary buffers before returning, serializes
     * one in-flight async send at a time, and rechecks browser origin while declining extensions/subprotocols.
     *
     * @throws Exception if async completion times out
     */
    @Test
    @SuppressWarnings("unchecked")
    void jakartaUpgradeSplitSurrogateUnfinishedSurrogateBinaryCopyAndSingleInFlightSend() throws Exception {
        AtomicReference<ServerEndpointConfig> capturedConfig = new AtomicReference<>();
        AtomicReference<MessageHandler.Partial<String>> textHandler = new AtomicReference<>();
        AtomicReference<MessageHandler.Partial<ByteBuffer>> binaryHandler = new AtomicReference<>();
        AtomicInteger activeSends = new AtomicInteger(0);
        AtomicInteger maxConcurrentSends = new AtomicInteger(0);
        List<SendHandler> capturedSendHandlers = new CopyOnWriteArrayList<>();
        AtomicInteger sessionCloseCalls = new AtomicInteger(0);
        AtomicBoolean sessionOpen = new AtomicBoolean(true);

        RemoteEndpoint.Async fakeAsyncRemote = (RemoteEndpoint.Async) Proxy.newProxyInstance(
                RemoteEndpoint.Async.class.getClassLoader(),
                new Class<?>[] {RemoteEndpoint.Async.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setSendTimeout" -> {
                            return null;
                        }
                        case "sendText", "sendBinary" -> {
                            int current = activeSends.incrementAndGet();
                            maxConcurrentSends.accumulateAndGet(current, Math::max);
                            capturedSendHandlers.add((SendHandler) args[1]);
                            return null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    }
                });

        Session fakeSession = (Session) Proxy.newProxyInstance(
                Session.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAsyncRemote" -> {
                            return fakeAsyncRemote;
                        }
                        case "isOpen" -> {
                            return sessionOpen.get();
                        }
                        case "addMessageHandler" -> {
                            if (args[0] == String.class) {
                                textHandler.set((MessageHandler.Partial<String>) args[1]);
                            } else if (args[0] == ByteBuffer.class) {
                                binaryHandler.set((MessageHandler.Partial<ByteBuffer>) args[1]);
                            }
                            return null;
                        }
                        case "close" -> {
                            sessionOpen.set(false);
                            sessionCloseCalls.incrementAndGet();
                            return null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    }
                });

        ServerContainer fakeContainer = (ServerContainer) Proxy.newProxyInstance(
                ServerContainer.class.getClassLoader(),
                new Class<?>[] {ServerContainer.class},
                (proxy, method, args) -> {
                    if ("upgradeHttpToWebSocket".equals(method.getName())) {
                        ServerEndpointConfig cfg = (ServerEndpointConfig) args[2];
                        capturedConfig.set(cfg);
                        // Reentrant onOpen during upgradeHttpToWebSocket
                        Endpoint ep = cfg.getConfigurator().getEndpointInstance(Endpoint.class);
                        ep.onOpen(fakeSession, cfg);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        harness.serverContainer = fakeContainer;

        List<byte[]> receivedText = new CopyOnWriteArrayList<>();
        List<byte[]> receivedBinary = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> observedError = new AtomicReference<>();
        AtomicReference<SocketWriter> openWriter = new AtomicReference<>();

        SocketListener listener = new SocketListener() {
            /** Records opened writer. @param writer active writer */
            @Override
            public void onOpen(SocketWriter writer) {
                openWriter.set(writer);
            }

            /** Records received fragment bytes. @param format format @param bytes payload @param last final flag */
            @Override
            public void onFragment(Format format, ByteBuffer bytes, boolean last) {
                byte[] copy = new byte[bytes.remaining()];
                bytes.get(copy);
                if (format == Format.TEXT) {
                    receivedText.add(copy);
                } else {
                    receivedBinary.add(copy);
                }
            }

            /** Records close. @param code close code @param reason reason */
            @Override
            public void onClose(int code, String reason) {
            }

            /** Records terminal error. @param failure error cause */
            @Override
            public void onError(Throwable failure) {
                observedError.set(failure);
            }
        };

        SignalRSecurity security = new SignalRSecurity(Set.of("https://ok.example"), false, false);
        SocketWriter writer = JakartaUpgrade.upgrade(
                        harness.request,
                        harness.response,
                        "/chat",
                        listener,
                        "https://ok.example",
                        security,
                        ioExecutor,
                        scheduler,
                        null,
                        null)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertNotNull(writer);
        assertEquals(openWriter.get(), writer);

        // Verify configurator origin recheck, zero subprotocols, zero extensions
        ServerEndpointConfig.Configurator cfg = capturedConfig.get().getConfigurator();
        assertTrue(cfg.checkOrigin("https://OK.EXAMPLE:443"));
        assertFalse(cfg.checkOrigin("https://evil.example"));
        assertFalse(cfg.checkOrigin(null));
        assertEquals("", cfg.getNegotiatedSubprotocol(List.of("json"), List.of("json")));
        assertEquals(List.of(), cfg.getNegotiatedExtensions(List.of(), List.of()));

        // Verify 1-in-flight async send serialization
        CompletionStage<Void> s1 = writer.send(Format.TEXT, ByteBuffer.wrap("one".getBytes(StandardCharsets.UTF_8)));
        CompletionStage<Void> s2 = writer.send(Format.BINARY, ByteBuffer.wrap(new byte[] {1, 2, 3}));
        assertEquals(1, activeSends.get());
        assertEquals(1, capturedSendHandlers.size());
        assertFalse(s1.toCompletableFuture().isDone());
        assertFalse(s2.toCompletableFuture().isDone());

        activeSends.decrementAndGet();
        capturedSendHandlers.get(0).onResult(new SendResult(fakeSession));
        s1.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(2, capturedSendHandlers.size());
        assertEquals(1, maxConcurrentSends.get());

        activeSends.decrementAndGet();
        capturedSendHandlers.get(1).onResult(new SendResult(fakeSession));
        s2.toCompletableFuture().get(5, TimeUnit.SECONDS);

        // Split UTF-16 surrogate pair for U+1F600 (😀 = \uD83D\uDE00 -> F0 9F 98 80) across two Partial<String> calls
        textHandler.get().onMessage("hi\uD83D", false);
        textHandler.get().onMessage("\uDE00!", true);
        ByteArrayOutputStream combinedText = new ByteArrayOutputStream();
        for (byte[] chunk : receivedText) {
            combinedText.writeBytes(chunk);
        }
        assertEquals("hi\uD83D\uDE00!", combinedText.toString(StandardCharsets.UTF_8));

        // Pooled ByteBuffer mutated immediately after onMessage returns must not corrupt delivered bytes
        byte[] pooled = new byte[] {10, 20, 30};
        ByteBuffer pooledBuf = ByteBuffer.wrap(pooled);
        binaryHandler.get().onMessage(pooledBuf, true);
        pooled[0] = 99;
        pooled[1] = 98;
        assertArrayEquals(new byte[] {10, 20, 30}, receivedBinary.getFirst());

        // Unfinished high surrogate at last=true must reject with CharacterCodingException and close socket
        textHandler.get().onMessage("bad\uD83D", true);
        assertInstanceOf(CharacterCodingException.class, observedError.get());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sessionCloseCalls.get() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(sessionCloseCalls.get() >= 1);
    }

    /**
     * Verifies {@link SignalRHandlerMapping} directly intercepts every hostile path targeting a registered endpoint
     * prefix ({@code %2f}, {@code %5c}, backslash, traversal, {@code //}, {@code ;matrix}, bad escapes, bad UTF-8,
     * encoded aliases) at order {@code -1} with exact HTTP 400 empty body while leaving unrelated paths unmapped.
     *
     * @throws Exception if handler execution fails
     */
    @Test
    void handlerMappingRejectsAllHostilePathsDirectlyWith400EmptyBody() throws Exception {
        io.github.izuloom.korda.signalr.HubEndpoint ep = io.github.izuloom.korda.signalr.HubEndpoint
                .builder("/chat", new io.github.izuloom.korda.signalr.HubAccess() {
                    /** Permits authenticated callers. @param p path @param id identity @return authenticated */
                    @Override
                    public boolean allowConnection(String p, HubIdentity id) {
                        return id.authenticated();
                    }

                    /** Permits all calls. @param call call @param target target @return true */
                    @Override
                    public boolean allowInvocation(io.github.izuloom.korda.signalr.HubCall call, String target) {
                        return true;
                    }
                })
                .build();
        io.github.izuloom.korda.signalr.SignalRServer server = io.github.izuloom.korda.signalr.SignalRServer.create(
                List.of(ep), io.github.izuloom.korda.signalr.ServerOptions.defaults(), ioExecutor, scheduler);
        try {
            SignalRHandlerMapping mapping = new SignalRHandlerMapping(
                    List.of(ep),
                    server,
                    new SignalRSecurity(Set.of(), false, false),
                    (req, tok) -> Optional.empty(),
                    ioExecutor,
                    scheduler,
                    () -> true,
                    null,
                    null);
            assertEquals(-1, mapping.getOrder());

            List<String> hostile = List.of(
                    "/chat%2fnegotiate",
                    "/chat%2Fnegotiate",
                    "/chat%5cnegotiate",
                    "/chat%5Cnegotiate",
                    "/chat\\negotiate",
                    "/chat/../chat",
                    "/foo/../chat",
                    "/chat/./negotiate",
                    "//chat",
                    "/chat//negotiate",
                    "/chat;matrix=1",
                    "/chat/negotiate;jsessionid=123",
                    "/chat%2",
                    "/chat%ZZ",
                    "/chat%FF",
                    "/chat/%C0%AFnegotiate",
                    "/%63hat",
                    "/chat/negoti%61te");
            for (String uri : hostile) {
                FakeServletHarness harness = new FakeServletHarness("GET", uri, Map.of());
                var chain = mapping.getHandler(harness.request);
                assertNotNull(chain, "Expected order -1 rejection chain for hostile path: " + uri);
                ((org.springframework.web.HttpRequestHandler) chain.getHandler())
                        .handleRequest(harness.request, harness.response);
                assertEquals(400, harness.status.get(), "Expected 400 for hostile path: " + uri);
                assertEquals("0", harness.responseHeaders.get("Content-Length"));
                assertEquals(0, harness.outputStream.written.size());
            }

            // Clean unrelated paths, trailing slash, suffix, and disabled /refresh remain unmapped (null -> 404 or MVC)
            for (String cleanUnmapped : List.of("/chat/", "/chat.json", "/chat/refresh", "/other/hello%20world", "/chatroom/info")) {
                FakeServletHarness harness = new FakeServletHarness("GET", cleanUnmapped, Map.of());
                assertEquals(null, mapping.getHandler(harness.request), "Expected unmapped null for: " + cleanUnmapped);
            }
        } finally {
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Regression test for the WriteListener lost-wakeup race: fires {@link WriteListener#onWritePossible()}
     * synchronously inside {@link ServletOutputStream#isReady()} returning {@code false} during both write pumping
     * and explicit I/O-pool flush, proving output retries immediately without stalling.
     *
     * @throws Exception if writes time out or stall
     */
    @Test
    void writeListenerDoesNotLoseWakeupWhenOnWritePossibleFiresDuringIsReadyFalseOnWriteAndFlush() throws Exception {
        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        ServletExchange exchange = new ServletExchange(
                harness.request,
                harness.response,
                sampleRequest("GET", "/chat", false),
                null,
                new SignalRSecurity(Set.of(), false, false),
                ioExecutor,
                scheduler,
                null,
                null,
                8);
        exchange.start(200, Map.of("Content-Type", "application/octet-stream")).toCompletableFuture().join();

        // Inject two lost-wakeup races:
        // 1) During write drain: isReady() returns false on call #1, firing onWritePossible() synchronously before returning false!
        // 2) During runFlushOnIoPool: isReady() returns false on call #4, firing onWritePossible() synchronously before returning false!
        AtomicInteger isReadyChecks = new AtomicInteger(0);
        harness.outputStream.customIsReadyHook = () -> {
            int n = isReadyChecks.incrementAndGet();
            if (n == 1 || n == 4) {
                harness.outputStream.ready = true;
                harness.outputStream.fireWritePossible();
                return false;
            }
            return true;
        };

        byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        CompletionStage<Void> writeStage = exchange.write(ByteBuffer.wrap(payload).asReadOnlyBuffer(), true);

        // Kick off initial container onWritePossible()
        harness.outputStream.ready = true;
        harness.outputStream.fireWritePossible();

        writeStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertArrayEquals(payload, harness.outputStream.written.toByteArray());
        assertEquals(1, harness.outputStream.flushCalls.get());
        assertTrue(isReadyChecks.get() >= 5, "Expected retry loops on both write and flush readiness races");
    }

    /**
     * Regression test verifying {@link JakartaUpgrade} delivers {@link SocketListener#onOpen(SocketWriter)} strictly
     * before a concurrent container {@code onMessage} triggered during {@code addMessageHandler}, and completes a
     * deferred close handshake outside {@code sendLock} without deadlocking even when {@code ioExecutor} rejects.
     *
     * @throws Exception if synchronization times out or deadlocks
     */
    @Test
    @SuppressWarnings("unchecked")
    void jakartaUpgradeOrdersOnOpenBeforeConcurrentOnMessageAndClosesOutsideSendLockOnRejection() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        AtomicReference<SendHandler> pendingSendHandler = new AtomicReference<>();
        AtomicReference<Endpoint> endpointRef = new AtomicReference<>();
        AtomicBoolean sessionOpen = new AtomicBoolean(true);

        ExecutorService rejectingIo = Executors.newSingleThreadExecutor();
        rejectingIo.shutdown(); // Always rejects execute(...) to exercise fallback closeTask.run()

        RemoteEndpoint.Async fakeAsyncRemote = (RemoteEndpoint.Async) Proxy.newProxyInstance(
                RemoteEndpoint.Async.class.getClassLoader(),
                new Class<?>[] {RemoteEndpoint.Async.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setSendTimeout" -> null;
                    case "sendText" -> {
                        pendingSendHandler.set((SendHandler) args[1]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        Session[] sessionHolder = new Session[1];
        Session fakeSession = (Session) Proxy.newProxyInstance(
                Session.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAsyncRemote" -> fakeAsyncRemote;
                    case "isOpen" -> sessionOpen.get();
                    case "addMessageHandler" -> {
                        if (args[0] == String.class) {
                            MessageHandler.Partial<String> h = (MessageHandler.Partial<String>) args[1];
                            // Fire an inbound message immediately from another thread before onOpen returns!
                            Thread t = new Thread(() -> h.onMessage("early-msg", true));
                            t.start();
                            t.join(2_000);
                        }
                        yield null;
                    }
                    case "close" -> {
                        sessionOpen.set(false);
                        // Invoke onClose from a SEPARATE thread (blocking on join) to prove sendLock is NOT held!
                        Thread closeCallback = new Thread(() -> endpointRef.get().onClose(
                                sessionHolder[0], new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, "")));
                        closeCallback.start();
                        closeCallback.join(3_000);
                        assertFalse(closeCallback.isAlive(), "Deadlock detected: sendLock was held during session.close()");
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        sessionHolder[0] = fakeSession;

        ServerContainer fakeContainer = (ServerContainer) Proxy.newProxyInstance(
                ServerContainer.class.getClassLoader(),
                new Class<?>[] {ServerContainer.class},
                (proxy, method, args) -> {
                    if ("upgradeHttpToWebSocket".equals(method.getName())) {
                        ServerEndpointConfig cfg = (ServerEndpointConfig) args[2];
                        Endpoint ep = cfg.getConfigurator().getEndpointInstance(Endpoint.class);
                        endpointRef.set(ep);
                        ep.onOpen(fakeSession, cfg);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        FakeServletHarness harness = new FakeServletHarness("GET", "/chat", Map.of());
        harness.serverContainer = fakeContainer;

        SocketListener listener = new SocketListener() {
            /** Records onOpen ordering. @param writer writer */
            @Override
            public void onOpen(SocketWriter writer) {
                events.add("open");
            }

            /** Records fragment ordering. @param format format @param bytes payload @param last final flag */
            @Override
            public void onFragment(Format format, ByteBuffer bytes, boolean last) {
                byte[] copy = new byte[bytes.remaining()];
                bytes.get(copy);
                events.add("fragment:" + new String(copy, StandardCharsets.UTF_8));
            }

            /** Records close ordering. @param code code @param reason reason */
            @Override
            public void onClose(int code, String reason) {
                events.add("close:" + code);
            }

            /** Records unexpected error. @param failure cause */
            @Override
            public void onError(Throwable failure) {
                events.add("error:" + failure.getClass().getSimpleName());
            }
        };

        SocketWriter writer = JakartaUpgrade.upgrade(
                        harness.request,
                        harness.response,
                        "/chat",
                        listener,
                        null,
                        new SignalRSecurity(Set.of(), false, false),
                        rejectingIo,
                        scheduler,
                        null,
                        null)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertEquals(List.of("open", "fragment:early-msg"), events);

        // Start a send, queue close() while send is in flight, then complete send -> dispatchNextSend() closes
        // on rejectingIo fallback without holding sendLock (cross-thread onClose must not deadlock).
        CompletionStage<Void> sendStage = writer.send(Format.TEXT, ByteBuffer.wrap("hi".getBytes(StandardCharsets.UTF_8)));
        CompletionStage<Void> closeStage = writer.close(1000, "");
        pendingSendHandler.get().onResult(new SendResult(fakeSession));

        sendStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        closeStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("open", "fragment:early-msg", "close:1000"), events);
    }

    /**
     * Helper building a {@link ServletExchange} around a {@link FakeServletHarness}.
     *
     * @param harness fake Servlet harness
     * @param method HTTP method
     * @param path canonical path
     * @param wsUpgrade whether WebSocket upgrade is set
     * @return constructed exchange
     */
    private ServletExchange newExchange(FakeServletHarness harness, String method, String path, boolean wsUpgrade) {
        return new ServletExchange(
                harness.request,
                harness.response,
                sampleRequest(method, path, wsUpgrade),
                null,
                new SignalRSecurity(Set.of(), false, false),
                ioExecutor,
                scheduler,
                null,
                null,
                16);
    }

    /**
     * Builds a minimal valid {@link TransportRequest} snapshot for unit tests.
     *
     * @param method HTTP method
     * @param path canonical hub path
     * @param wsUpgrade whether marked as a WebSocket upgrade
     * @return transport request
     */
    private static TransportRequest sampleRequest(String method, String path, boolean wsUpgrade) {
        return new TransportRequest(
                method,
                "HTTP/1.1",
                path,
                Map.of(),
                Map.of(),
                true,
                wsUpgrade,
                new HubIdentity(true, "https://issuer", "t1", "alice", Optional.of("u1"), Map.of(), Optional.empty()));
    }

    /**
     * Minimal deterministic Servlet request/response/async/stream harness with recycle detection.
     */
    private static final class FakeServletHarness {

        final Map<String, List<String>> requestHeaders = new LinkedHashMap<>();
        final Map<String, String> responseHeaders = new LinkedHashMap<>();
        final AtomicInteger status = new AtomicInteger(200);
        final AtomicInteger sendErrorCalls = new AtomicInteger(0);
        final AtomicInteger startAsyncCalls = new AtomicInteger(0);
        final AtomicInteger recycledAccesses = new AtomicInteger(0);
        final AtomicBoolean recycled = new AtomicBoolean(false);
        final AtomicBoolean writeListenerInstalled = new AtomicBoolean(false);
        final AtomicReference<Long> asyncTimeout = new AtomicReference<>(-1L);
        final List<AsyncListener> asyncListeners = new CopyOnWriteArrayList<>();
        final FakeInputStream inputStream = new FakeInputStream();
        final FakeOutputStream outputStream = new FakeOutputStream(writeListenerInstalled, recycled, recycledAccesses);
        final FakeAsyncContext asyncContext = new FakeAsyncContext(this);
        final HttpServletRequest request;
        final HttpServletResponse response;
        volatile boolean committed;
        volatile Object serverContainer;

        /**
         * Creates a fake Servlet request and response pair.
         *
         * @param method HTTP method
         * @param uri request URI
         * @param headers request headers
         */
        FakeServletHarness(String method, String uri, Map<String, List<String>> headers) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                requestHeaders.put(e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue());
            }
            ServletContext servletContext = (ServletContext) Proxy.newProxyInstance(
                    ServletContext.class.getClassLoader(),
                    new Class<?>[] {ServletContext.class},
                    (proxy, m, args) -> {
                        if ("getAttribute".equals(m.getName())
                                && "jakarta.websocket.server.ServerContainer".equals(args[0])) {
                            return serverContainer;
                        }
                        return null;
                    });
            this.request = (HttpServletRequest) Proxy.newProxyInstance(
                    HttpServletRequest.class.getClassLoader(),
                    new Class<?>[] {HttpServletRequest.class},
                    (proxy, m, args) -> {
                        if (recycled.get()) {
                            recycledAccesses.incrementAndGet();
                            throw new IllegalStateException("Accessed recycled HttpServletRequest: " + m.getName());
                        }
                        return switch (m.getName()) {
                            case "getMethod" -> method;
                            case "getRequestURI" -> uri;
                            case "getContextPath" -> "";
                            case "getProtocol" -> "HTTP/1.1";
                            case "getServletContext" -> servletContext;
                            case "isAsyncSupported" -> true;
                            case "startAsync" -> {
                                startAsyncCalls.incrementAndGet();
                                yield asyncContext;
                            }
                            case "getInputStream" -> inputStream;
                            case "getHeaders" -> {
                                String key = ((String) args[0]).toLowerCase(java.util.Locale.ROOT);
                                yield Collections.enumeration(requestHeaders.getOrDefault(key, List.of()));
                            }
                            case "getHeaderNames" -> Collections.enumeration(requestHeaders.keySet());
                            case "getContentLengthLong" -> {
                                List<String> cl = requestHeaders.get("content-length");
                                yield (cl != null && cl.size() == 1) ? Long.parseLong(cl.getFirst()) : -1L;
                            }
                            default -> null;
                        };
                    });
            this.response = (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(),
                    new Class<?>[] {HttpServletResponse.class},
                    (proxy, m, args) -> {
                        if (recycled.get()) {
                            recycledAccesses.incrementAndGet();
                            throw new IllegalStateException("Accessed recycled HttpServletResponse: " + m.getName());
                        }
                        return switch (m.getName()) {
                            case "setStatus" -> {
                                status.set((Integer) args[0]);
                                yield null;
                            }
                            case "sendError" -> {
                                sendErrorCalls.incrementAndGet();
                                yield null;
                            }
                            case "setHeader" -> {
                                responseHeaders.put((String) args[0], (String) args[1]);
                                yield null;
                            }
                            case "setContentLengthLong" -> {
                                responseHeaders.put("Content-Length", Long.toString((Long) args[0]));
                                yield null;
                            }
                            case "getOutputStream" -> outputStream;
                            case "isCommitted" -> committed;
                            case "resetBuffer" -> {
                                outputStream.written.reset();
                                yield null;
                            }
                            default -> null;
                        };
                    });
        }

        /**
         * Marks the simulated container request and response as recycled to fail on any post-completion access.
         */
        void markRecycled() {
            recycled.set(true);
        }
    }

    /**
     * Fake {@link AsyncContext} recording timeout, listener registrations, and completion counts.
     */
    private static final class FakeAsyncContext implements AsyncContext {

        private final FakeServletHarness harness;
        final List<AsyncListener> listeners = new ArrayList<>();
        final AtomicInteger completeCalls = new AtomicInteger(0);
        long timeout = -1L;

        /**
         * Creates a fake async context bound to {@code harness}.
         *
         * @param harness owning harness
         */
        FakeAsyncContext(FakeServletHarness harness) {
            this.harness = harness;
        }

        /** Returns the simulated request. @return request */
        @Override
        public jakarta.servlet.ServletRequest getRequest() {
            return harness.request;
        }

        /** Returns the simulated response. @return response */
        @Override
        public jakarta.servlet.ServletResponse getResponse() {
            return harness.response;
        }

        /** Reports original request/response retention. @return true */
        @Override
        public boolean hasOriginalRequestAndResponse() {
            return true;
        }

        /** Unused dispatch stub. */
        @Override
        public void dispatch() {
        }

        /** Unused dispatch stub. @param path path */
        @Override
        public void dispatch(String path) {
        }

        /** Unused dispatch stub. @param context ctx @param path path */
        @Override
        public void dispatch(ServletContext context, String path) {
        }

        /** Records completion count. */
        @Override
        public void complete() {
            completeCalls.incrementAndGet();
        }

        /** Runs runnable directly. @param run runnable */
        @Override
        public void start(Runnable run) {
            run.run();
        }

        /** Records async listener. @param listener listener */
        @Override
        public void addListener(AsyncListener listener) {
            listeners.add(listener);
            harness.asyncListeners.add(listener);
        }

        /** Records async listener. @param listener listener @param req req @param resp resp */
        @Override
        public void addListener(
                AsyncListener listener, jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
            addListener(listener);
        }

        /** Unsupported listener factory stub. @param clazz class @param <T> type @return never */
        @Override
        public <T extends AsyncListener> T createListener(Class<T> clazz) {
            throw new UnsupportedOperationException();
        }

        /** Records timeout. @param timeout timeout millis */
        @Override
        public void setTimeout(long timeout) {
            this.timeout = timeout;
            harness.asyncTimeout.set(timeout);
        }

        /** Returns the configured async timeout. @return configured timeout */
        @Override
        public long getTimeout() {
            return timeout;
        }
    }

    /**
     * Controllable non-blocking {@link ServletInputStream} tracking exact readiness and read counts.
     */
    private static final class FakeInputStream extends ServletInputStream {

        private final List<byte[]> chunks = new ArrayList<>();
        final AtomicInteger readCalls = new AtomicInteger(0);
        volatile boolean ready;
        volatile boolean finished;
        volatile ReadListener listener;
        volatile Runnable onReadyHook;
        volatile Runnable onSetReadListenerHook;

        /**
         * Enqueues a chunk to be returned by subsequent {@link #read(byte[], int, int)} calls.
         *
         * @param chunk chunk bytes
         */
        void enqueueChunk(byte[] chunk) {
            chunks.add(chunk);
        }

        /**
         * Triggers {@link ReadListener#onDataAvailable()}.
         */
        void fireDataAvailable() {
            try {
                listener.onDataAvailable();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        /**
         * Marks EOF and triggers {@link ReadListener#onAllDataRead()}.
         */
        void fireAllDataRead() {
            finished = true;
            try {
                listener.onAllDataRead();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        /**
         * Triggers {@link ReadListener#onError(Throwable)}.
         *
         * @param t error
         */
        void fireError(Throwable t) {
            listener.onError(t);
        }

        /** Returns whether EOF has been reached. @return whether finished */
        @Override
        public boolean isFinished() {
            return finished;
        }

        /** Returns whether non-blocking reads can proceed immediately. @return whether ready */
        @Override
        public boolean isReady() {
            if (onReadyHook != null) {
                onReadyHook.run();
            }
            return ready && !chunks.isEmpty();
        }

        /** Stores the installed read listener. @param readListener listener */
        @Override
        public void setReadListener(ReadListener readListener) {
            this.listener = readListener;
            Runnable hook = onSetReadListenerHook;
            if (hook != null) {
                hook.run();
            }
        }

        /** Reads one byte. @return next byte or -1 */
        @Override
        public int read() {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : (one[0] & 0xFF);
        }

        /** Reads from the next enqueued chunk. @param b target @param off offset @param len length @return bytes read */
        @Override
        public int read(byte[] b, int off, int len) {
            readCalls.incrementAndGet();
            if (chunks.isEmpty()) {
                ready = false;
                return -1;
            }
            byte[] head = chunks.removeFirst();
            if (head.length <= len) {
                System.arraycopy(head, 0, b, off, head.length);
                if (chunks.isEmpty()) {
                    ready = false;
                }
                return head.length;
            }
            System.arraycopy(head, 0, b, off, len);
            byte[] rem = new byte[head.length - len];
            System.arraycopy(head, len, rem, 0, rem.length);
            chunks.addFirst(rem);
            return len;
        }
    }

    /**
     * Controllable non-blocking {@link ServletOutputStream} recording writes, readiness pauses, and flush hooks.
     */
    private static final class FakeOutputStream extends ServletOutputStream {

        private final AtomicBoolean installedFlag;
        private final AtomicBoolean recycled;
        private final AtomicInteger recycledAccesses;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final AtomicInteger writeCalls = new AtomicInteger(0);
        final AtomicInteger flushCalls = new AtomicInteger(0);
        final AtomicInteger flipUnreadyAfterWrites = new AtomicInteger(0);
        volatile boolean ready;
        volatile WriteListener listener;
        volatile Runnable onFlushHook;
        volatile Runnable onSetWriteListenerHook;
        volatile java.util.function.BooleanSupplier customIsReadyHook;

        /**
         * Creates a fake output stream updating {@code installedFlag} when a {@link WriteListener} is attached
         * and tracking post-recycle accesses.
         *
         * @param installedFlag flag flipped on {@link #setWriteListener}
         * @param recycled shared container recycle flag
         * @param recycledAccesses counter incremented on post-recycle stream touches
         */
        FakeOutputStream(AtomicBoolean installedFlag, AtomicBoolean recycled, AtomicInteger recycledAccesses) {
            this.installedFlag = installedFlag;
            this.recycled = recycled;
            this.recycledAccesses = recycledAccesses;
        }

        /**
         * Triggers {@link WriteListener#onError(Throwable)}.
         *
         * @param t container write error
         */
        void fireError(Throwable t) {
            listener.onError(t);
        }

        /**
         * Simulates touching the underlying container output buffer right before flush returns,
         * recording a recycled access if the container already recycled the stream.
         */
        void touchAfterFlush() {
            if (recycled.get()) {
                recycledAccesses.incrementAndGet();
            }
        }

        /**
         * Invokes {@link WriteListener#onWritePossible()}.
         */
        void fireWritePossible() {
            try {
                listener.onWritePossible();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        /** Returns whether non-blocking writes can proceed immediately. @return whether writable */
        @Override
        public boolean isReady() {
            java.util.function.BooleanSupplier hook = customIsReadyHook;
            if (hook != null) {
                return hook.getAsBoolean();
            }
            return ready;
        }

        /** Installs the write listener. @param writeListener listener */
        @Override
        public void setWriteListener(WriteListener writeListener) {
            this.listener = writeListener;
            installedFlag.set(true);
            Runnable hook = onSetWriteListenerHook;
            if (hook != null) {
                hook.run();
            }
        }

        /** Writes one byte. @param b byte */
        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        /** Records written bytes and optionally flips readiness false to test pause/resume. @param b buf @param off off @param len len */
        @Override
        public void write(byte[] b, int off, int len) {
            if (!ready) {
                throw new IllegalStateException("write() called while isReady() == false");
            }
            int count = writeCalls.incrementAndGet();
            written.write(b, off, len);
            int flipAt = flipUnreadyAfterWrites.get();
            if (flipAt > 0 && count >= flipAt) {
                ready = false;
            }
        }

        /** Records flush and executes optional stall hook. */
        @Override
        public void flush() {
            if (!ready) {
                throw new IllegalStateException("flush() called while isReady() == false");
            }
            flushCalls.incrementAndGet();
            Runnable hook = onFlushHook;
            if (hook != null) {
                hook.run();
            }
        }
    }
}
