package io.github.izuloom.korda.mcp.server.internal.stdio;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDirectory;
import io.github.izuloom.korda.mcp.server.RunningServer;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.ServerPreflightMapper;
import io.github.izuloom.korda.mcp.server.internal.legacy.LegacyServerAdapter;
import io.github.izuloom.korda.mcp.server.internal.modern.ModernServerAdapter;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.Disposable;

/**
 * Plain-Java stdio {@link RunningServer} implementation with zero Jakarta Servlet linkage.
 *
 * <p>Filters inbound lines through strict UTF-8 and JSON-RPC envelope preflight (rejecting
 * malformed JSON with {@code -32700}, invalid requests with {@code -32600}, explicit null
 * arguments and duplicate in-flight IDs with {@code -32602}, wrong legacy handshake versions, and
 * silent notifications with zero replies) before forwarding validated frames to the pinned modern
 * or legacy SDK stdio transport through a single ordered writer.
 */
public final class StdioEndpoint implements RunningServer {
    private final Registry registry;
    private final Clock clock;
    private final Executor executor;
    private final InputStream callerIn;
    private final OutputStream callerOut;
    private final PipedOutputStream toSdkPipe;
    private final AutoCloseable sdkCloser;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<Void>> drainFuture = new AtomicReference<>();

    /** Creates an active stdio endpoint handle. */
    private StdioEndpoint(
            Registry registry,
            Clock clock,
            Executor executor,
            InputStream callerIn,
            OutputStream callerOut,
            PipedOutputStream toSdkPipe,
            AutoCloseable sdkCloser) {
        this.registry = registry;
        this.clock = clock;
        this.executor = executor;
        this.callerIn = callerIn;
        this.callerOut = callerOut;
        this.toSdkPipe = toSdkPipe;
        this.sdkCloser = sdkCloser;
    }

    /**
     * Starts a stdio endpoint for {@code profile} over the exclusively borrowed {@code in}/{@code out}
     * streams bound to {@code identity}.
     *
     * @param registry owning copy-on-write catalog
     * @param profile exact protocol profile
     * @param identity fixed host-authenticated identity
     * @param in exclusively transferred protocol input stream
     * @param out exclusively transferred protocol output stream
     * @param executor host worker executor
     * @param clock UTC clock
     * @param traceId setup trace identifier
     * @return active {@link RunningServer}
     */
    public static RunningServer start(
            Registry registry,
            Profile profile,
            Identity identity,
            InputStream in,
            OutputStream out,
            Executor executor,
            Clock clock,
            String traceId) {
        if (!identity.expiresAt().isAfter(clock.instant())) {
            throw new McpFailure("AUTH", traceId);
        }
        ServerPreflightMapper mapper = ServerPreflightMapper.create(traceId);
        Object writerLock = new Object();
        Set<String> inFlightIds = ConcurrentHashMap.newKeySet();
        OutputStream orderedOut = new ResponseTrackingOutputStream(out, writerLock, inFlightIds);

        PipedInputStream sdkReadsIn;
        PipedOutputStream preflightWritesToSdk;
        try {
            sdkReadsIn = new PipedInputStream(1_048_576);
            preflightWritesToSdk = new PipedOutputStream(sdkReadsIn);
        } catch (IOException e) {
            throw new McpFailure("UNAVAILABLE", traceId);
        }

        AutoCloseable sdkCloser;
        if (profile == Profile.MODERN_20260728) {
            McpServer modernServer = ModernServerAdapter.build(registry, mapper, identity);
            StdioMcpTransport transport = new StdioMcpTransport(
                    modernServer, mapper, sdkReadsIn, orderedOut, ServerChecks.MAX_FRAME_BYTES);
            Disposable sub = transport.start().subscribe();
            sdkCloser = () -> {
                sub.dispose();
                try {
                    transport.closeGracefully().block(Duration.ofSeconds(2));
                } catch (Throwable ignored) {
                    // Best-effort close.
                }
                modernServer.closeGracefully();
            };
        } else if (profile == Profile.LEGACY_20251125) {
            StdioServerTransportProvider provider = new StdioServerTransportProvider(
                    mapper, sdkReadsIn, orderedOut, ServerChecks.MAX_FRAME_BYTES);
            McpAsyncServer legacyServer = LegacyServerAdapter.buildStdio(provider, registry, mapper, identity);
            sdkCloser = () -> {
                try {
                    legacyServer.closeGracefully().block(Duration.ofSeconds(2));
                } catch (Throwable ignored) {
                    // Best-effort close.
                }
            };
        } else {
            closeQuietly(preflightWritesToSdk);
            closeQuietly(sdkReadsIn);
            throw new McpFailure("PROTOCOL", traceId);
        }

        StdioEndpoint endpoint = new StdioEndpoint(
                registry, clock, executor, in, out, preflightWritesToSdk, sdkCloser);
        executor.execute(() -> endpoint.preflightPump(
                profile, identity, in, orderedOut, writerLock, preflightWritesToSdk, mapper, inFlightIds));
        return endpoint;
    }

    /** Returns the read-only identity-filtered {@link ToolDirectory} for this endpoint. */
    @Override
    public ToolDirectory directory() {
        return registry.directory();
    }

    /** Seals admission, drains active calls up to {@code deadline}, closes SDK transport and streams. */
    @Override
    public CompletionStage<Void> drain(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        CompletableFuture<Void> existing = drainFuture.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<Void> created = new CompletableFuture<>();
        if (!drainFuture.compareAndSet(null, created)) {
            return drainFuture.get().minimalCompletionStage();
        }
        closed.set(true);
        registry.dispatch().sealAdmission();
        registry.markClosed();
        registry.dispatch().drainActive(deadline).whenCompleteAsync((ignored, err) -> {
            closeQuietly(toSdkPipe);
            closeQuietly(callerIn);
            try {
                sdkCloser.close();
            } catch (Exception ignoredClose) {
                // Best-effort SDK transport shutdown.
            }
            closeQuietly(callerOut);
            created.complete(null);
        }, executor);
        return created.minimalCompletionStage();
    }

    /** Initiates an idempotent nonblocking drain capped at five seconds. */
    @Override
    public void close() {
        drain(clock.instant().plusSeconds(5));
    }

    /** Reads raw LF-delimited frames, runs strict preflight, and forwards legal frames to the SDK pipe. */
    private void preflightPump(
            Profile profile,
            Identity identity,
            InputStream rawIn,
            OutputStream orderedOut,
            Object writerLock,
            PipedOutputStream pipeToSdk,
            ServerPreflightMapper mapper,
            Set<String> inFlightIds) {
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(1024);
        try {
            while (!closed.get()) {
                lineBuf.reset();
                boolean oversize = false;
                int b;
                while ((b = rawIn.read()) >= 0) {
                    if (b == '\n') {
                        break;
                    }
                    if (!oversize) {
                        if (lineBuf.size() >= ServerChecks.MAX_FRAME_BYTES) {
                            oversize = true;
                        } else {
                            lineBuf.write(b);
                        }
                    }
                }
                if (b < 0 && lineBuf.size() == 0 && !oversize) {
                    break;
                }
                if (closed.get()) {
                    break;
                }
                if (oversize) {
                    writeJsonRpcError(orderedOut, writerLock, "null", -32600, "Invalid Request");
                    continue;
                }
                byte[] frame = stripTrailingCr(lineBuf.toByteArray());
                if (frame.length == 0) {
                    continue;
                }
                if (!identity.expiresAt().isAfter(clock.instant())) {
                    break;
                }

                ServerPreflightMapper.PreflightEnvelope env;
                try {
                    env = ServerPreflightMapper.preflightRequest(frame, "local");
                } catch (ServerPreflightMapper.PreflightException pe) {
                    writeJsonRpcError(
                            orderedOut,
                            writerLock,
                            pe.rawIdJson() != null ? pe.rawIdJson() : "null",
                            pe.jsonRpcCode(),
                            pe.safeMessage());
                    continue;
                }

                // Enforce legacy exact protocol version during initialize before SDK dispatch.
                if (profile == Profile.LEGACY_20251125 && "initialize".equals(env.method())
                        && !LegacyServerAdapter.PROTOCOL_VERSION.equals(env.protocolVersion())) {
                    if (env.rawIdJson() != null) {
                        writeJsonRpcError(orderedOut, writerLock, env.rawIdJson(), -32602, "Unsupported protocol version");
                    }
                    continue;
                }

                // Reject duplicate in-flight JSON-RPC request IDs preserving string vs integer distinction.
                if (env.typedIdKey() != null && !inFlightIds.add(env.typedIdKey())) {
                    writeJsonRpcError(orderedOut, writerLock, env.rawIdJson(), -32602, "Invalid params");
                    continue;
                }

                if ("tools/call".equals(env.method())) {
                    mapper.recordRawArgumentsSpan(env.typedIdKey(), env.primitiveName(), env.rawArgumentsSpan());
                }
                pipeToSdk.write(frame);
                pipeToSdk.write('\n');
                pipeToSdk.flush();
            }
        } catch (IOException ignored) {
            // Stream closed on EOF or drain.
        } finally {
            closeQuietly(pipeToSdk);
        }
    }

    /** Writes one sanitized JSON-RPC error response under the single writer lock. */
    private static void writeJsonRpcError(
            OutputStream out, Object writerLock, String rawIdJson, int code, String safeMessage) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"jsonrpc\":\"2.0\",\"id\":");
        sb.append(rawIdJson != null ? rawIdJson : "null");
        sb.append(",\"error\":{\"code\":");
        sb.append(code);
        sb.append(",\"message\":");
        ServerChecks.appendJsonString(sb, safeMessage);
        sb.append("}}\n");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        synchronized (writerLock) {
            try {
                out.write(bytes);
                out.flush();
            } catch (IOException ignored) {
                // Ignore closed stream during shutdown.
            }
        }
    }

    /** Strips one trailing CR byte if CRLF line endings were used. */
    private static byte[] stripTrailingCr(byte[] raw) {
        if (raw.length > 0 && raw[raw.length - 1] == '\r') {
            byte[] trimmed = new byte[raw.length - 1];
            System.arraycopy(raw, 0, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return raw;
    }

    /** Silently closes an AutoCloseable during shutdown. */
    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception ignored) {
            // Best-effort close.
        }
    }

    /**
     * Single-writer synchronized {@link OutputStream} that clears completed JSON-RPC response IDs
     * from {@code inFlightIds} as each complete line is written.
     */
    private static final class ResponseTrackingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final Object lock;
        private final Set<String> inFlightIds;
        private final ByteArrayOutputStream lineTracker = new ByteArrayOutputStream(512);

        /** Creates a synchronized response-tracking writer wrapping {@code delegate}. */
        private ResponseTrackingOutputStream(OutputStream delegate, Object lock, Set<String> inFlightIds) {
            this.delegate = delegate;
            this.lock = lock;
            this.inFlightIds = inFlightIds;
        }

        /** Writes one byte under the single writer lock. */
        @Override
        public void write(int b) throws IOException {
            synchronized (lock) {
                delegate.write(b);
                trackByte((byte) b);
            }
        }

        /** Writes a byte slice under the single writer lock. */
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            synchronized (lock) {
                delegate.write(b, off, len);
                for (int i = 0; i < len; i++) {
                    trackByte(b[off + i]);
                }
            }
        }

        /** Flushes the underlying output stream under the single writer lock. */
        @Override
        public void flush() throws IOException {
            synchronized (lock) {
                delegate.flush();
            }
        }

        /** Closes the underlying output stream under the single writer lock. */
        @Override
        public void close() throws IOException {
            synchronized (lock) {
                delegate.close();
            }
        }

        /** Releases completed in-flight request IDs when a complete JSON-RPC line finishes. */
        private void trackByte(byte b) {
            if (b == '\n') {
                String line = lineTracker.toString(StandardCharsets.UTF_8);
                lineTracker.reset();
                releaseIdFromResponse(line);
            } else if (lineTracker.size() < 4096) {
                lineTracker.write(b);
            }
        }

        /** Extracts the top-level typed ID from a JSON-RPC response line and removes it from {@code inFlightIds}. */
        private void releaseIdFromResponse(String json) {
            int idx = json.indexOf("\"id\"");
            if (idx < 0) {
                return;
            }
            int colon = json.indexOf(':', idx + 4);
            if (colon < 0) {
                return;
            }
            int p = colon + 1;
            while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
                p++;
            }
            if (p >= json.length()) {
                return;
            }
            if (json.charAt(p) == '"') {
                int end = json.indexOf('"', p + 1);
                if (end > p) {
                    inFlightIds.remove("s:" + json.substring(p + 1, end));
                }
            } else if (json.charAt(p) == '-' || Character.isDigit(json.charAt(p))) {
                int end = p;
                while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
                    end++;
                }
                if (end > p) {
                    inFlightIds.remove("n:" + json.substring(p, end));
                }
            }
        }
    }
}
