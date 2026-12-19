package io.github.izuloom.korda.signalr.spring.internal;

import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Native Jakarta WebSocket 2.2 upgrade bridge and serialized per-socket writer. This class and its nested types are
 * the sole declarations in {@code signalr-spring} permitted to reference {@code jakarta.websocket.*}.
 */
final class JakartaUpgrade {

    private static final long SEND_TIMEOUT_MILLIS = 10_000L;
    private static final long CLOSE_GRACE_MILLIS = 5_000L;
    private static final int MAX_CLOSE_REASON_UTF8_BYTES = 123;
    private static final AtomicLong EPOCH_SEQUENCE = new AtomicLong(0L);

    /** Prevents instantiation of this static upgrade helper. */
    private JakartaUpgrade() {
    }

    /**
     * Performs a synchronous Jakarta WebSocket HTTP/1.1 upgrade on the calling Servlet request thread using a
     * per-request {@link ServerEndpointConfig} and private {@link ServerEndpointConfig.Configurator} that rechecks
     * the approved origin and declines all extensions and subprotocols.
     *
     * @param request incoming Servlet request
     * @param response incoming Servlet response
     * @param canonicalPath canonical hub route path {@code P}
     * @param listener server-supplied socket listener
     * @param approvedOrigin canonical approved browser origin, or {@code null} when absent
     * @param security configured browser security policy
     * @param ioExecutor bounded blocking I/O executor for close handshakes
     * @param scheduler bounded scheduler for close grace enforcement
     * @param onAbortableRegistered callback registering a forced-abort hook for runtime shutdown
     * @param onTerminal callback unregistering the forced-abort hook on socket termination
     * @return observation-only stage yielding the active {@link SocketWriter} once opened
     */
    static CompletionStage<SocketWriter> upgrade(
            HttpServletRequest request,
            HttpServletResponse response,
            String canonicalPath,
            SocketListener listener,
            String approvedOrigin,
            SignalRSecurity security,
            ExecutorService ioExecutor,
            ScheduledExecutorService scheduler,
            Consumer<Runnable> onAbortableRegistered,
            Consumer<Runnable> onTerminal) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(security, "security");
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        Objects.requireNonNull(scheduler, "scheduler");

        Object containerObj = request.getServletContext().getAttribute(ServerContainer.class.getName());
        if (!(containerObj instanceof ServerContainer container)) {
            return CompletableFuture.failedStage(new IllegalStateException("ServerContainer is unavailable"));
        }

        long physicalEpoch = EPOCH_SEQUENCE.incrementAndGet();
        CompletableFuture<SocketWriter> upgradeFuture = new CompletableFuture<>();
        SignalREndpoint endpoint = new SignalREndpoint(
                physicalEpoch,
                listener,
                upgradeFuture,
                ioExecutor,
                scheduler,
                onAbortableRegistered,
                onTerminal);
        SignalRConfigurator configurator = new SignalRConfigurator(endpoint, approvedOrigin, security);
        ServerEndpointConfig config = ServerEndpointConfig.Builder
                .create(SignalREndpoint.class, canonicalPath)
                .subprotocols(List.of())
                .extensions(List.of())
                .configurator(configurator)
                .build();

        try {
            container.upgradeHttpToWebSocket(request, response, config, Map.of());
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            endpoint.failPreOpen(failure);
            return upgradeFuture.minimalCompletionStage();
        }
        return upgradeFuture.minimalCompletionStage();
    }

    /**
     * Private per-request Jakarta WebSocket configurator returning the exact endpoint instance, rechecking the
     * approved browser origin, and negotiating zero extensions (no compression) and zero subprotocols.
     */
    private static final class SignalRConfigurator extends ServerEndpointConfig.Configurator {

        private final SignalREndpoint endpointInstance;
        private final String approvedOrigin;
        private final SignalRSecurity security;

        /**
         * Creates a per-request configurator bound to one endpoint instance and browser origin policy.
         *
         * @param endpointInstance exact programmatic endpoint instance to return
         * @param approvedOrigin canonical approved origin from pre-upgrade checks, or {@code null} if absent
         * @param security browser security policy
         */
        private SignalRConfigurator(
                SignalREndpoint endpointInstance, String approvedOrigin, SignalRSecurity security) {
            this.endpointInstance = endpointInstance;
            this.approvedOrigin = approvedOrigin;
            this.security = security;
        }

        /**
         * Returns the exact per-request endpoint instance without reflective instantiation.
         *
         * @param endpointClass requested endpoint class
         * @param <T> endpoint type
         * @return exact per-request endpoint instance
         */
        @Override
        @SuppressWarnings("unchecked")
        public <T> T getEndpointInstance(Class<T> endpointClass) {
            if (!endpointClass.isInstance(endpointInstance)) {
                throw new IllegalStateException("Unexpected endpoint class requested by WebSocket container");
            }
            return (T) endpointInstance;
        }

        /**
         * Rechecks the request {@code Origin} header against the pre-validated origin and allowlist.
         *
         * @param originHeaderValue raw {@code Origin} header supplied by the container (may be {@code null})
         * @return {@code true} only if absent when absent earlier, or matching the approved canonical origin
         */
        @Override
        public boolean checkOrigin(String originHeaderValue) {
            if (originHeaderValue == null) {
                return approvedOrigin == null;
            }
            if (approvedOrigin == null) {
                return false;
            }
            String normalized = OriginValidator.tryNormalizeOrigin(originHeaderValue);
            return normalized != null
                    && approvedOrigin.equals(normalized)
                    && security.allowedOrigins().contains(normalized);
        }

        /**
         * Declines all WebSocket subprotocols.
         *
         * @param supported server-supported subprotocols
         * @param requested client-requested subprotocols
         * @return empty string indicating no subprotocol negotiated
         */
        @Override
        public String getNegotiatedSubprotocol(List<String> supported, List<String> requested) {
            return "";
        }

        /**
         * Declines all WebSocket extensions including {@code permessage-deflate} compression.
         *
         * @param installed installed container extensions
         * @param requested client-requested extensions
         * @return empty list
         */
        @Override
        public List<Extension> getNegotiatedExtensions(List<Extension> installed, List<Extension> requested) {
            return List.of();
        }
    }

    /**
     * Per-request programmatic Jakarta WebSocket {@link Endpoint} owning serialized per-epoch callback delivery,
     * strict UTF-8 text surrogate reassembly, binary buffer copying, and the serialized {@link JakartaSocketWriter}.
     */
    private static final class SignalREndpoint extends Endpoint {

        private final long physicalEpoch;
        private final SocketListener listener;
        private final CompletableFuture<SocketWriter> upgradeFuture;
        private final ExecutorService ioExecutor;
        private final ScheduledExecutorService scheduler;
        private final Consumer<Runnable> onAbortableRegistered;
        private final Consumer<Runnable> onTerminal;

        private final Object callbackLock = new Object();
        private final ArrayDeque<Runnable> callbackQueue = new ArrayDeque<>();
        private boolean drainingCallbacks;

        private final AtomicBoolean opened = new AtomicBoolean(false);
        private final AtomicBoolean terminalDelivered = new AtomicBoolean(false);
        private final AtomicBoolean terminalHookRemoved = new AtomicBoolean(false);

        private volatile Session session;
        private volatile JakartaSocketWriter writer;
        private volatile Runnable abortHook;

        /** Pending high UTF-16 surrogate split across consecutive partial text callbacks (0 when none). */
        private char pendingHighSurrogate;

        /**
         * Initializes all socket dispatch state prior to {@code upgradeHttpToWebSocket} so reentrant {@link #onOpen}
         * callbacks observe fully constructed state.
         *
         * @param physicalEpoch unique monotonic physical socket epoch
         * @param listener server-supplied socket listener
         * @param upgradeFuture upgrade stage to complete with the opened writer
         * @param ioExecutor bounded I/O executor for close handshakes
         * @param scheduler bounded scheduler for close grace deadline
         * @param onAbortableRegistered runtime shutdown tracker registration callback
         * @param onTerminal runtime shutdown tracker removal callback
         */
        private SignalREndpoint(
                long physicalEpoch,
                SocketListener listener,
                CompletableFuture<SocketWriter> upgradeFuture,
                ExecutorService ioExecutor,
                ScheduledExecutorService scheduler,
                Consumer<Runnable> onAbortableRegistered,
                Consumer<Runnable> onTerminal) {
            this.physicalEpoch = physicalEpoch;
            this.listener = listener;
            this.upgradeFuture = upgradeFuture;
            this.ioExecutor = ioExecutor;
            this.scheduler = scheduler;
            this.onAbortableRegistered = onAbortableRegistered;
            this.onTerminal = onTerminal;
        }

        /**
         * Completes the upgrade stage exceptionally if container upgrade failed prior to {@link #onOpen}.
         *
         * @param failure upgrade failure cause
         */
        void failPreOpen(Throwable failure) {
            if (!opened.get()) {
                upgradeFuture.completeExceptionally(failure);
            }
        }

        /**
         * Configures send timeout and typed partial text/binary handlers, creates the writer, delivers
         * {@link SocketListener#onOpen(SocketWriter)} once, and completes the upgrade stage with the same writer.
         *
         * @param wsSession opened Jakarta WebSocket session
         * @param config endpoint configuration
         */
        @Override
        public void onOpen(Session wsSession, EndpointConfig config) {
            if (!opened.compareAndSet(false, true)) {
                return;
            }
            this.session = wsSession;
            wsSession.getAsyncRemote().setSendTimeout(SEND_TIMEOUT_MILLIS);
            JakartaSocketWriter socketWriter = new JakartaSocketWriter(this, wsSession, ioExecutor, scheduler);
            this.writer = socketWriter;

            Runnable hook = socketWriter::forceAbort;
            this.abortHook = hook;
            if (onAbortableRegistered != null) {
                onAbortableRegistered.accept(hook);
            }

            // Reserve callback drainer and enqueue listener.onOpen BEFORE registering message handlers so a
            // concurrent container onMessage callback can never overtake listener.onOpen.
            boolean ownDrain;
            synchronized (callbackLock) {
                callbackQueue.addLast(() -> {
                    if (terminalDelivered.get()) {
                        return;
                    }
                    listener.onOpen(socketWriter);
                });
                ownDrain = !drainingCallbacks;
                if (ownDrain) {
                    drainingCallbacks = true;
                }
            }

            try {
                wsSession.addMessageHandler(String.class, new MessageHandler.Partial<String>() {
                    /**
                     * Handles one partial or final UTF-16 text fragment from the container.
                     *
                     * @param partialMessage partial text chunk
                     * @param last {@code true} if this is the final fragment of the message
                     */
                    @Override
                    public void onMessage(String partialMessage, boolean last) {
                        handleTextFragment(partialMessage, last);
                    }
                });
                wsSession.addMessageHandler(ByteBuffer.class, new MessageHandler.Partial<ByteBuffer>() {
                    /**
                     * Copies pooled bytes from one partial or final binary fragment before returning to the container.
                     *
                     * @param partialMessage borrowed container buffer
                     * @param last {@code true} if this is the final fragment of the message
                     */
                    @Override
                    public void onMessage(ByteBuffer partialMessage, boolean last) {
                        handleBinaryFragment(partialMessage, last);
                    }
                });
            } finally {
                if (ownDrain) {
                    drainSerializedCallbacks();
                }
            }
            upgradeFuture.complete(socketWriter);
        }

        /**
         * Handles an incoming text fragment, strictly encoding UTF-8 while reassembling UTF-16 surrogate pairs
         * split across consecutive callbacks and rejecting unfinished or unpaired surrogates.
         *
         * @param partial partial UTF-16 text chunk
         * @param last {@code true} if this fragment ends the WebSocket text message
         */
        private void handleTextFragment(String partial, boolean last) {
            if (terminalDelivered.get()) {
                return;
            }
            String text = partial == null ? "" : partial;
            enqueueSerialized(() -> {
                if (terminalDelivered.get()) {
                    return;
                }
                byte[] utf8Bytes;
                try {
                    utf8Bytes = encodeStrictUtf8Fragment(text, last);
                } catch (CharacterCodingException badSurrogate) {
                    pendingHighSurrogate = 0;
                    JakartaSocketWriter w = writer;
                    if (w != null) {
                        w.closeOnProtocolFailure(1007, "Invalid UTF-8 text payload");
                    }
                    deliverTerminalError(badSurrogate);
                    return;
                }
                if (utf8Bytes.length > 0 || last) {
                    listener.onFragment(Format.TEXT, ByteBuffer.wrap(utf8Bytes).asReadOnlyBuffer(), last);
                }
            });
        }

        /**
         * Encodes a partial UTF-16 fragment into strict UTF-8 bytes while tracking a trailing high surrogate across
         * fragment boundaries and rejecting any unpaired or unfinished surrogate pair.
         *
         * @param text current partial text chunk
         * @param last {@code true} if this fragment ends the current WebSocket message
         * @return strict UTF-8 bytes ready for delivery
         * @throws CharacterCodingException if an unpaired or unfinished UTF-16 surrogate is encountered
         */
        private byte[] encodeStrictUtf8Fragment(String text, boolean last) throws CharacterCodingException {
            int len = text.length();
            int index = 0;
            ByteArrayOutputStream out = new ByteArrayOutputStream(len + 4);

            if (pendingHighSurrogate != 0) {
                if (len == 0) {
                    if (last) {
                        throw new CharacterCodingException();
                    }
                    return new byte[0];
                }
                char first = text.charAt(0);
                if (!Character.isLowSurrogate(first)) {
                    throw new CharacterCodingException();
                }
                int codePoint = Character.toCodePoint(pendingHighSurrogate, first);
                pendingHighSurrogate = 0;
                writeUtf8FourByte(out, codePoint);
                index = 1;
            }

            int end = len;
            if (!last && end > index && Character.isHighSurrogate(text.charAt(end - 1))) {
                pendingHighSurrogate = text.charAt(end - 1);
                end--;
            }

            if (end > index) {
                // Validate scalar pairs within text[index..end) before UTF-8 encoding
                for (int i = index; i < end; i++) {
                    char c = text.charAt(i);
                    if (Character.isHighSurrogate(c)) {
                        if (i + 1 >= end || !Character.isLowSurrogate(text.charAt(i + 1))) {
                            throw new CharacterCodingException();
                        }
                        i++;
                    } else if (Character.isLowSurrogate(c)) {
                        throw new CharacterCodingException();
                    }
                }
                CharsetEncoder encoder = StandardCharsets.UTF_8
                        .newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
                ByteBuffer encoded = encoder.encode(CharBuffer.wrap(text, index, end));
                byte[] chunk = new byte[encoded.remaining()];
                encoded.get(chunk);
                out.writeBytes(chunk);
            }

            if (last && pendingHighSurrogate != 0) {
                throw new CharacterCodingException();
            }
            return out.toByteArray();
        }

        /**
         * Writes one supplementary Unicode scalar value ({@code U+10000..U+10FFFF}) as four UTF-8 bytes.
         *
         * @param out target byte stream
         * @param cp valid supplementary Unicode code point
         */
        private static void writeUtf8FourByte(ByteArrayOutputStream out, int cp) {
            out.write(0xF0 | ((cp >> 18) & 0x07));
            out.write(0x80 | ((cp >> 12) & 0x3F));
            out.write(0x80 | ((cp >> 6) & 0x3F));
            out.write(0x80 | (cp & 0x3F));
        }

        /**
         * Copies all remaining bytes from a borrowed container {@link ByteBuffer} synchronously before returning,
         * then delivers the immutable copy in serialized epoch order.
         *
         * @param partial borrowed container buffer
         * @param last {@code true} if this fragment ends the WebSocket binary message
         */
        private void handleBinaryFragment(ByteBuffer partial, boolean last) {
            if (terminalDelivered.get()) {
                return;
            }
            byte[] copy;
            if (partial == null || !partial.hasRemaining()) {
                copy = new byte[0];
            } else {
                ByteBuffer dup = partial.duplicate();
                copy = new byte[dup.remaining()];
                dup.get(copy);
            }
            enqueueSerialized(() -> {
                if (terminalDelivered.get()) {
                    return;
                }
                listener.onFragment(Format.BINARY, ByteBuffer.wrap(copy).asReadOnlyBuffer(), last);
            });
        }

        /**
         * Handles container WebSocket closure, distinguishing abrupt physical loss ({@code 1006} / {@code 1015})
         * reported via {@link SocketListener#onError(Throwable)} from normal peer close frames reported via
         * {@link SocketListener#onClose(int, String)}.
         *
         * @param wsSession closed session
         * @param closeReason close code and reason (never logged verbatim)
         */
        @Override
        public void onClose(Session wsSession, CloseReason closeReason) {
            int code = closeReason != null && closeReason.getCloseCode() != null
                    ? closeReason.getCloseCode().getCode()
                    : CloseReason.CloseCodes.CLOSED_ABNORMALLY.getCode();
            String reason = closeReason != null && closeReason.getReasonPhrase() != null
                    ? closeReason.getReasonPhrase()
                    : "";
            JakartaSocketWriter w = writer;
            if (w != null) {
                w.markClosedFromContainer();
            }
            if (code == CloseReason.CloseCodes.CLOSED_ABNORMALLY.getCode()
                    || code == CloseReason.CloseCodes.TLS_HANDSHAKE_FAILURE.getCode()) {
                deliverTerminalError(new IOException("WebSocket closed abnormally (" + code + ")"));
            } else {
                deliverTerminalClose(code, reason);
            }
        }

        /**
         * Handles post-open container transport errors, signalling {@link SocketListener#onError(Throwable)} at most
         * once and failing any pending outbound writes.
         *
         * @param wsSession affected session
         * @param thr transport failure cause
         */
        @Override
        public void onError(Session wsSession, Throwable thr) {
            Throwable failure = thr != null ? thr : new IOException("WebSocket transport error");
            if (!opened.get()) {
                failPreOpen(failure);
                return;
            }
            JakartaSocketWriter w = writer;
            if (w != null) {
                w.markFailed(failure);
            }
            deliverTerminalError(failure);
        }

        /**
         * Delivers a serialized normal peer close event if no terminal event has been delivered yet.
         *
         * @param code WebSocket close code
         * @param reason peer close reason
         */
        void deliverTerminalClose(int code, String reason) {
            enqueueSerialized(() -> {
                if (!terminalDelivered.compareAndSet(false, true)) {
                    return;
                }
                pendingHighSurrogate = 0;
                removeAbortHookOnce();
                listener.onClose(code, reason);
            });
        }

        /**
         * Delivers a serialized post-open error event if no terminal event has been delivered yet.
         *
         * @param failure transport error cause
         */
        void deliverTerminalError(Throwable failure) {
            enqueueSerialized(() -> {
                if (!terminalDelivered.compareAndSet(false, true)) {
                    return;
                }
                pendingHighSurrogate = 0;
                removeAbortHookOnce();
                listener.onError(failure);
            });
        }

        /**
         * Unregisters this socket's runtime shutdown abort hook at most once.
         */
        private void removeAbortHookOnce() {
            if (terminalHookRemoved.compareAndSet(false, true) && onTerminal != null && abortHook != null) {
                onTerminal.accept(abortHook);
            }
        }

        /**
         * Enqueues a callback task for strictly serialized, lock-free execution within this socket's physical epoch.
         *
         * @param task callback action to execute in FIFO order
         */
        private void enqueueSerialized(Runnable task) {
            synchronized (callbackLock) {
                callbackQueue.addLast(task);
                if (drainingCallbacks) {
                    return;
                }
                drainingCallbacks = true;
            }
            drainSerializedCallbacks();
        }

        /**
         * Drains queued per-socket callbacks in FIFO order outside {@link #callbackLock}.
         */
        private void drainSerializedCallbacks() {
            while (true) {
                Runnable next;
                synchronized (callbackLock) {
                    next = callbackQueue.pollFirst();
                    if (next == null) {
                        drainingCallbacks = false;
                        return;
                    }
                }
                try {
                    next.run();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vmError) {
                        synchronized (callbackLock) {
                            drainingCallbacks = false;
                        }
                        throw vmError;
                    }
                }
            }
        }

        /**
         * Returns the unique physical socket epoch assigned to this endpoint instance.
         *
         * @return positive monotonic epoch number
         */
        long physicalEpoch() {
            return physicalEpoch;
        }
    }

    /**
     * Serialized {@link SocketWriter} permitting at most one in-flight {@link RemoteEndpoint.Async} send at a time
     * and executing close handshakes on the bounded I/O pool with a 5-second grace deadline.
     */
    private static final class JakartaSocketWriter implements SocketWriter {

        private final SignalREndpoint endpoint;
        private final Session session;
        private final ExecutorService ioExecutor;
        private final ScheduledExecutorService scheduler;

        private final Object sendLock = new Object();
        private final ArrayDeque<QueuedSend> sendQueue = new ArrayDeque<>();
        private boolean sendInFlight;
        private boolean closedOrClosing;
        private boolean closeDispatched;
        private int pendingCloseCode = CloseReason.CloseCodes.NORMAL_CLOSURE.getCode();
        private String pendingCloseReason = "";
        private CompletableFuture<Void> closeFuture;

        /**
         * Creates a serialized outbound writer bound to an opened Jakarta WebSocket session.
         *
         * @param endpoint owning endpoint for error propagation
         * @param session active WebSocket session
         * @param ioExecutor bounded I/O executor for close handshakes
         * @param scheduler bounded scheduler for the 5-second close grace timer
         */
        private JakartaSocketWriter(
                SignalREndpoint endpoint,
                Session session,
                ExecutorService ioExecutor,
                ScheduledExecutorService scheduler) {
            this.endpoint = endpoint;
            this.session = session;
            this.ioExecutor = ioExecutor;
            this.scheduler = scheduler;
        }

        /**
         * Copies the borrowed buffer slice without mutating its position and queues a single complete WebSocket
         * message for serialized {@link RemoteEndpoint.Async} delivery.
         *
         * @param format payload format
         * @param bytes borrowed buffer range
         * @return observation-only completion stage settling when the async send completes or fails
         */
        @Override
        public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(bytes, "bytes");

            ByteBuffer dup = bytes.duplicate();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);

            String textPayload = null;
            ByteBuffer binaryPayload = null;
            if (format == Format.TEXT) {
                try {
                    CharsetDecoder decoder = StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT);
                    textPayload = decoder.decode(ByteBuffer.wrap(copy)).toString();
                } catch (CharacterCodingException badUtf8) {
                    return CompletableFuture.failedStage(badUtf8);
                }
            } else {
                binaryPayload = ByteBuffer.wrap(copy);
            }

            QueuedSend item = new QueuedSend(format, textPayload, binaryPayload);
            boolean startNow = false;
            synchronized (sendLock) {
                if (closedOrClosing || !session.isOpen()) {
                    return CompletableFuture.failedStage(new IOException("WebSocket writer is closed"));
                }
                sendQueue.addLast(item);
                if (!sendInFlight) {
                    sendInFlight = true;
                    startNow = true;
                }
            }
            if (startNow) {
                dispatchNextSend();
            }
            return item.future.minimalCompletionStage();
        }

        /**
         * Initiates an idempotent serialized WebSocket close handshake on the bounded I/O pool with a legal wire
         * close code, at most 123 UTF-8 bytes of public reason, and a 5-second grace deadline.
         *
         * @param code legal RFC 6455 wire close code
         * @param reason public close reason (may be empty)
         * @return shared observation-only completion stage for the first close request
         */
        @Override
        public CompletionStage<Void> close(int code, String reason) {
            validateWireCloseCode(code);
            String safeReason = reason == null ? "" : reason;
            if (safeReason.getBytes(StandardCharsets.UTF_8).length > MAX_CLOSE_REASON_UTF8_BYTES) {
                throw new IllegalArgumentException("WebSocket close reason exceeds 123 UTF-8 bytes");
            }

            CompletableFuture<Void> sharedFuture;
            boolean dispatchNow = false;
            synchronized (sendLock) {
                if (closeFuture != null) {
                    return closeFuture.minimalCompletionStage();
                }
                closeFuture = new CompletableFuture<>();
                sharedFuture = closeFuture;
                closedOrClosing = true;
                pendingCloseCode = code;
                pendingCloseReason = safeReason;
                if (!sendInFlight && !closeDispatched) {
                    closeDispatched = true;
                    dispatchNow = true;
                }
            }
            if (dispatchNow) {
                scheduleCloseHandshake(code, safeReason, sharedFuture);
            }
            return sharedFuture.minimalCompletionStage();
        }

        /**
         * Initiates a close on the I/O pool after an inbound protocol error such as an invalid UTF-8 surrogate.
         *
         * @param code legal wire close code
         * @param reason short public reason
         */
        void closeOnProtocolFailure(int code, String reason) {
            close(code, reason);
        }

        /**
         * Marks this writer closed when the container notifies {@link Endpoint#onClose}.
         */
        void markClosedFromContainer() {
            List<QueuedSend> toFail;
            CompletableFuture<Void> toComplete;
            synchronized (sendLock) {
                closedOrClosing = true;
                toFail = List.copyOf(sendQueue);
                sendQueue.clear();
                sendInFlight = false;
                toComplete = closeFuture;
            }
            IOException closedEx = new IOException("WebSocket closed");
            for (QueuedSend queued : toFail) {
                queued.future.completeExceptionally(closedEx);
            }
            if (toComplete != null) {
                toComplete.complete(null);
            }
        }

        /**
         * Fails any pending outbound writes upon transport error.
         *
         * @param failure transport error cause
         */
        void markFailed(Throwable failure) {
            List<QueuedSend> toFail;
            CompletableFuture<Void> toComplete;
            synchronized (sendLock) {
                closedOrClosing = true;
                toFail = List.copyOf(sendQueue);
                sendQueue.clear();
                sendInFlight = false;
                toComplete = closeFuture;
            }
            for (QueuedSend queued : toFail) {
                queued.future.completeExceptionally(failure);
            }
            if (toComplete != null) {
                toComplete.complete(null);
            }
        }

        /**
         * Aborts the underlying WebSocket session immediately during forced runtime shutdown.
         */
        void forceAbort() {
            markFailed(new IOException("WebSocket aborted during shutdown"));
            closeSessionQuietly(CloseReason.CloseCodes.GOING_AWAY.getCode(), "Server shutting down");
            endpoint.deliverTerminalError(new IOException("WebSocket aborted during shutdown"));
        }

        /**
         * Dispatches the head message from {@link #sendQueue} using {@link RemoteEndpoint.Async} with at most one
         * send in flight.
         */
        private void dispatchNextSend() {
            QueuedSend current;
            int closeCode = 0;
            String closeReason = null;
            CompletableFuture<Void> closeToDispatch = null;
            synchronized (sendLock) {
                current = sendQueue.pollFirst();
                if (current == null) {
                    sendInFlight = false;
                    if (closeFuture != null && !closeDispatched) {
                        closeDispatched = true;
                        closeCode = pendingCloseCode;
                        closeReason = pendingCloseReason;
                        closeToDispatch = closeFuture;
                    }
                }
            }
            if (current == null) {
                if (closeToDispatch != null) {
                    scheduleCloseHandshake(closeCode, closeReason, closeToDispatch);
                }
                return;
            }

            SendHandler handler = new SendHandler() {
                /**
                 * Handles completion or failure of the single in-flight async send.
                 *
                 * @param result Jakarta WebSocket send result
                 */
                @Override
                public void onResult(SendResult result) {
                    if (result != null && result.isOK()) {
                        current.future.complete(null);
                        dispatchNextSend();
                        return;
                    }
                    Throwable err = (result != null && result.getException() != null)
                            ? result.getException()
                            : new IOException("WebSocket send failed");
                    onSendFailure(current, err);
                }
            };

            try {
                RemoteEndpoint.Async remote = session.getAsyncRemote();
                if (current.format == Format.TEXT) {
                    remote.sendText(current.text, handler);
                } else {
                    remote.sendBinary(current.binary, handler);
                }
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                onSendFailure(current, failure);
            }
        }

        /**
         * Handles failure of an async send by failing the current and queued sends, closing the session on the I/O
         * executor, and notifying the socket listener once.
         *
         * @param failedItem failed outbound send item
         * @param err failure cause
         */
        private void onSendFailure(QueuedSend failedItem, Throwable err) {
            failedItem.future.completeExceptionally(err);
            markFailed(err);
            try {
                ioExecutor.execute(() -> closeSessionQuietly(CloseReason.CloseCodes.UNEXPECTED_CONDITION.getCode(), ""));
            } catch (RejectedExecutionException ignored) {
                closeSessionQuietly(CloseReason.CloseCodes.UNEXPECTED_CONDITION.getCode(), "");
            }
            endpoint.deliverTerminalError(err);
        }

        /**
         * Executes the blocking {@link Session#close(CloseReason)} handshake on the bounded I/O executor guarded by
         * a 5-second grace timer.
         *
         * @param code legal wire close code
         * @param reason public close reason
         * @param sharedFuture shared close completion future
         */
        private void scheduleCloseHandshake(int code, String reason, CompletableFuture<Void> sharedFuture) {
            ScheduledFuture<?> graceTimer = null;
            try {
                graceTimer = scheduler.schedule(
                        () -> {
                            if (!sharedFuture.isDone()) {
                                sharedFuture.complete(null);
                                closeSessionQuietly(code, reason);
                            }
                        },
                        CLOSE_GRACE_MILLIS,
                        TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Scheduler shutting down; close executes directly below.
            }

            final ScheduledFuture<?> timerRef = graceTimer;
            Runnable closeTask = () -> {
                try {
                    closeSessionQuietly(code, reason);
                } finally {
                    if (timerRef != null) {
                        timerRef.cancel(false);
                    }
                    sharedFuture.complete(null);
                }
            };
            try {
                ioExecutor.execute(closeTask);
            } catch (RejectedExecutionException ignored) {
                closeTask.run();
            }
        }

        /**
         * Closes the Jakarta WebSocket session quietly if still open.
         *
         * @param code legal wire close code
         * @param reason close reason
         */
        private void closeSessionQuietly(int code, String reason) {
            try {
                if (session.isOpen()) {
                    session.close(new CloseReason(CloseReason.CloseCodes.getCloseCode(code), reason));
                }
            } catch (Throwable ignored) {
                // Session already closed or aborted
            }
        }

        /**
         * Validates that {@code code} is a legal RFC 6455 wire close status code (never 1005, 1006, or 1015).
         *
         * @param code proposed close code
         * @throws IllegalArgumentException if the close code is not permitted on the wire
         */
        private static void validateWireCloseCode(int code) {
            boolean valid = code == 1000
                    || code == 1001
                    || code == 1002
                    || code == 1003
                    || (code >= 1007 && code <= 1011)
                    || (code >= 3000 && code <= 4999);
            if (!valid) {
                throw new IllegalArgumentException("Illegal WebSocket wire close code: " + code);
            }
        }

        /**
         * Immutable queued outbound WebSocket message awaiting serialized async transmission.
         */
        private static final class QueuedSend {

            final Format format;
            final String text;
            final ByteBuffer binary;
            final CompletableFuture<Void> future = new CompletableFuture<>();

            /**
             * Creates a queued send entry for either text or binary payload.
             *
             * @param format payload format
             * @param text UTF-16 text payload when {@code format == Format.TEXT}
             * @param binary binary payload when {@code format == Format.BINARY}
             */
            private QueuedSend(Format format, String text, ByteBuffer binary) {
                this.format = format;
                this.text = text;
                this.binary = binary;
            }
        }
    }
}
