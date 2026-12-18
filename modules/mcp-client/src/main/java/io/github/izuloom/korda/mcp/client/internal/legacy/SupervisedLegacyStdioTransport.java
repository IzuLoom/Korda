package io.github.izuloom.korda.mcp.client.internal.legacy;

import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import io.github.izuloom.korda.mcp.client.internal.PreflightMapper;
import io.github.izuloom.korda.mcp.client.internal.StrictBody;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/**
 * Legacy ({@code 2025-11-25}) {@link McpClientTransport} I/O adapter binding pre-supervised
 * {@code Child} streams without launching any child process.
 *
 * <p>Validates inbound lines through {@link StrictBody.StrictLineInputStream} and
 * {@link PreflightMapper} before SDK conversion, serializes outbound frames with LF through a
 * single writer lock, tracks in-flight JSON-RPC request IDs for cancellation support, rejects
 * duplicate in-flight IDs, exposes only protocol version {@code 2025-11-25}, and propagates
 * disconnects once.
 */
public final class SupervisedLegacyStdioTransport implements McpClientTransport {
    /** Supported legacy protocol version. */
    public static final String PROTOCOL_VERSION = "2025-11-25";

    private final InputStream guardedStdout;
    private final OutputStream orderedStdin;
    private final PreflightMapper mapper;
    private final Executor executor;
    private final Object writeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean errorNotified = new AtomicBoolean();
    private final AtomicReference<Consumer<Throwable>> exceptionHandler = new AtomicReference<>(t -> {});
    private final Map<String, Object> inFlightIds = new ConcurrentHashMap<>();
    private final Map<String, Object> progressTokenToWireId = new ConcurrentHashMap<>();

    /**
     * Creates a supervised legacy stdio transport over pre-borrowed streams.
     *
     * @param guardedStdout strict UTF-8 / 1 MiB line-bounded child stdout
     * @param orderedStdin single-writer child stdin
     * @param mapper preflight-wrapped SDK JSON mapper
     * @param executor host executor running the single inbound read pump
     */
    public SupervisedLegacyStdioTransport(
            InputStream guardedStdout,
            OutputStream orderedStdin,
            PreflightMapper mapper,
            Executor executor) {
        this.guardedStdout = Objects.requireNonNull(guardedStdout, "guardedStdout");
        this.orderedStdin = Objects.requireNonNull(orderedStdin, "orderedStdin");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /** Exposes only {@code 2025-11-25} to the legacy SDK handshake. */
    @Override
    public List<String> protocolVersions() {
        return List.of(PROTOCOL_VERSION);
    }

    /** Registers the SDK exception callback notified at most once on stream failure. */
    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        exceptionHandler.set(handler != null ? handler : t -> {});
    }

    /**
     * Installs one asynchronous read pump over {@code guardedStdout} and resolves readiness
     * immediately without launching any process.
     */
    @Override
    public Mono<Void> connect(
            Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        Objects.requireNonNull(handler, "handler");
        return Mono.fromRunnable(() -> executor.execute(() -> readLoop(handler)));
    }

    /**
     * Serializes one validated JSON-RPC message terminated with LF under the single writer lock,
     * rejecting duplicate in-flight request IDs and recording typed wire IDs for progress tokens.
     */
    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        Objects.requireNonNull(message, "message");
        return Mono.fromCallable(() -> {
            if (closed.get()) {
                throw new IOException("Legacy stdio transport is closed");
            }
            String trackedIdKey = null;
            if (message instanceof McpSchema.JSONRPCRequest req) {
                trackedIdKey = typedIdKey(req.id());
                if (trackedIdKey != null && inFlightIds.putIfAbsent(trackedIdKey, req.id()) != null) {
                    throw new IOException("Duplicate in-flight JSON-RPC request ID");
                }
                recordProgressTokenWireId(req);
            }
            byte[] encoded;
            try {
                encoded = mapper.writeValueAsBytes(message);
            } catch (IOException e) {
                if (trackedIdKey != null) {
                    inFlightIds.remove(trackedIdKey);
                }
                throw e;
            }
            if (encoded.length + 1 > ClientChecks.MAX_FRAME_BYTES) {
                if (trackedIdKey != null) {
                    inFlightIds.remove(trackedIdKey);
                }
                throw new IOException("Outbound frame exceeds 1 MiB limit");
            }
            synchronized (writeLock) {
                if (closed.get()) {
                    if (trackedIdKey != null) {
                        inFlightIds.remove(trackedIdKey);
                    }
                    throw new IOException("Legacy stdio transport is closed");
                }
                orderedStdin.write(encoded);
                orderedStdin.write('\n');
                orderedStdin.flush();
            }
            return null;
        }).then();
    }

    /**
     * Looks up the original typed wire request ID associated with an active legacy progress token.
     *
     * @param progressToken active progress token string
     * @return original typed wire ID, or {@code null} if unknown
     */
    public Object lookupWireIdForProgressToken(String progressToken) {
        return progressToken != null ? progressTokenToWireId.get(progressToken) : null;
    }

    /**
     * Clears the tracked wire ID mapping for {@code progressToken} upon terminal call completion.
     *
     * @param progressToken completed call progress token
     */
    public void clearProgressTokenMapping(String progressToken) {
        if (progressToken != null) {
            progressTokenToWireId.remove(progressToken);
        }
    }

    /**
     * Sends a legacy {@code notifications/cancelled} JSON-RPC notification for {@code wireId}.
     *
     * @param wireId original typed JSON-RPC request ID
     * @return mono completing once flushed
     */
    public Mono<Void> sendCancelledNotification(Object wireId) {
        McpSchema.JSONRPCNotification notification = new McpSchema.JSONRPCNotification(
                McpSchema.JSONRPC_VERSION,
                "notifications/cancelled",
                Map.of("requestId", wireId, "reason", "cancelled"));
        return sendMessage(notification);
    }

    /** Delegates type unmarshaling to the preflight-wrapped SDK mapper. */
    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return mapper.convertValue(data, typeRef);
    }

    /** Seals writes and closes stdin/stdout idempotently without killing host executors. */
    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromRunnable(() -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            inFlightIds.clear();
            progressTokenToWireId.clear();
            synchronized (writeLock) {
                try {
                    orderedStdin.close();
                } catch (IOException ignored) {
                    // Best-effort EOF signal.
                }
            }
            try {
                guardedStdout.close();
            } catch (IOException ignored) {
                // Unblock read loop.
            }
        });
    }

    /** Single-threaded inbound read loop decoding strict UTF-8 lines and dispatching to the SDK. */
    private void readLoop(
            Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(guardedStdout, StandardCharsets.UTF_8))) {
            String line;
            while (!closed.get() && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                McpSchema.JSONRPCMessage msg = McpSchema.deserializeJsonRpcMessage(mapper, line);
                if (msg instanceof McpSchema.JSONRPCResponse resp) {
                    String key = typedIdKey(resp.id());
                    if (key != null) {
                        inFlightIds.remove(key);
                    }
                }
                handler.apply(Mono.just(msg)).subscribe(
                        ignored -> {},
                        err -> notifyFailureOnce(err));
            }
            if (!closed.get()) {
                notifyFailureOnce(new IOException("Child stdout reached EOF"));
            }
        } catch (Throwable t) {
            if (!closed.get()) {
                notifyFailureOnce(t);
            }
        }
    }

    /** Propagates a transport error to the SDK exception handler at most once. */
    private void notifyFailureOnce(Throwable error) {
        if (errorNotified.compareAndSet(false, true)) {
            inFlightIds.clear();
            progressTokenToWireId.clear();
            try {
                exceptionHandler.get().accept(error);
            } catch (Throwable ignored) {
                // Prevent callback errors from escaping reader thread.
            }
        }
    }

    /** Records the wire ID associated with a {@code tools/call} request's progress token, if present. */
    @SuppressWarnings("unchecked")
    private void recordProgressTokenWireId(McpSchema.JSONRPCRequest req) {
        if (req.id() == null || !(req.params() instanceof Map<?, ?> paramsMap)) {
            return;
        }
        Object metaObj = paramsMap.get("_meta");
        if (metaObj instanceof Map<?, ?> metaMap) {
            Object token = metaMap.get("progressToken");
            if (token instanceof String tokenStr && !tokenStr.isEmpty()) {
                progressTokenToWireId.put(tokenStr, req.id());
            }
        }
    }

    /** Computes a type-preserving key distinguishing string and numeric JSON-RPC IDs (including 0). */
    private static String typedIdKey(Object id) {
        if (id == null) {
            return null;
        }
        if (id instanceof String s) {
            return "s:" + s;
        }
        if (id instanceof Number n) {
            return "n:" + n;
        }
        return "o:" + id;
    }
}
