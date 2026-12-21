package io.github.izuloom.korda.signalr.spring.internal;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.spi.BodyTooLargeException;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Servlet 6.1 non-blocking {@link Exchange} implementation owning async context lifecycle, single-listener
 * input/output readiness pumps, generation-fenced {@link #cancelRead()}, I/O-pool-serialized flushes, and
 * synchronous WebSocket upgrade versus pre-upgrade rejection handoff.
 */
public final class ServletExchange implements Exchange {

    /** Bounded per-write chunk size so output readiness transitions pause and resume cleanly at saved offsets. */
    private static final int WRITE_CHUNK_BYTES = 16_384;

    private static final ByteBuffer EMPTY_READ_ONLY = ByteBuffer.allocate(0).asReadOnlyBuffer();

    /** Mode of this exchange during its lifecycle. */
    enum Mode {
        /** Ordinary HTTP request already entered Servlet async mode before {@code SignalRServer.handle}. */
        HTTP_ASYNC,
        /** Validated WebSocket upgrade awaiting synchronous {@code start} or {@code upgrade} on the request thread. */
        WS_PENDING,
        /** Accepted WebSocket upgrade handed off to the native Jakarta WebSocket container. */
        WS_UPGRADED
    }

    private final TransportRequest transportRequest;
    private final String approvedOrigin;
    private final SignalRSecurity security;
    private final ExecutorService ioExecutor;
    private final ScheduledExecutorService scheduler;
    private final Thread requestThread;
    private final Consumer<Runnable> registerAbortable;
    private final Consumer<Runnable> unregisterAbortable;
    private final int writeChunkSize;

    /** Outermost per-exchange lock serializing Servlet container accesses and fencing container recycle callbacks. */
    private final ReentrantLock servletAccessLock = new ReentrantLock();
    private final Object lifecycleLock = new Object();
    private HttpServletRequest request;
    private HttpServletResponse response;
    private AsyncContext asyncContext;
    private Mode mode;
    private boolean responseStarted;
    private volatile boolean aborted;
    private int activeServletCalls;
    private boolean handleCompleted;
    private final AtomicBoolean asyncCompleted = new AtomicBoolean(false);
    private final AtomicBoolean terminalHookRemoved = new AtomicBoolean(false);
    private final CompletableFuture<Void> disconnectedFuture = new CompletableFuture<>();
    private final Runnable abortHook = this::abort;
    private Runnable socketAbort;

    // Input state guarded by readLock
    private final Object readLock = new Object();
    private boolean readStarted;
    private boolean readCancelled;
    private boolean readTerminal;
    private boolean inReadCallback;
    private long readGeneration;
    private int readLimit;
    private long declaredContentLength = -1L;
    private ByteArrayOutputStream readBuffer;
    private CompletableFuture<ByteBuffer> readFuture;

    // Output state guarded by writeLock
    private final Object writeLock = new Object();
    private ServletOutputStream outputStream;
    private final ArrayDeque<PendingWrite> writeQueue = new ArrayDeque<>();
    private boolean writeListenerInstalled;
    private boolean waitingForWritePossible;
    private boolean writePossibleFired;
    private boolean draining;
    private boolean drainAgain;
    private boolean flushInFlight;
    private boolean writeClosed;
    private boolean completeAfterDrain;

    /**
     * Creates a Servlet exchange for an ordinary HTTP request (entering async mode immediately with timeout 0 and
     * registering {@link AsyncListener} before returning) or for a pending WebSocket upgrade (without entering
     * Servlet async mode).
     *
     * @param servletRequest incoming Servlet request
     * @param servletResponse incoming Servlet response
     * @param transportRequest immutable sanitized transport request snapshot
     * @param approvedOrigin canonical approved {@code Origin} header value, or {@code null} if absent
     * @param security configured browser security policy
     * @param ioExecutor bounded blocking I/O executor for explicit flushes and socket close
     * @param scheduler bounded scheduler for socket close grace
     * @param registerAbortable callback registering this exchange for shutdown tracking
     * @param unregisterAbortable callback unregistering this exchange upon completion
     * @param writeChunkSize positive chunk size for non-blocking output pumping
     */
    ServletExchange(
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse,
            TransportRequest transportRequest,
            String approvedOrigin,
            SignalRSecurity security,
            ExecutorService ioExecutor,
            ScheduledExecutorService scheduler,
            Consumer<Runnable> registerAbortable,
            Consumer<Runnable> unregisterAbortable,
            int writeChunkSize) {
        this.request = Objects.requireNonNull(servletRequest, "servletRequest");
        this.response = Objects.requireNonNull(servletResponse, "servletResponse");
        this.transportRequest = Objects.requireNonNull(transportRequest, "transportRequest");
        this.approvedOrigin = approvedOrigin;
        this.security = Objects.requireNonNull(security, "security");
        this.ioExecutor = Objects.requireNonNull(ioExecutor, "ioExecutor");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.requestThread = Thread.currentThread();
        this.registerAbortable = registerAbortable;
        this.unregisterAbortable = unregisterAbortable;
        this.writeChunkSize = writeChunkSize > 0 ? writeChunkSize : WRITE_CHUNK_BYTES;

        if (transportRequest.webSocketUpgrade()) {
            this.mode = Mode.WS_PENDING;
        } else {
            this.mode = Mode.HTTP_ASYNC;
            enterAsyncMode(servletRequest, servletResponse);
        }
    }

    /**
     * Creates a Servlet exchange with the default bounded output chunk size.
     *
     * @param servletRequest incoming Servlet request
     * @param servletResponse incoming Servlet response
     * @param transportRequest immutable sanitized transport request snapshot
     * @param approvedOrigin canonical approved {@code Origin}, or {@code null} if absent
     * @param security configured browser security policy
     * @param ioExecutor bounded blocking I/O executor
     * @param scheduler bounded scheduler
     * @param registerAbortable runtime shutdown tracker registration callback
     * @param unregisterAbortable runtime shutdown tracker removal callback
     */
    public ServletExchange(
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse,
            TransportRequest transportRequest,
            String approvedOrigin,
            SignalRSecurity security,
            ExecutorService ioExecutor,
            ScheduledExecutorService scheduler,
            Consumer<Runnable> registerAbortable,
            Consumer<Runnable> unregisterAbortable) {
        this(
                servletRequest,
                servletResponse,
                transportRequest,
                approvedOrigin,
                security,
                ioExecutor,
                scheduler,
                registerAbortable,
                unregisterAbortable,
                WRITE_CHUNK_BYTES);
    }

    /**
     * Enters Servlet 6.1 async mode once with timeout {@code 0}, registers the {@link AsyncListener} (including
     * re-registration on {@link AsyncListener#onStartAsync}), and tracks this exchange for runtime shutdown.
     *
     * @param req active Servlet request
     * @param resp active Servlet response
     */
    private void enterAsyncMode(HttpServletRequest req, HttpServletResponse resp) {
        AsyncContext ctx = req.startAsync(req, resp);
        ctx.setTimeout(0L);
        ExchangeAsyncListener asyncListener = new ExchangeAsyncListener();
        ctx.addListener(asyncListener);
        this.asyncContext = ctx;
        if (registerAbortable != null) {
            registerAbortable.accept(abortHook);
        }
    }

    /**
     * Returns the immutable sanitized transport request snapshot.
     *
     * @return non-null request snapshot
     */
    @Override
    public TransportRequest request() {
        return transportRequest;
    }

    /**
     * Reads the complete HTTP request body once prior to response output, rejecting compressed bodies, ambiguous
     * framing, and declared or actual lengths exceeding {@code limit} with {@link BodyTooLargeException} before
     * exposing any bytes.
     *
     * @param limit positive maximum body byte count
     * @return observation-only completion stage yielding a read-only buffer at position zero
     * @throws IllegalArgumentException if {@code limit <= 0}
     * @throws IllegalStateException if a read, response, or WebSocket upgrade has already started
     */
    @Override
    public CompletionStage<ByteBuffer> readBody(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }

        servletAccessLock.lock();
        HttpServletRequest req;
        boolean retained = false;
        boolean lockReleased = false;
        try {
            synchronized (lifecycleLock) {
                if (mode != Mode.HTTP_ASYNC || responseStarted) {
                    throw new IllegalStateException("Cannot read body after response start or WebSocket upgrade");
                }
                req = request;
                if (aborted || asyncCompleted.get() || req == null) {
                    return CompletableFuture.failedStage(new IOException("Exchange is no longer open"));
                }
                activeServletCalls++;
                retained = true;
            }
            ReadSetup setup = prepareRead(req, limit);
            if (setup.input() != null) {
                // Release servletAccessLock BEFORE setReadListener(): Tomcat invokes DISPATCH_EXECUTE
                // (acquiring SocketWrapperBase.getLock()), which must stay outside servletAccessLock.
                servletAccessLock.unlock();
                lockReleased = true;
                if (!aborted && !asyncCompleted.get()) {
                    try {
                        setup.input().setReadListener(new ExchangeReadListener(setup.input(), setup.generation()));
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError vmError) {
                            throw vmError;
                        }
                        failReadGeneration(setup.generation(), t);
                    }
                }
            }
            return setup.stage();
        } finally {
            if (lockReleased) {
                releaseCompletionClaim();
            } else if (retained) {
                releaseServletCall();
            } else {
                servletAccessLock.unlock();
            }
        }
    }

    /**
     * Registers one read generation and validates request framing under {@link #servletAccessLock}, returning the
     * {@link ServletInputStream} when a {@link ReadListener} must be attached after releasing the lock.
     *
     * @param req active Servlet request
     * @param limit maximum accepted body length
     * @return read setup pairing the observation stage with any input stream awaiting listener registration
     * @throws IllegalStateException if the request was already read
     */
    private ReadSetup prepareRead(HttpServletRequest req, int limit) {
        long myGen;
        CompletableFuture<ByteBuffer> future;
        synchronized (readLock) {
            if (readStarted) {
                throw new IllegalStateException("readBody has already been called");
            }
            readStarted = true;
            if (aborted || asyncCompleted.get()) {
                return new ReadSetup(CompletableFuture.failedStage(new IOException("Exchange is no longer open")), null, 0L);
            }
            if (readCancelled) {
                readTerminal = true;
                return new ReadSetup(
                        CompletableFuture.failedStage(new CancellationException("Read already cancelled")), null, 0L);
            }
            myGen = ++readGeneration;
            readLimit = limit;
            future = new CompletableFuture<>();
            readFuture = future;
        }

        // Validate Content-Encoding (reject compressed bodies)
        List<String> contentEncodings = RequestValidator.headerValues(req, "Content-Encoding");
        if (!contentEncodings.isEmpty()) {
            if (contentEncodings.size() > 1 || !"identity".equalsIgnoreCase(contentEncodings.getFirst().trim())) {
                failReadGeneration(myGen, new IOException("Compressed Content-Encoding is not supported"));
                return new ReadSetup(future.minimalCompletionStage(), null, myGen);
            }
        }

        // Validate framing (reject ambiguous Content-Length / Transfer-Encoding combinations)
        List<String> transferEncodings = RequestValidator.headerValues(req, "Transfer-Encoding");
        List<String> contentLengths = RequestValidator.headerValues(req, "Content-Length");
        if (contentLengths.size() > 1) {
            failReadGeneration(myGen, new IOException("Multiple Content-Length headers are not allowed"));
            return new ReadSetup(future.minimalCompletionStage(), null, myGen);
        }
        if (!transferEncodings.isEmpty() && !contentLengths.isEmpty()) {
            failReadGeneration(myGen, new IOException("Ambiguous Transfer-Encoding and Content-Length"));
            return new ReadSetup(future.minimalCompletionStage(), null, myGen);
        }
        if (!transferEncodings.isEmpty()) {
            if (transferEncodings.size() > 1 || !"chunked".equalsIgnoreCase(transferEncodings.getFirst().trim())) {
                failReadGeneration(myGen, new IOException("Unsupported Transfer-Encoding"));
                return new ReadSetup(future.minimalCompletionStage(), null, myGen);
            }
        }

        long parsedLength = -1L;
        if (contentLengths.size() == 1) {
            String rawLen = contentLengths.getFirst().trim();
            parsedLength = parseNonNegativeLong(rawLen);
            if (parsedLength < 0L) {
                failReadGeneration(myGen, new IOException("Invalid Content-Length header"));
                return new ReadSetup(future.minimalCompletionStage(), null, myGen);
            }
        } else if (transferEncodings.isEmpty()) {
            long servletLen = req.getContentLengthLong();
            if (servletLen >= 0L) {
                parsedLength = servletLen;
            }
        }

        if (parsedLength > limit) {
            failReadGeneration(myGen, new BodyTooLargeException());
            return new ReadSetup(future.minimalCompletionStage(), null, myGen);
        }

        synchronized (readLock) {
            if (readGeneration != myGen || readCancelled || readTerminal) {
                return new ReadSetup(future.minimalCompletionStage(), null, myGen);
            }
            declaredContentLength = parsedLength;
        }

        if (parsedLength == 0L && transferEncodings.isEmpty()) {
            completeReadGeneration(myGen, EMPTY_READ_ONLY);
            return new ReadSetup(future.minimalCompletionStage(), null, myGen);
        }

        synchronized (readLock) {
            if (readGeneration != myGen || readCancelled || readTerminal) {
                return new ReadSetup(future.minimalCompletionStage(), null, myGen);
            }
            int initialCap = parsedLength > 0L ? (int) Math.min(parsedLength, 8_192L) : 1_024;
            readBuffer = new ByteArrayOutputStream(initialCap);
        }

        try {
            ServletInputStream input = req.getInputStream();
            return new ReadSetup(future.minimalCompletionStage(), input, myGen);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            failReadGeneration(myGen, t);
            return new ReadSetup(future.minimalCompletionStage(), null, myGen);
        }
    }

    /**
     * Atomically retires the active read generation before failing any pending {@link #readBody(int)} stage with
     * {@link CancellationException}, fences all late read/EOF/error callbacks, releases owned input buffers, and
     * leaves HTTP output completely open and writable without completing {@link AsyncContext} or signalling
     * {@link #disconnected()}.
     */
    @Override
    public void cancelRead() {
        CompletableFuture<ByteBuffer> toFail;
        synchronized (readLock) {
            if (readCancelled) {
                return;
            }
            readCancelled = true;
            readGeneration++;
            if (!inReadCallback) {
                readBuffer = null;
            }
            if (!readTerminal && readFuture != null) {
                readTerminal = true;
                toFail = readFuture;
            } else {
                toFail = null;
            }
        }
        if (toFail != null) {
            toFail.completeExceptionally(new CancellationException("HTTP body read cancelled"));
        }
    }

    /**
     * Starts the HTTP response once with the specified status code and headers via
     * {@link HttpServletResponse#setStatus(int)} (never container HTML error pages), preserving any engine-supplied
     * {@code Cache-Control} header or defaulting to {@code Cache-Control: no-store}. For a pre-upgrade WebSocket
     * refusal, enters Servlet async mode synchronously on the original request thread without installing a
     * {@link WriteListener}.
     *
     * @param status HTTP status code
     * @param headers immutable response headers
     * @return observation-only completion stage accepting the headers or failing if the container already committed
     */
    @Override
    public CompletionStage<Void> start(int status, Map<String, String> headers) {
        Objects.requireNonNull(headers, "headers");
        servletAccessLock.lock();
        HttpServletRequest req;
        HttpServletResponse resp;
        boolean retained = false;
        try {
            synchronized (lifecycleLock) {
                if (mode == Mode.WS_UPGRADED) {
                    throw new IllegalStateException("Cannot start HTTP response after WebSocket upgrade");
                }
                if (responseStarted) {
                    throw new IllegalStateException("HTTP response has already started");
                }
                if (aborted || asyncCompleted.get() || response == null) {
                    return CompletableFuture.failedStage(new IOException("Exchange is closed"));
                }
                if (mode == Mode.WS_PENDING) {
                    if (Thread.currentThread() != requestThread) {
                        throw new IllegalStateException("WebSocket pre-upgrade rejection must run on the request thread");
                    }
                    req = request;
                    resp = response;
                    mode = Mode.HTTP_ASYNC;
                    enterAsyncMode(req, resp);
                } else {
                    resp = response;
                }
                responseStarted = true;
                activeServletCalls++;
                retained = true;
            }

            try {
                if (resp.isCommitted()) {
                    IOException committed = new IOException("Servlet response already committed");
                    abort(committed);
                    return CompletableFuture.failedStage(committed);
                }
                resp.setStatus(status);
                boolean hasCacheControl = false;
                String existingVary = null;
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    String name = entry.getKey();
                    String value = entry.getValue();
                    if (name == null || value == null) {
                        continue;
                    }
                    if (name.equalsIgnoreCase("Cache-Control")) {
                        hasCacheControl = true;
                    }
                    if (name.equalsIgnoreCase("Vary")) {
                        existingVary = value;
                    }
                    if (name.equalsIgnoreCase("Content-Length")) {
                        if (status != 204) {
                            resp.setContentLengthLong(Long.parseLong(value));
                        }
                    } else {
                        resp.setHeader(name, value);
                    }
                }
                if (!hasCacheControl) {
                    resp.setHeader("Cache-Control", "no-store");
                }
                if (approvedOrigin != null) {
                    resp.setHeader("Access-Control-Allow-Origin", approvedOrigin);
                    if (existingVary == null || existingVary.isBlank()) {
                        resp.setHeader("Vary", "Origin");
                    } else if (!existingVary.toLowerCase(java.util.Locale.ROOT).contains("origin")) {
                        resp.setHeader("Vary", existingVary + ", Origin");
                    }
                    if (security.allowCredentials()) {
                        resp.setHeader("Access-Control-Allow-Credentials", "true");
                    }
                }
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                return CompletableFuture.failedStage(failure);
            }
            return CompletableFuture.completedStage(null);
        } finally {
            if (retained) {
                releaseServletCall();
            } else {
                servletAccessLock.unlock();
            }
        }
    }

    /**
     * Writes an ordered slice of bytes after {@link #start(int, Map)}, installing a single {@link WriteListener} on
     * first use, respecting {@link ServletOutputStream#isReady()} boundaries with saved offsets, and serializing
     * explicit flushes on the bounded I/O executor.
     *
     * @param bytes borrowed buffer whose remaining bytes are copied without mutating position
     * @param flush {@code true} to flush the response stream even when {@code bytes} has zero remaining bytes
     * @return observation-only completion stage settling after write acceptance and any requested flush
     */
    @Override
    public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
        Objects.requireNonNull(bytes, "bytes");

        HttpServletResponse resp;
        synchronized (lifecycleLock) {
            if (mode != Mode.HTTP_ASYNC || !responseStarted) {
                throw new IllegalStateException("Response must be started before write");
            }
            if (aborted || asyncCompleted.get() || response == null) {
                return CompletableFuture.failedStage(new IOException("Exchange is closed"));
            }
            resp = response;
        }

        ByteBuffer dup = bytes.duplicate();
        int len = dup.remaining();
        if (len == 0 && !flush) {
            return CompletableFuture.completedStage(null);
        }
        byte[] copy = new byte[len];
        if (len > 0) {
            dup.get(copy);
        }

        PendingWrite item = new PendingWrite(copy, flush);
        boolean installListener = false;
        boolean scheduleDrain = false;
        synchronized (writeLock) {
            if (writeClosed || aborted || asyncCompleted.get()) {
                return CompletableFuture.failedStage(new IOException("Exchange output is closed"));
            }
            writeQueue.addLast(item);
            if (!writeListenerInstalled) {
                writeListenerInstalled = true;
                waitingForWritePossible = true;
                installListener = true;
            } else if (waitingForWritePossible) {
                // Container will invoke onWritePossible() when ready.
            } else if (draining || flushInFlight) {
                drainAgain = true;
            } else {
                draining = true;
                scheduleDrain = true;
            }
        }

        if (installListener) {
            if (!retainServletCall()) {
                return item.future.minimalCompletionStage();
            }
            boolean lockReleased = false;
            try {
                ServletOutputStream out = resp.getOutputStream();
                synchronized (writeLock) {
                    outputStream = out;
                }
                // Release servletAccessLock BEFORE setWriteListener(): Tomcat invokes DISPATCH_EXECUTE
                // (acquiring SocketWrapperBase.getLock()), which must stay outside servletAccessLock.
                servletAccessLock.unlock();
                lockReleased = true;
                if (!aborted && !asyncCompleted.get()) {
                    out.setWriteListener(new ExchangeWriteListener());
                }
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                abort(failure);
            } finally {
                if (lockReleased) {
                    releaseCompletionClaim();
                } else {
                    releaseServletCall();
                }
            }
        } else if (scheduleDrain) {
            try {
                ioExecutor.execute(this::drainOutput);
            } catch (RejectedExecutionException rejected) {
                abort(rejected);
            }
        }
        return item.future.minimalCompletionStage();
    }

    /**
     * Performs a synchronous Jakarta WebSocket HTTP/1.1 upgrade on the original Servlet request thread, excluding
     * all further Servlet HTTP operations on this exchange.
     *
     * @param listener server-supplied socket listener
     * @return observation-only completion stage yielding the active {@link SocketWriter}
     */
    @Override
    public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
        Objects.requireNonNull(listener, "listener");
        HttpServletRequest req;
        HttpServletResponse resp;
        synchronized (lifecycleLock) {
            if (mode != Mode.WS_PENDING) {
                throw new IllegalStateException("upgrade() is only valid for an undecided WebSocket request");
            }
            if (Thread.currentThread() != requestThread) {
                throw new IllegalStateException("upgrade() must be called synchronously on the request thread");
            }
            req = request;
            resp = response;
            mode = Mode.WS_UPGRADED;
        }
        return JakartaUpgradeBridge.upgrade(
                req,
                resp,
                transportRequest.path(),
                listener,
                approvedOrigin,
                security,
                ioExecutor,
                scheduler,
                this::registerSocketAbort,
                ignored -> removeAbortHookOnce());
    }

    /**
     * Routes runtime shutdown and core cancellation through the same abort hook. If cancellation won before
     * the container opened the socket, retire the late socket immediately outside the lifecycle lock.
     *
     * @param hook native writer cancellation callback for this physical socket
     */
    private void registerSocketAbort(Runnable hook) {
        synchronized (lifecycleLock) {
            if (!aborted && !terminalHookRemoved.get()) {
                socketAbort = hook;
                if (registerAbortable != null) {
                    registerAbortable.accept(abortHook);
                }
                return;
            }
        }
        hook.run();
    }

    /**
     * Returns an observation-only stage completing normally when peer disconnection or exchange abort occurs.
     *
     * @return disconnect observation stage
     */
    @Override
    public CompletionStage<Void> disconnected() {
        return disconnectedFuture.minimalCompletionStage();
    }

    /**
     * Idempotently aborts this exchange, failing pending stages and signalling {@link #disconnected()}.
     * An upgraded exchange delegates cancellation to its native writer outside the lifecycle lock.
     */
    @Override
    public void abort() {
        abort(new IOException("Exchange aborted"));
    }

    /**
     * Claims the terminal transition before a failed stage can reenter the engine. On I/O pool rejection,
     * discard buffered output and select an empty 503 while the Servlet response is still mutable.
     *
     * @param failure cause for outstanding I/O operations
     */
    private void abort(Throwable failure) {
        Runnable cancelSocket;
        if (failure instanceof RejectedExecutionException) {
            servletAccessLock.lock();
            try {
                HttpServletResponse resp;
                synchronized (lifecycleLock) {
                    if (aborted || asyncCompleted.get()) {
                        return;
                    }
                    aborted = true;
                    cancelSocket = socketAbort;
                    resp = response;
                }
                if (resp != null) {
                    try {
                        if (!resp.isCommitted()) {
                            resp.resetBuffer();
                            writeSynchronousError(resp, 503, approvedOrigin, security);
                        }
                    } catch (IllegalStateException ignored) {
                        // A concurrent container commit won. Preserve its status and finish aborting below.
                    }
                }
            } finally {
                servletAccessLock.unlock();
            }
        } else {
            synchronized (lifecycleLock) {
                if (aborted || asyncCompleted.get()) {
                    return;
                }
                aborted = true;
                cancelSocket = socketAbort;
            }
        }
        if (cancelSocket != null) {
            try {
                cancelSocket.run();
            } finally {
                disconnectedFuture.complete(null);
                removeAbortHookOnce();
            }
            return;
        }
        failPendingReadOnAbort(failure);
        failPendingWrites(failure);
        disconnectedFuture.complete(null);
        completeAsyncOnce();
    }

    /**
     * Called synchronously on the Servlet request thread immediately after {@code SignalRServer.handle(this)} returns
     * for a WebSocket upgrade request to ensure no request is ever left undecided or falls through as empty 200.
     *
     * @param handleStage stage returned by {@code SignalRServer.handle(this)}
     * @param syncFailure non-null if {@code SignalRServer.handle(this)} threw synchronously
     */
    void finishWebSocketDispatchOnRequestThread(CompletionStage<Void> handleStage, Throwable syncFailure) {
        Mode currentMode;
        HttpServletResponse resp;
        synchronized (lifecycleLock) {
            currentMode = mode;
            resp = response;
        }

        if (currentMode == Mode.HTTP_ASYNC) {
            if (syncFailure != null) {
                onHandleComplete(syncFailure);
            } else if (handleStage != null) {
                handleStage.whenComplete((ignored, err) -> onHandleComplete(err));
            } else {
                onHandleComplete(null);
            }
            return;
        }

        if (currentMode == Mode.WS_UPGRADED) {
            // If upgrade threw before 101 was committed and response is still uncommitted, write sanitized 500.
            if (syncFailure != null && resp != null && !resp.isCommitted()) {
                writeSynchronousError(resp, mapFailureStatus(syncFailure), approvedOrigin, security);
            }
            synchronized (lifecycleLock) {
                request = null;
                response = null;
            }
            return;
        }

        // Still WS_PENDING: engine returned without calling start() or upgrade() (e.g., shutdown DISCONNECTED).
        Throwable cause = syncFailure;
        if (cause == null && handleStage != null) {
            CompletableFuture<Void> cf = handleStage.toCompletableFuture();
            if (cf.isCompletedExceptionally()) {
                try {
                    cf.join();
                } catch (CompletionException ce) {
                    cause = ce.getCause();
                } catch (Throwable t) {
                    cause = t;
                }
            }
        }
        if (resp != null && !resp.isCommitted()) {
            writeSynchronousError(resp, mapFailureStatus(cause), approvedOrigin, security);
        }
        synchronized (lifecycleLock) {
            request = null;
            response = null;
        }
    }

    /**
     * Completes an async HTTP exchange once {@code SignalRServer.handle(this)} settles, emitting a 503/500 empty
     * response if the engine failed before response commitment or aborting if already committed.
     *
     * @param failure non-null if {@code SignalRServer.handle(this)} settled exceptionally
     */
    void onHandleComplete(Throwable failure) {
        boolean alreadyStarted;
        boolean alreadyAborted;
        HttpServletResponse resp;
        synchronized (lifecycleLock) {
            if (handleCompleted) {
                return;
            }
            handleCompleted = true;
            alreadyStarted = responseStarted;
            alreadyAborted = aborted;
            resp = response;
        }

        if (alreadyAborted || asyncCompleted.get()) {
            completeAsyncOnce();
            return;
        }

        if (failure != null) {
            if (!alreadyStarted && resp != null && retainServletCall()) {
                try {
                    if (!resp.isCommitted()) {
                        writeSynchronousError(resp, mapFailureStatus(failure), approvedOrigin, security);
                        completeAsyncOnce();
                    } else {
                        abort();
                    }
                } finally {
                    releaseServletCall();
                }
            } else {
                abort();
            }
            return;
        }

        // Complete once any in-flight write/flush finishes.
        boolean completeNow;
        synchronized (writeLock) {
            if (writeQueue.isEmpty() && !draining && !flushInFlight) {
                writeClosed = true;
                completeNow = true;
            } else {
                completeAfterDrain = true;
                completeNow = false;
            }
        }
        if (completeNow) {
            completeAsyncOnce();
        }
    }

    /**
     * Maps an uncommitted engine or executor failure to HTTP 503 (shutdown/overload/capacity rejection) or HTTP 500.
     *
     * @param failure failure thrown or returned asynchronously
     * @return HTTP status code (503 or 500)
     */
    private static int mapFailureStatus(Throwable failure) {
        Throwable unwrapped = unwrap(failure);
        if (unwrapped instanceof RejectedExecutionException) {
            return 503;
        }
        if (unwrapped instanceof HubFailure hf) {
            if (hf.code() == HubFailure.Code.OVERLOADED || hf.code() == HubFailure.Code.DISCONNECTED) {
                return 503;
            }
        }
        return 500;
    }

    /**
     * Writes a synchronous empty-body error response with {@code Cache-Control: no-store} and optional CORS headers.
     *
     * @param resp target Servlet response
     * @param status HTTP status code
     * @param approvedOrigin canonical approved origin or {@code null}
     * @param security browser security policy
     */
    static void writeSynchronousError(
            HttpServletResponse resp, int status, String approvedOrigin, SignalRSecurity security) {
        try {
            resp.setStatus(status);
            resp.setHeader("Cache-Control", "no-store");
            if (status != 204) {
                resp.setHeader("Content-Type", "text/plain");
                resp.setContentLengthLong(0L);
            }
            if (approvedOrigin != null) {
                resp.setHeader("Access-Control-Allow-Origin", approvedOrigin);
                resp.setHeader("Vary", "Origin");
                if (security != null && security.allowCredentials()) {
                    resp.setHeader("Access-Control-Allow-Credentials", "true");
                }
            }
        } catch (Throwable ignored) {
            // Response cannot be written
        }
    }

    /**
     * Acquires {@link #servletAccessLock} and retains the async context across a Servlet container operation.
     *
     * @return whether the caller acquired {@link #servletAccessLock}, may access the stream, and must call
     *     {@link #releaseServletCall()} in a {@code finally} block
     */
    private boolean retainServletCall() {
        servletAccessLock.lock();
        boolean retained;
        synchronized (lifecycleLock) {
            if (aborted || asyncCompleted.get()) {
                retained = false;
            } else {
                activeServletCalls++;
                retained = true;
            }
        }
        if (!retained) {
            servletAccessLock.unlock();
        }
        return retained;
    }

    /**
     * Releases one Servlet operation, finishing deferred async completion under {@link #servletAccessLock} before
     * unlocking so no waiting container recycle fence can return ahead of {@link AsyncContext#complete()}.
     */
    private void releaseServletCall() {
        try {
            boolean finishNow;
            synchronized (lifecycleLock) {
                finishNow = (--activeServletCalls == 0 && asyncCompleted.get());
            }
            if (finishNow) {
                finishAsyncContext();
            }
        } finally {
            servletAccessLock.unlock();
        }
    }

    /**
     * Releases a deferred async-completion claim whose {@link #servletAccessLock} was already dropped before a
     * container listener-registration call, completing the async context if this was the final active call.
     */
    private void releaseCompletionClaim() {
        boolean finishNow;
        synchronized (lifecycleLock) {
            finishNow = (--activeServletCalls == 0 && asyncCompleted.get());
        }
        if (finishNow) {
            finishAsyncContext();
        }
    }

    /** Retires the exchange immediately, deferring container recycling until outstanding Servlet calls return. */
    private void completeAsyncOnce() {
        synchronized (lifecycleLock) {
            if (!asyncCompleted.compareAndSet(false, true) || activeServletCalls != 0) {
                return;
            }
        }
        finishAsyncContext();
    }

    /** Clears retained references and completes the async context once under {@link #servletAccessLock}. */
    private void finishAsyncContext() {
        servletAccessLock.lock();
        try {
            AsyncContext ctx;
            synchronized (lifecycleLock) {
                ctx = asyncContext;
                asyncContext = null;
                request = null;
                response = null;
            }
            removeAbortHookOnce();
            if (ctx != null) {
                try {
                    ctx.complete();
                } catch (Throwable ignored) {
                    // Already completed by container
                }
            }
        } finally {
            servletAccessLock.unlock();
        }
    }

    /**
     * Waits for any in-flight Servlet container I/O on this exchange to release {@link #servletAccessLock}
     * before returning from a container terminal callback that immediately recycles the underlying processor.
     */
    private void fenceContainerRecycle() {
        servletAccessLock.lock();
        servletAccessLock.unlock();
    }

    /**
     * Removes this exchange from runtime shutdown tracking at most once.
     */
    private void removeAbortHookOnce() {
        if (!terminalHookRemoved.compareAndSet(false, true)) {
            return;
        }
        synchronized (lifecycleLock) {
            socketAbort = null;
        }
        if (unregisterAbortable != null) {
            unregisterAbortable.accept(abortHook);
        }
    }

    /**
     * Completes the read stage normally if {@code expectedGen} is still the active non-cancelled read generation.
     *
     * @param expectedGen read generation identifier
     * @param buffer immutable read-only body buffer
     */
    private void completeReadGeneration(long expectedGen, ByteBuffer buffer) {
        CompletableFuture<ByteBuffer> toComplete = null;
        synchronized (readLock) {
            if (readGeneration == expectedGen && !readCancelled && !readTerminal) {
                readTerminal = true;
                readBuffer = null;
                toComplete = readFuture;
            }
        }
        if (toComplete != null) {
            toComplete.complete(buffer);
        }
    }

    /**
     * Fails the read stage exceptionally if {@code expectedGen} is still the active non-cancelled read generation.
     *
     * @param expectedGen read generation identifier
     * @param failure read failure cause
     */
    private void failReadGeneration(long expectedGen, Throwable failure) {
        CompletableFuture<ByteBuffer> toFail = null;
        synchronized (readLock) {
            if (readGeneration == expectedGen && !readCancelled && !readTerminal) {
                readTerminal = true;
                readBuffer = null;
                toFail = readFuture;
            }
        }
        if (toFail != null) {
            toFail.completeExceptionally(failure);
        }
    }

    /**
     * Fails any pending non-terminal read stage when the entire exchange aborts.
     *
     * @param failure abort failure cause
     */
    private void failPendingReadOnAbort(Throwable failure) {
        CompletableFuture<ByteBuffer> toFail = null;
        synchronized (readLock) {
            readGeneration++;
            if (!inReadCallback) {
                readBuffer = null;
            }
            if (!readTerminal && readFuture != null) {
                readTerminal = true;
                toFail = readFuture;
            }
        }
        if (toFail != null) {
            toFail.completeExceptionally(failure);
        }
    }

    /**
     * Drains queued output chunks while {@link ServletOutputStream#isReady()} holds true, saving partial offsets
     * across non-ready boundaries and transferring the single output permit to {@link #ioExecutor} for explicit
     * flushes.
     */
    private void drainOutput() {
        FlushHandoff flushHandoff = null;
        if (retainServletCall()) {
            try {
                flushHandoff = pumpOutput();
            } finally {
                releaseServletCall();
            }
        }
        if (flushHandoff != null) {
            PendingWrite head = flushHandoff.head();
            ServletOutputStream out = flushHandoff.out();
            try {
                ioExecutor.execute(() -> runFlushOnIoPool(head, out));
            } catch (RejectedExecutionException rejected) {
                abort(rejected);
            }
        }
    }

    /**
     * Writes ready chunks under the sole output permit, returning any explicit flush handoff to execute on
     * {@link #ioExecutor} after {@link #servletAccessLock} is released.
     *
     * @return deferred flush handoff, or {@code null} when no I/O-pool flush is required
     */
    private FlushHandoff pumpOutput() {
        while (true) {
            PendingWrite head;
            ServletOutputStream out;
            boolean shouldCompleteAsync = false;
            synchronized (writeLock) {
                if (writeClosed || aborted || asyncCompleted.get()) {
                    draining = false;
                    return null;
                }
                drainAgain = false;
                writePossibleFired = false;
                head = writeQueue.peekFirst();
                out = outputStream;
                if (head == null) {
                    draining = false;
                    if (completeAfterDrain) {
                        writeClosed = true;
                        shouldCompleteAsync = true;
                    }
                }
            }
            if (shouldCompleteAsync) {
                completeAsyncOnce();
                return null;
            }
            if (head == null || out == null) {
                return null;
            }

            try {
                if (!out.isReady()) {
                    synchronized (writeLock) {
                        if (writeClosed || aborted || asyncCompleted.get()) {
                            draining = false;
                            return null;
                        }
                        if (writePossibleFired) {
                            writePossibleFired = false;
                            continue;
                        }
                        waitingForWritePossible = true;
                        draining = false;
                    }
                    return null;
                }

                if (aborted || asyncCompleted.get()) {
                    return null;
                }
                if (head.offset < head.data.length) {
                    int chunk = Math.min(head.data.length - head.offset, writeChunkSize);
                    out.write(head.data, head.offset, chunk);
                    head.offset += chunk;
                    if (head.offset < head.data.length) {
                        // Loop to re-check isReady() before writing the next chunk.
                        continue;
                    }
                    if (head.flush) {
                        // Loop to re-check isReady() before transferring to ioExecutor for flush().
                        continue;
                    }
                }

                if (head.flush) {
                    synchronized (writeLock) {
                        if (writeClosed || aborted || asyncCompleted.get()) {
                            draining = false;
                            return null;
                        }
                        flushInFlight = true;
                        draining = false;
                    }
                    return new FlushHandoff(head, out);
                }

                synchronized (writeLock) {
                    writeQueue.pollFirst();
                }
                head.future.complete(null);
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                abort(failure);
                return null;
            }
        }
    }

    /**
     * Executes an explicit {@link ServletOutputStream#flush()} on the bounded I/O executor while holding the sole
     * output permit, completing {@code head.future} only after the flush returns.
     *
     * @param head write entry requesting flush
     * @param out active Servlet output stream
     */
    private void runFlushOnIoPool(PendingWrite head, ServletOutputStream out) {
        if (!retainServletCall()) {
            return;
        }
        try {
            while (true) {
                synchronized (writeLock) {
                    if (writeClosed || aborted || asyncCompleted.get()) {
                        flushInFlight = false;
                        return;
                    }
                    writePossibleFired = false;
                }
                if (out.isReady()) {
                    break;
                }
                synchronized (writeLock) {
                    if (writeClosed || aborted || asyncCompleted.get()) {
                        flushInFlight = false;
                        return;
                    }
                    if (writePossibleFired) {
                        writePossibleFired = false;
                        continue;
                    }
                    flushInFlight = false;
                    waitingForWritePossible = true;
                }
                return;
            }
            if (aborted || asyncCompleted.get()) {
                return;
            }
            out.flush();
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            abort(failure);
            return;
        } finally {
            releaseServletCall();
        }

        boolean continueDraining = false;
        boolean completeNow = false;
        synchronized (writeLock) {
            writeQueue.pollFirst();
            flushInFlight = false;
            if (!writeClosed && !aborted && !asyncCompleted.get()) {
                if (!writeQueue.isEmpty() || drainAgain) {
                    draining = true;
                    continueDraining = true;
                } else if (completeAfterDrain) {
                    writeClosed = true;
                    completeNow = true;
                }
            }
        }

        head.future.complete(null);
        if (continueDraining) {
            drainOutput();
        } else if (completeNow) {
            completeAsyncOnce();
        }
    }

    /**
     * Fails and clears all currently queued write futures without touching Servlet streams.
     *
     * @param failure failure cause
     */
    private void failPendingWrites(Throwable failure) {
        List<PendingWrite> toFail;
        synchronized (writeLock) {
            writeClosed = true;
            draining = false;
            flushInFlight = false;
            waitingForWritePossible = false;
            writePossibleFired = false;
            toFail = List.copyOf(writeQueue);
            writeQueue.clear();
        }
        for (PendingWrite pending : toFail) {
            pending.future.completeExceptionally(failure);
        }
    }

    /**
     * Parses a strict non-negative ASCII decimal 64-bit integer, returning {@code -1} on invalid syntax or overflow.
     *
     * @param text trimmed header value
     * @return non-negative long, or {@code -1} if invalid
     */
    private static long parseNonNegativeLong(String text) {
        if (text == null || text.isEmpty()) {
            return -1L;
        }
        long value = 0L;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
            int digit = c - '0';
            if (value > (Long.MAX_VALUE - digit) / 10L) {
                return -1L;
            }
            value = value * 10L + digit;
        }
        return value;
    }

    /**
     * Unwraps nested {@link CompletionException} wrappers to expose the underlying failure cause.
     *
     * @param failure throwable to unwrap
     * @return unwrapped cause
     */
    private static Throwable unwrap(Throwable failure) {
        Throwable cur = failure;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Servlet {@link AsyncListener} handling completion, timeout, container errors, and {@code onStartAsync}
     * re-registration through a single atomic terminal transition.
     */
    private final class ExchangeAsyncListener implements AsyncListener {

        /** Creates an async lifecycle listener bound to this exchange. */
        private ExchangeAsyncListener() {
        }

        /**
         * Retires the completed context before waiting for in-flight Servlet calls to finish. Signals
         * {@link #disconnected()} on unexpected completion and fences request and response recycling.
         *
         * @param event container async event
         */
        @Override
        public void onComplete(AsyncEvent event) {
            boolean unexpected;
            synchronized (lifecycleLock) {
                unexpected = !asyncCompleted.getAndSet(true) && !aborted;
                // The last in-flight call may run finishAsyncContext() while this callback waits for the I/O lock.
                // It must not call complete() again on a context the container has already completed.
                asyncContext = null;
            }
            if (unexpected) {
                IOException closed = new IOException("Servlet async context completed prematurely");
                failPendingReadOnAbort(closed);
                failPendingWrites(closed);
                disconnectedFuture.complete(null);
            }
            servletAccessLock.lock();
            try {
                synchronized (lifecycleLock) {
                    request = null;
                    response = null;
                }
            } finally {
                servletAccessLock.unlock();
            }
            removeAbortHookOnce();
        }

        /**
         * Handles unexpected container async timeouts by aborting the exchange once and fencing container recycle.
         *
         * @param event container async event
         */
        @Override
        public void onTimeout(AsyncEvent event) {
            abort();
            fenceContainerRecycle();
        }

        /**
         * Handles container async errors by failing pending operations, aborting once, and fencing container recycle.
         *
         * @param event container async event
         */
        @Override
        public void onError(AsyncEvent event) {
            Throwable err = event != null && event.getThrowable() != null
                    ? event.getThrowable()
                    : new IOException("Servlet async error");
            abort(err);
            fenceContainerRecycle();
        }

        /**
         * Re-registers this listener if the container starts a new async cycle on the same request.
         *
         * @param event container async event carrying the new {@link AsyncContext}
         */
        @Override
        public void onStartAsync(AsyncEvent event) {
            if (event != null && event.getAsyncContext() != null) {
                AsyncContext next = event.getAsyncContext();
                servletAccessLock.lock();
                try {
                    synchronized (lifecycleLock) {
                        if (!aborted && !asyncCompleted.get()) {
                            asyncContext = next;
                            next.setTimeout(0L);
                            next.addListener(this);
                        }
                    }
                } finally {
                    servletAccessLock.unlock();
                }
            }
        }
    }

    /**
     * Single generation-fenced Servlet {@link ReadListener} enforcing {@link ServletInputStream#isReady()} bounds,
     * declared and actual byte limits, and buffer release on cancellation or completion.
     */
    private final class ExchangeReadListener implements ReadListener {

        private final ServletInputStream input;
        private final long generation;

        /**
         * Creates a read listener bound to a specific read generation.
         *
         * @param input non-blocking Servlet input stream
         * @param generation active read generation identifier
         */
        private ExchangeReadListener(ServletInputStream input, long generation) {
            this.input = input;
            this.generation = generation;
        }

        /**
         * Reads available bytes strictly while {@link ServletInputStream#isReady()} returns {@code true}, stopping
         * immediately at each false readiness boundary and rejecting bodies over {@code readLimit} with
         * {@link BodyTooLargeException} before exposing any prefix.
         */
        @Override
        public void onDataAvailable() {
            if (!retainServletCall()) {
                return;
            }
            try {
                readAvailable();
            } finally {
                releaseServletCall();
            }
        }

        /** Reads available bytes while the current generation owns an active Servlet input operation. */
        private void readAvailable() {
            int limit;
            long expectedLength;
            synchronized (readLock) {
                if (readGeneration != generation || readCancelled || readTerminal || readBuffer == null) {
                    return;
                }
                inReadCallback = true;
                limit = readLimit;
                expectedLength = declaredContentLength;
            }

            Throwable failure = null;
            byte[] scratch = new byte[Math.min(8_192, limit + 1)];
            try {
                while (true) {
                    synchronized (readLock) {
                        if (readGeneration != generation || readCancelled || readTerminal || readBuffer == null) {
                            return;
                        }
                    }
                    if (!input.isReady()) {
                        return;
                    }
                    synchronized (readLock) {
                        if (readGeneration != generation || readCancelled || readTerminal
                                || aborted || asyncCompleted.get()) {
                            return;
                        }
                    }
                    int read = input.read(scratch);
                    if (read == -1) {
                        return;
                    }
                    if (read > 0) {
                        synchronized (readLock) {
                            if (readGeneration != generation || readCancelled || readTerminal || readBuffer == null) {
                                return;
                            }
                            long newSize = (long) readBuffer.size() + read;
                            if (newSize > limit) {
                                failure = new BodyTooLargeException();
                                break;
                            }
                            if (expectedLength >= 0L && newSize > expectedLength) {
                                failure = new IOException("Request body exceeded declared Content-Length");
                                break;
                            }
                            readBuffer.write(scratch, 0, read);
                        }
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                failure = t;
            } finally {
                synchronized (readLock) {
                    inReadCallback = false;
                    if (readCancelled || readTerminal || readGeneration != generation) {
                        readBuffer = null;
                    }
                }
            }

            if (failure != null) {
                failReadGeneration(generation, failure);
            }
        }

        /**
         * Completes the read stage with the immutable accumulated body buffer if this read generation is still live
         * and matches any declared {@code Content-Length}.
         */
        @Override
        public void onAllDataRead() {
            byte[] data;
            Throwable truncated = null;
            synchronized (readLock) {
                if (readGeneration != generation || readCancelled || readTerminal || readBuffer == null) {
                    return;
                }
                if (declaredContentLength >= 0L && readBuffer.size() != declaredContentLength) {
                    truncated = new IOException("Truncated request body");
                    data = null;
                } else {
                    data = readBuffer.toByteArray();
                }
                readBuffer = null;
            }
            if (truncated != null) {
                failReadGeneration(generation, truncated);
            } else {
                completeReadGeneration(generation, ByteBuffer.wrap(data).asReadOnlyBuffer());
            }
        }

        /**
         * Propagates an input stream error to the read stage if still active and fences container recycle.
         *
         * @param t container read error
         */
        @Override
        public void onError(Throwable t) {
            Throwable err = t != null ? t : new IOException("Servlet input stream error");
            failReadGeneration(generation, err);
            fenceContainerRecycle();
        }
    }

    /**
     * Single Servlet {@link WriteListener} resuming output pumping when the container reports write readiness.
     */
    private final class ExchangeWriteListener implements WriteListener {

        /** Creates a write listener bound to this exchange. */
        private ExchangeWriteListener() {
        }

        /**
         * Resumes draining queued output or pending flushes when the Servlet stream becomes writable.
         */
        @Override
        public void onWritePossible() {
            boolean shouldDrain = false;
            synchronized (writeLock) {
                if (writeClosed || aborted || asyncCompleted.get()) {
                    return;
                }
                waitingForWritePossible = false;
                if (draining || flushInFlight) {
                    writePossibleFired = true;
                    drainAgain = true;
                    return;
                }
                draining = true;
                shouldDrain = true;
            }
            if (shouldDrain) {
                drainOutput();
            }
        }

        /**
         * Fails pending writes, aborts the exchange, and fences container recycle on an output error.
         *
         * @param t container write error
         */
        @Override
        public void onError(Throwable t) {
            Throwable err = t != null ? t : new IOException("Servlet output stream error");
            abort(err);
            fenceContainerRecycle();
        }
    }

    /**
     * Deferred flush handoff returned by {@link #pumpOutput()} so {@link #drainOutput()} submits
     * {@link #runFlushOnIoPool(PendingWrite, ServletOutputStream)} after releasing {@link #servletAccessLock}.
     *
     * @param head queued write requiring an explicit flush
     * @param out active Servlet output stream
     */
    private record FlushHandoff(PendingWrite head, ServletOutputStream out) {
    }

    /**
     * Setup result produced by {@link #prepareRead(HttpServletRequest, int)} so {@link #readBody(int)} attaches
     * {@link ExchangeReadListener} only after releasing {@link #servletAccessLock}.
     *
     * @param stage observation-only read completion stage
     * @param input non-null input stream when a {@link ReadListener} must be attached, or {@code null} otherwise
     * @param generation active read generation identifier
     */
    private record ReadSetup(CompletionStage<ByteBuffer> stage, ServletInputStream input, long generation) {
    }

    /**
     * Mutable queued output write tracking its copied byte slice, saved progress offset, flush flag, and stage.
     */
    private static final class PendingWrite {

        final byte[] data;
        int offset;
        final boolean flush;
        final CompletableFuture<Void> future = new CompletableFuture<>();

        /**
         * Creates a queued write entry.
         *
         * @param data copied immutable byte payload
         * @param flush whether an explicit flush is required after writing all bytes
         */
        private PendingWrite(byte[] data, boolean flush) {
            this.data = data;
            this.flush = flush;
        }
    }
}
