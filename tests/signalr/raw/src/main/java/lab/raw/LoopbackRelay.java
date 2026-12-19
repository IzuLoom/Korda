package lab.raw;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;

/**
 * Loopback-only fault-injection and barrier relay for SignalR HTTP, SSE, Long Polling, WebSocket, and TCP traffic.
 * Binds strictly to {@code 127.0.0.1:0}, rejects non-loopback upstream targets, supports private-test-CA TLS
 * without disabling upstream certificate verification, separates directions and physical connection epochs,
 * performs SignalR frame-aware reassembly while forwarding unmodified bytes on unaffected paths, and enforces
 * fail-closed rule hit verification via both Java and private loopback HTTP/JSON control APIs.
 */
public final class LoopbackRelay implements AutoCloseable {
    /** Direction label for frames traveling from client to server. */
    public static final String DIR_CLIENT_TO_SERVER = "client_to_server";
    /** Direction label for frames traveling from server to client. */
    public static final String DIR_SERVER_TO_CLIENT = "server_to_client";
    /** HTTP header name authenticating private relay control requests. */
    public static final String CONTROL_TOKEN_HEADER = "X-Relay-Control-Token";
    /** Cryptographic PRNG for RFC 6455 client-to-server WebSocket masking keys. */
    private static final SecureRandom MASK_RANDOM = new SecureRandom();

    /** Validated loopback upstream target URI. */
    private final URI upstreamUri;
    /** Optional TLS server context for private-test-CA termination on the relay listener. */
    private final SSLContext serverSslContext;
    /** Verified TLS client context used when connecting to an HTTPS/WSS upstream target. */
    private final SSLContext upstreamSslContext;
    /** Optional authentication token required on control API requests. */
    private final String controlToken;

    /** Loopback data listener socket bound to 127.0.0.1:0. */
    private final ServerSocket dataServer;
    /** Private loopback HTTP control server bound to 127.0.0.1:0. */
    private final HttpServer controlServer;
    /** Virtual-thread executor servicing accepted connections and duplex pumps. */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /** Lifecycle flag set false once {@link #close()} is invoked. */
    private final AtomicBoolean running = new AtomicBoolean(true);
    /** Latch released once {@link #close()} completes. */
    private final CountDownLatch closedLatch = new CountDownLatch(1);

    /** Monotonic physical TCP epoch counter. */
    private final AtomicInteger epochSeq = new AtomicInteger();
    /** Monotonic WebSocket connection epoch counter. */
    private final AtomicInteger wsEpochSeq = new AtomicInteger();
    /** Monotonic event sequence counter. */
    private final AtomicLong eventSeq = new AtomicLong();
    /** Monotonic fallback rule ID generator. */
    private final AtomicInteger ruleSeq = new AtomicInteger();
    /** Monotonic origin timestamp in nanoseconds. */
    private final long startedNanos = System.nanoTime();

    /** Ordered list of armed fault/barrier rules. */
    private final CopyOnWriteArrayList<RelayRule> rules = new CopyOnWriteArrayList<>();
    /** Named barriers indexed by barrier name. */
    private final ConcurrentHashMap<String, BarrierState> barriers = new ConcurrentHashMap<>();
    /** Currently active physical connections indexed by TCP epoch. */
    private final ConcurrentHashMap<Integer, ActiveConnection> activeConnections = new ConcurrentHashMap<>();
    /** Sanitized chronological log of relay events (never containing secrets or queries). */
    private final CopyOnWriteArrayList<Map<String, Object>> events = new CopyOnWriteArrayList<>();

    /**
     * Creates and starts a new loopback relay forwarding to the specified loopback upstream URI.
     *
     * @param upstreamUri loopback HTTP/HTTPS upstream URI
     * @param controlToken optional secret token for the private HTTP control server (null for unauthenticated local tests)
     * @param serverSslContext optional private-CA TLS server context for HTTPS relay termination (null for cleartext)
     * @param upstreamSslContext optional verified client TLS context for HTTPS upstreams (null uses default trust store)
     * @throws IOException if binding either loopback socket fails
     * @throws GeneralSecurityException if default TLS initialization fails
     */
    public LoopbackRelay(
            URI upstreamUri,
            String controlToken,
            SSLContext serverSslContext,
            SSLContext upstreamSslContext) throws IOException, GeneralSecurityException {
        this.upstreamUri = LoopbackTls.requireLoopbackUri(upstreamUri);
        this.controlToken = controlToken;
        this.serverSslContext = serverSslContext;
        this.upstreamSslContext = upstreamSslContext != null ? upstreamSslContext : SSLContext.getDefault();

        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        if (serverSslContext != null) {
            SSLServerSocketFactory ssf = serverSslContext.getServerSocketFactory();
            this.dataServer = ssf.createServerSocket(0, 128, loopback);
        } else {
            this.dataServer = new ServerSocket(0, 128, loopback);
        }
        this.controlServer = HttpServer.create(new InetSocketAddress(loopback, 0), 64);
        this.controlServer.setExecutor(executor);
        registerControlRoutes();
        this.controlServer.start();
        executor.submit(this::acceptLoop);
    }

    /**
     * Creates and starts a cleartext loopback relay forwarding to a cleartext loopback upstream URI.
     *
     * @param upstreamUri loopback HTTP upstream URI
     * @return started {@link LoopbackRelay}
     * @throws IOException if socket binding fails
     * @throws GeneralSecurityException if TLS context initialization fails
     */
    public static LoopbackRelay startCleartext(URI upstreamUri) throws IOException, GeneralSecurityException {
        return new LoopbackRelay(upstreamUri, null, null, null);
    }

    /**
     * Returns the relay's bound loopback data URI ({@code http://127.0.0.1:<port>} or {@code https://127.0.0.1:<port>}).
     *
     * @return relay data URI
     */
    public URI relayUri() {
        String scheme = serverSslContext != null ? "https" : "http";
        return URI.create(scheme + "://127.0.0.1:" + dataServer.getLocalPort());
    }

    /**
     * Returns the relay's bound loopback HTTP control API URI ({@code http://127.0.0.1:<port>}).
     *
     * @return control API base URI
     */
    public URI controlUri() {
        return URI.create("http://127.0.0.1:" + controlServer.getAddress().getPort());
    }

    /**
     * Returns the validated loopback upstream URI this relay forwards to.
     *
     * @return upstream URI
     */
    public URI upstreamUri() {
        return upstreamUri;
    }

    /**
     * Arms a new fault or barrier rule on this relay.
     *
     * @param rule rule definition to register
     * @return the armed rule
     */
    public RelayRule addRule(RelayRule rule) {
        if (rule.barrierName() != null) {
            barriers.computeIfAbsent(rule.barrierName(), BarrierState::new);
        }
        rules.add(rule);
        return rule;
    }

    /**
     * Removes a rule by identifier.
     *
     * @param ruleId rule identifier
     * @return true if a matching rule was removed
     */
    public boolean removeRule(String ruleId) {
        return rules.removeIf(r -> r.id().equals(ruleId));
    }

    /**
     * Waits for a named barrier to be reached by at least one held request or frame.
     *
     * @param barrierName barrier identifier
     * @param timeoutMs maximum wait duration in milliseconds
     * @return true if the barrier was reached before timeout
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean waitForBarrier(String barrierName, long timeoutMs) throws InterruptedException {
        BarrierState state = barriers.computeIfAbsent(barrierName, BarrierState::new);
        return state.awaitReached(timeoutMs);
    }

    /**
     * Releases all requests or frames currently held on a named barrier with the specified action.
     *
     * @param barrierName barrier identifier
     * @param releaseAction release directive ({@code forward}, {@code drop}, or {@code cut})
     * @return number of held waiters released
     */
    public int releaseBarrier(String barrierName, String releaseAction) {
        String action = releaseAction == null || releaseAction.isBlank()
            ? "forward"
            : releaseAction.toLowerCase(Locale.ROOT);
        BarrierState state = barriers.computeIfAbsent(barrierName, BarrierState::new);
        int count = state.release(action);
        for (RelayRule rule : rules) {
            if (barrierName.equals(rule.barrierName())) {
                rule.markBarrierReleased();
            }
        }
        return count;
    }

    /**
     * Cuts active connections matching optional TCP/WebSocket epoch filters using reset or half-close.
     *
     * @param targetEpoch optional TCP epoch filter (null matches all)
     * @param targetWsEpoch optional WebSocket epoch filter (null matches all)
     * @param mode {@code reset} (SO_LINGER=0 abort) or {@code half_close} (shutdownOutput)
     * @param direction {@code both}, {@code client}, or {@code upstream}
     * @return count of affected active connections
     */
    public int cutConnections(Integer targetEpoch, Integer targetWsEpoch, String mode, String direction) {
        String cutMode = mode == null ? "reset" : mode.toLowerCase(Locale.ROOT);
        String dir = direction == null ? "both" : direction.toLowerCase(Locale.ROOT);
        int count = 0;
        for (ActiveConnection conn : activeConnections.values()) {
            if (targetEpoch != null && conn.epoch != targetEpoch) {
                continue;
            }
            if (targetWsEpoch != null && conn.wsEpoch != targetWsEpoch) {
                continue;
            }
            count++;
            recordEvent(conn.epoch, conn.wsEpoch, dir, "manual_cut", null, null, null, null, null, null, cutMode, null);
            if ("half_close".equals(cutMode)) {
                conn.halfClose(dir);
            } else {
                conn.abortReset(dir);
            }
        }
        return count;
    }

    /**
     * Verifies fail-closed hit accounting across all armed rules.
     *
     * @return list of required rules that failed to reach their expected hit count (empty means pass)
     */
    public List<RelayRule> findMissedRules() {
        List<RelayRule> missed = new ArrayList<>();
        for (RelayRule rule : rules) {
            if (rule.required() && !rule.isSatisfied()) {
                missed.add(rule);
            }
        }
        return Collections.unmodifiableList(missed);
    }

    /**
     * Asserts that every required armed rule fired at least its expected number of times, failing closed otherwise.
     *
     * @throws IllegalStateException if one or more required rules did not fire
     */
    public void verifyAllRulesHit() {
        List<RelayRule> missed = findMissedRules();
        if (!missed.isEmpty()) {
            List<String> ids = missed.stream()
                .map(r -> r.id() + "(" + r.action() + " hits=" + r.hitCount() + "/" + r.expectedHits() + ")")
                .toList();
            throw new IllegalStateException("Missed required relay fault triggers: " + ids);
        }
    }

    /**
     * Returns an immutable snapshot of all sanitized relay events recorded since start or last reset.
     *
     * @return chronological event list
     */
    public List<Map<String, Object>> events() {
        return List.copyOf(events);
    }

    /**
     * Returns an immutable snapshot of all currently armed rules.
     *
     * @return rule list
     */
    public List<RelayRule> rules() {
        return List.copyOf(rules);
    }

    /**
     * Clears all armed rules, releases any held barriers with {@code cut}, clears recorded events,
     * and resets WebSocket epoch numbering for the next isolated test case while keeping sockets open.
     */
    public void reset() {
        for (BarrierState barrier : barriers.values()) {
            barrier.release("cut");
        }
        barriers.clear();
        rules.clear();
        events.clear();
        wsEpochSeq.set(0);
    }

    /**
     * Blocks the calling thread until {@link #close()} is called (including via {@code POST /__relay/shutdown}).
     *
     * @throws InterruptedException if interrupted while waiting for shutdown
     */
    public void awaitShutdown() throws InterruptedException {
        closedLatch.await();
    }

    /**
     * Shuts down the data listener, private HTTP control server, active connections, barriers, and worker threads.
     */
    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        try {
            for (BarrierState barrier : barriers.values()) {
                barrier.release("cut");
            }
            for (ActiveConnection conn : activeConnections.values()) {
                conn.abortReset("both");
            }
            activeConnections.clear();
            try {
                dataServer.close();
            } catch (IOException ignored) {
                // Listener already closed.
            }
            controlServer.stop(0);
            executor.shutdownNow();
        } finally {
            closedLatch.countDown();
        }
    }

    /** Accepts incoming loopback TCP connections and dispatches each to a virtual thread. */
    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket client = dataServer.accept();
                client.setTcpNoDelay(true);
                int epoch = epochSeq.incrementAndGet();
                executor.submit(() -> handleClientConnection(epoch, client));
            } catch (IOException ex) {
                if (running.get()) {
                    recordEvent(0, 0, "local", "accept_error", null, null, null, null, null, null, ex.getClass().getSimpleName(), null);
                }
            }
        }
    }

    /**
     * Handles one accepted physical TCP connection through HTTP/1.1 keep-alive requests and optional WebSocket upgrade.
     *
     * @param epoch physical TCP connection epoch
     * @param clientSocket accepted client socket
     */
    private void handleClientConnection(int epoch, Socket clientSocket) {
        ActiveConnection active = new ActiveConnection(epoch, clientSocket);
        activeConnections.put(epoch, active);
        try {
            InputStream clientIn = clientSocket.getInputStream();
            OutputStream clientOut = clientSocket.getOutputStream();
            while (running.get() && !clientSocket.isClosed()) {
                HttpHead req = readHttpHead(clientIn);
                if (req == null) {
                    break;
                }
                String[] parts = req.startLine.split(" ", 3);
                if (parts.length < 2) {
                    writeSimpleHttpResponse(clientOut, 400, "Bad Request");
                    break;
                }
                String method = parts[0];
                String rawTarget = parts[1];
                String pathOnly = stripQuery(rawTarget);
                String upgrade = req.header("upgrade");
                boolean isWsUpgrade = upgrade != null && upgrade.toLowerCase(Locale.ROOT).contains("websocket");

                recordEvent(epoch, 0, DIR_CLIENT_TO_SERVER, isWsUpgrade ? "http_ws_upgrade_req" : "http_req",
                    null, method + " " + pathOnly, null, null, null, null, null, null);

                RelayRule httpRule = matchHttpRule(epoch, method, pathOnly, isWsUpgrade);
                if (httpRule != null) {
                    String action = httpRule.action();
                    if ("reject_ws_upgrade".equals(action) || "fail_http".equals(action)) {
                        recordEvent(epoch, 0, DIR_CLIENT_TO_SERVER, "fault_applied",
                            null, pathOnly, null, null, null, httpRule.id(), action, null);
                        writeSimpleHttpResponse(clientOut, httpRule.httpStatus(), reasonPhrase(httpRule.httpStatus()));
                        httpRule.markApplied();
                        break;
                    }
                    if ("cut_http".equals(action)) {
                        recordEvent(epoch, 0, DIR_CLIENT_TO_SERVER, "fault_applied",
                            null, pathOnly, null, null, null, httpRule.id(), action, null);
                        httpRule.markApplied();
                        active.abortReset("both");
                        break;
                    }
                    if ("hold_http".equals(action)) {
                        String bName = httpRule.barrierName();
                        httpRule.markBarrierReached();
                        httpRule.markApplied();
                        recordEvent(epoch, 0, DIR_CLIENT_TO_SERVER, "barrier_reached",
                            null, pathOnly, null, null, null, httpRule.id(), action, bName);
                        String directive = awaitBarrier(bName);
                        recordEvent(epoch, 0, DIR_CLIENT_TO_SERVER, "barrier_released",
                            null, pathOnly, null, null, null, httpRule.id(), directive, bName);
                        if ("cut".equals(directive)) {
                            active.abortReset("both");
                            break;
                        }
                        if ("drop".equals(directive)) {
                            break;
                        }
                    }
                }

                Socket upstream = active.ensureUpstream(upstreamUri, upstreamSslContext);
                OutputStream upOut = upstream.getOutputStream();
                InputStream upIn = upstream.getInputStream();

                // Forward HTTP request headers with rewritten Host pointing to loopback upstream.
                writeRewrittenRequestHeaders(req, upOut);
                forwardHttpBody(req, clientIn, upOut);
                upOut.flush();

                HttpHead resp = readHttpHead(upIn);
                if (resp == null) {
                    break;
                }
                int statusCode = parseStatusCode(resp.startLine);
                recordEvent(epoch, 0, DIR_SERVER_TO_CLIENT, statusCode == 101 ? "http_ws_upgrade_resp" : "http_resp",
                    null, statusCode + " " + pathOnly, null, null, null, null, null, null);

                clientOut.write(resp.rawHeaderBytes);
                clientOut.flush();

                if (statusCode == 101 && isWsUpgrade) {
                    int wsEpoch = wsEpochSeq.incrementAndGet();
                    active.wsEpoch = wsEpoch;
                    pumpWebSocketDuplex(active, clientIn, clientOut, upIn, upOut);
                    break;
                }

                String accept = req.header("accept");
                boolean isSse = "GET".equalsIgnoreCase(method)
                    && accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream");
                if (isSse) {
                    // Propagate client SSE disconnect immediately to upstream so Kestrel/Spring sees EOF promptly.
                    executor.submit(() -> {
                        try {
                            while (clientIn.read() >= 0) {
                                // Drain unexpected bytes until client EOF.
                            }
                        } catch (IOException ignored) {
                            // Client disconnected.
                        } finally {
                            active.closeQuietly();
                        }
                    });
                }

                boolean keepAlive = forwardHttpResponseBody(method, statusCode, resp, upIn, clientOut);
                if (isSse) {
                    break;
                }
                String reqConn = req.header("connection");
                String respConn = resp.header("connection");
                if (!keepAlive
                        || (reqConn != null && reqConn.toLowerCase(Locale.ROOT).contains("close"))
                        || (respConn != null && respConn.toLowerCase(Locale.ROOT).contains("close"))) {
                    break;
                }
            }
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            activeConnections.remove(epoch);
            active.closeQuietly();
        }
    }

    /**
     * Runs two independent full-duplex WebSocket SignalR frame pumps for an upgraded connection epoch.
     *
     * @param active active socket pair
     * @param clientIn client input stream
     * @param clientOut client output stream
     * @param upIn upstream input stream
     * @param upOut upstream output stream
     */
    private void pumpWebSocketDuplex(
            ActiveConnection active,
            InputStream clientIn,
            OutputStream clientOut,
            InputStream upIn,
            OutputStream upOut) {
        AtomicBoolean negotiatedBinary = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(2);
        executor.submit(() -> {
            try {
                pumpWsDirection(active, DIR_CLIENT_TO_SERVER, true, clientIn, upOut, negotiatedBinary);
            } finally {
                if (active.aborted.get()) {
                    active.abortReset("both");
                } else {
                    active.halfClose("upstream");
                }
                done.countDown();
            }
        });
        executor.submit(() -> {
            try {
                pumpWsDirection(active, DIR_SERVER_TO_CLIENT, false, upIn, clientOut, negotiatedBinary);
            } finally {
                if (active.aborted.get()) {
                    active.abortReset("both");
                } else {
                    active.halfClose("client");
                }
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Pumps WebSocket frames in a single direction while performing SignalR frame-aware reassembly,
     * rule matching, fault injection, and verbatim forwarding for unaffected frames.
     *
     * @param active active socket pair
     * @param direction {@link #DIR_CLIENT_TO_SERVER} or {@link #DIR_SERVER_TO_CLIENT}
     * @param maskOutbound true when re-encoded WS frames must be RFC 6455 masked (client->server)
     * @param in source stream
     * @param out destination stream
     * @param negotiatedBinary shared flag recording when handshake selected MessagePack binary framing
     */
    private void pumpWsDirection(
            ActiveConnection active,
            String direction,
            boolean maskOutbound,
            InputStream in,
            OutputStream out,
            AtomicBoolean negotiatedBinary) {
        SignalRFrame.StreamReassembler reassembler = new SignalRFrame.StreamReassembler(false, true, 0);
        boolean firstDataFrameSeen = false;
        ByteArrayOutputStream coalesceBuf = new ByteArrayOutputStream();
        int coalescedCount = 0;
        RelayRule activeCoalesceRule = null;
        int lastDataOpcode = 1;
        boolean forwardedPrefix = false;
        boolean retainedPrefix = false;

        try {
            while (running.get() && !active.aborted.get()) {
                WsFrame ws = readWsFrame(in);
                if (ws == null) {
                    // A partial coalesce is a missed fault. Never flush it after the peer closed.
                    break;
                }
                // Forward WS control frames (Close=8, Ping=9, Pong=10) untouched.
                if (ws.opcode >= 8) {
                    recordEvent(active.epoch, active.wsEpoch, direction, "ws_control",
                        ws.opcode, null, null, null, ws.payload.length, null, null, null);
                    out.write(ws.rawFrameBytes);
                    out.flush();
                    continue;
                }

                if (ws.opcode == 1 || ws.opcode == 2) {
                    lastDataOpcode = ws.opcode;
                }
                if (!firstDataFrameSeen && ws.payload.length > 0) {
                    firstDataFrameSeen = true;
                    // On stateful replacement WS with MessagePack, the first frame is Sequence (not '{' JSON handshake).
                    if (lastDataOpcode == 2 && ws.payload[0] != '{') {
                        reassembler.setBinaryMode(true);
                        negotiatedBinary.set(true);
                    }
                }
                if (negotiatedBinary.get() && DIR_SERVER_TO_CLIENT.equals(direction)) {
                    reassembler.expectBinaryAfterHandshake();
                }

                List<SignalRFrame> decoded = reassembler.feed(ws.payload);
                for (SignalRFrame frame : decoded) {
                    if (frame.isHandshake() && DIR_CLIENT_TO_SERVER.equals(direction)
                            && frame.handshakeVersion() != null
                            && ("json".equals(frame.handshakeProtocol()) || "messagepack".equals(frame.handshakeProtocol()))) {
                        // Retain only the two reviewed protocol names, never arbitrary handshake input.
                        events.add(Map.of("seq", eventSeq.incrementAndGet(), "epoch", active.epoch,
                            "wsEpoch", active.wsEpoch, "direction", direction, "kind", "hub_handshake",
                            "protocol", frame.handshakeProtocol(), "hubVersion", frame.handshakeVersion(),
                            "timestampNanos", System.nanoTime() - startedNanos));
                    }
                    if (frame.isHandshake() && "messagepack".equalsIgnoreCase(frame.handshakeProtocol())) {
                        negotiatedBinary.set(true);
                    }
                }

                // Once any prefix has escaped verbatim a newly armed rule cannot retroactively intercept
                // that record. Conversely, a retained prefix must finish on the rewrite path even if the
                // rule expires. A WS continuation boundary and a SignalR record boundary are independent.
                boolean inspect = !forwardedPrefix && (retainedPrefix || activeCoalesceRule != null
                    || rules.stream().anyMatch(r -> r.acceptsDirection(active.epoch, active.wsEpoch, direction)));
                boolean partial = !ws.fin || reassembler.bufferedBytes() != 0;
                boolean rewrite = inspect && (retainedPrefix || partial || activeCoalesceRule != null);
                retainedPrefix = inspect && partial;
                forwardedPrefix = !inspect && partial;

                // Claim at dispatch time. A cut, half-close or active coalesce may consume the rest of
                // the batch, so claiming all matches up front could credit faults that never happened.
                for (int i = 0; i < decoded.size(); i++) {
                    SignalRFrame frame = decoded.get(i);
                    RelayRule rule = inspect && activeCoalesceRule == null
                        ? matchFrameRule(active.epoch, active.wsEpoch, direction, frame) : null;
                    recordEvent(active.epoch, active.wsEpoch, direction, "signalr_frame",
                        frame.messageType(), frame.target(), frame.invocationId(), frame.sequenceId(),
                        frame.frameLength(), rule != null ? rule.id() : null,
                        rule != null ? rule.action() : null,
                        rule != null ? rule.barrierName() : null);
                    if (!rewrite) {
                        if (rule == null) {
                            continue;
                        }
                        // The first selected record forces us to split an otherwise untouched WS frame.
                        rewrite = true;
                        for (int j = 0; j < i; j++) {
                            SignalRFrame previous = decoded.get(j);
                            writeWsDataFrame(out, frameOpcode(previous, lastDataOpcode), maskOutbound, previous.rawBytes());
                        }
                        out.flush();
                    }
                    int opcode = frameOpcode(frame, lastDataOpcode);

                    if (activeCoalesceRule != null) {
                        coalesceBuf.write(frame.rawBytes());
                        coalescedCount++;
                        if (coalescedCount >= activeCoalesceRule.coalesceCount()) {
                            writeWsDataFrame(out, opcode, maskOutbound, coalesceBuf.toByteArray());
                            out.flush();
                            activeCoalesceRule.markApplied();
                            coalesceBuf.reset();
                            coalescedCount = 0;
                            activeCoalesceRule = null;
                        }
                        continue;
                    }

                    if (rule == null) {
                        writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                        out.flush();
                        continue;
                    }

                    switch (rule.action()) {
                        case "hold_frame", "hold_ack", "hold_completion" -> {
                            String bName = rule.barrierName();
                            rule.markBarrierReached();
                            rule.markApplied();
                            recordEvent(active.epoch, active.wsEpoch, direction, "barrier_reached",
                                frame.messageType(), frame.target(), frame.invocationId(), frame.sequenceId(),
                                frame.frameLength(), rule.id(), rule.action(), bName);
                            String directive = awaitBarrier(bName);
                            recordEvent(active.epoch, active.wsEpoch, direction, "barrier_released",
                                frame.messageType(), frame.target(), frame.invocationId(), frame.sequenceId(),
                                frame.frameLength(), rule.id(), directive, bName);
                            if ("cut".equals(directive)) {
                                active.abortReset("both");
                                return;
                            }
                            if ("forward".equals(directive)) {
                                writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                                out.flush();
                            }
                        }
                        case "drop_frame" -> rule.markApplied();
                        case "duplicate_frame" -> {
                            writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                            writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                            out.flush();
                            rule.markApplied();
                        }
                        case "corrupt_frame" -> {
                            byte[] corrupted = corruptFrameBytes(frame, rule);
                            writeWsDataFrame(out, opcode, maskOutbound, corrupted);
                            out.flush();
                            rule.markApplied();
                        }
                        case "fragment_bytes" -> {
                            writeFragmentedWsPayload(out, opcode, maskOutbound, frame.rawBytes(), rule);
                            out.flush();
                            rule.markApplied();
                        }
                        case "coalesce_frames" -> {
                            coalesceBuf.write(frame.rawBytes());
                            coalescedCount = 1;
                            activeCoalesceRule = rule;
                        }
                        case "half_close" -> {
                            writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                            out.flush();
                            // The duplex pump's finally block shuts down this output exactly once.
                            rule.markApplied();
                            return;
                        }
                        case "cut_before_frame" -> {
                            recordEvent(active.epoch, active.wsEpoch, direction, "fault_cut_before",
                                frame.messageType(), frame.target(), frame.invocationId(), frame.sequenceId(),
                                frame.frameLength(), rule.id(), rule.action(), rule.barrierName());
                            rule.markApplied();
                            active.abortReset("both");
                            return;
                        }
                        case "cut_after_frame" -> {
                            writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                            out.flush();
                            recordEvent(active.epoch, active.wsEpoch, direction, "fault_cut_after",
                                frame.messageType(), frame.target(), frame.invocationId(), frame.sequenceId(),
                                frame.frameLength(), rule.id(), rule.action(), rule.barrierName());
                            rule.markApplied();
                            active.abortReset("both");
                            return;
                        }
                        default -> {
                            writeWsDataFrame(out, opcode, maskOutbound, frame.rawBytes());
                            out.flush();
                        }
                    }
                }
                if (!rewrite) {
                    out.write(ws.rawFrameBytes);
                    out.flush();
                }
            }
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Selects the appropriate RFC 6455 opcode for re-emitting a SignalR frame.
     *
     * @param frame decoded SignalR frame
     * @param fallbackOpcode last observed WS data opcode
     * @return 1 for JSON text or 2 for MessagePack binary
     */
    private static int frameOpcode(SignalRFrame frame, int fallbackOpcode) {
        if ("messagepack".equals(frame.encoding())) {
            return 2;
        }
        if (frame.isHandshake()) {
            return fallbackOpcode == 2 ? 2 : 1;
        }
        return 1;
    }

    /**
     * Produces a corrupted copy of a SignalR frame according to the rule's corruption mode.
     *
     * @param frame original valid frame
     * @param rule corruption rule
     * @return mutated bytes
     */
    private static byte[] corruptFrameBytes(SignalRFrame frame, RelayRule rule) {
        return switch (rule.corruptMode()) {
            case "custom_hex" -> RawJson.fromHex(rule.corruptHex() == null ? "ff" : rule.corruptHex());
            case "truncate" -> {
                byte[] orig = frame.rawBytes();
                yield Arrays.copyOf(orig, Math.max(1, orig.length / 2));
            }
            case "bad_json" -> "{\"type\":3,\"invocationId\":123,\u001e".getBytes(StandardCharsets.UTF_8);
            case "bad_varint" -> new byte[] { (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x08 };
            default -> {
                byte[] copy = frame.rawBytes();
                if (copy.length > 1) {
                    copy[copy.length / 2] ^= 0x5A;
                } else if (copy.length == 1) {
                    copy[0] ^= 0x5A;
                }
                yield copy;
            }
        };
    }

    /**
     * Writes a SignalR payload split into arbitrary WebSocket fragment frames (opcode then continuation frames).
     *
     * @param out destination output stream
     * @param firstOpcode initial WS opcode (1 or 2)
     * @param mask true to mask client->server fragments
     * @param payload complete SignalR payload bytes
     * @param rule fragmentation rule specifying chunk sizes or uniform slice size
     * @throws IOException if writing fails
     */
    private static void writeFragmentedWsPayload(
            OutputStream out,
            int firstOpcode,
            boolean mask,
            byte[] payload,
            RelayRule rule) throws IOException {
        List<Integer> sizes = rule.chunkSizes();
        int pos = 0;
        int chunkIdx = 0;
        boolean first = true;
        while (pos < payload.length) {
            int size = chunkIdx < sizes.size() ? sizes.get(chunkIdx) : rule.sliceSize();
            chunkIdx++;
            int end = Math.min(payload.length, pos + Math.max(1, size));
            boolean fin = end >= payload.length;
            int opcode = first ? firstOpcode : 0;
            first = false;
            writeRawWsFrame(out, fin, opcode, mask, Arrays.copyOfRange(payload, pos, end));
            out.flush();
            pos = end;
        }
    }

    /**
     * Writes a single complete (FIN=1) RFC 6455 WebSocket data frame.
     *
     * @param out target stream
     * @param opcode 1 (Text) or 2 (Binary)
     * @param mask true for client->server frames
     * @param payload frame payload bytes
     * @throws IOException if writing fails
     */
    private static void writeWsDataFrame(OutputStream out, int opcode, boolean mask, byte[] payload) throws IOException {
        writeRawWsFrame(out, true, opcode, mask, payload);
    }

    /**
     * Encodes and writes an RFC 6455 WebSocket frame header and payload.
     *
     * @param out destination stream
     * @param fin FIN bit
     * @param opcode 4-bit opcode
     * @param mask true to apply a random 4-byte RFC 6455 masking key
     * @param payload unmasked payload bytes
     * @throws IOException if writing fails
     */
    private static void writeRawWsFrame(
            OutputStream out,
            boolean fin,
            int opcode,
            boolean mask,
            byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
        int maskBit = mask ? 0x80 : 0x00;
        int len = payload.length;
        if (len <= 125) {
            frame.write(maskBit | len);
        } else if (len <= 0xFFFF) {
            frame.write(maskBit | 126);
            frame.write((len >>> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(maskBit | 127);
            long l = len;
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) ((l >>> shift) & 0xFF));
            }
        }
        if (mask) {
            byte[] key = new byte[4];
            MASK_RANDOM.nextBytes(key);
            frame.writeBytes(key);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ key[i & 3]);
            }
            frame.writeBytes(masked);
        } else {
            frame.writeBytes(payload);
        }
        out.write(frame.toByteArray());
    }

    /**
     * Reads one complete RFC 6455 WebSocket frame from an input stream, retaining exact raw frame bytes
     * as well as the unmasked payload.
     *
     * @param in source stream
     * @return decoded {@link WsFrame} or null on clean EOF before frame start
     * @throws IOException if the stream ends mid-frame or encounters a socket error
     */
    private static WsFrame readWsFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) {
            return null;
        }
        int b1 = in.read();
        if (b1 < 0) {
            throw new EOFException("Truncated WebSocket frame header");
        }
        ByteArrayOutputStream raw = new ByteArrayOutputStream(128);
        raw.write(b0);
        raw.write(b1);

        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            byte[] ext = readExact(in, 2);
            raw.writeBytes(ext);
            len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
        } else if (len == 127) {
            byte[] ext = readExact(in, 8);
            raw.writeBytes(ext);
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | (ext[i] & 0xFF);
            }
        }
        if (len < 0 || len > 16 * 1024 * 1024) {
            throw new IOException("Unsupported WebSocket frame length: " + len);
        }
        byte[] maskKey = null;
        if (masked) {
            maskKey = readExact(in, 4);
            raw.writeBytes(maskKey);
        }
        byte[] wirePayload = readExact(in, (int) len);
        raw.writeBytes(wirePayload);
        byte[] unmasked = wirePayload;
        if (masked) {
            unmasked = new byte[wirePayload.length];
            for (int i = 0; i < wirePayload.length; i++) {
                unmasked[i] = (byte) (wirePayload[i] ^ maskKey[i & 3]);
            }
        }
        return new WsFrame(fin, opcode, unmasked, raw.toByteArray());
    }

    /**
     * Finds the first matching HTTP-level rule and claims its hit.
     *
     * @param epoch physical TCP epoch
     * @param method HTTP method
     * @param path request path without query
     * @param isWsUpgrade true for WebSocket upgrade requests
     * @return matched rule or null
     */
    private RelayRule matchHttpRule(int epoch, String method, String path, boolean isWsUpgrade) {
        for (RelayRule rule : rules) {
            if (rule.tryMatchHttp(epoch, method, path, isWsUpgrade)) {
                return rule;
            }
        }
        return null;
    }

    /**
     * Finds the first matching SignalR frame-level rule and claims its hit.
     *
     * @param epoch physical TCP epoch
     * @param wsEpoch WebSocket epoch
     * @param direction traffic direction
     * @param frame decoded SignalR frame
     * @return matched rule or null
     */
    private RelayRule matchFrameRule(int epoch, int wsEpoch, String direction, SignalRFrame frame) {
        for (RelayRule rule : rules) {
            if (rule.tryMatchFrame(epoch, wsEpoch, direction, frame)) {
                return rule;
            }
        }
        return null;
    }

    /**
     * Blocks the calling pump thread on a named barrier until released.
     *
     * @param barrierName barrier identifier
     * @return release directive ({@code forward}, {@code drop}, or {@code cut})
     * @throws InterruptedException if interrupted while held
     */
    private String awaitBarrier(String barrierName) throws InterruptedException {
        BarrierState state = barriers.computeIfAbsent(barrierName, BarrierState::new);
        return state.arriveAndWait();
    }

    /**
     * Appends one sanitized event entry to {@link #events}.
     *
     * @param epoch TCP epoch
     * @param wsEpoch WebSocket epoch
     * @param direction traffic direction
     * @param kind event kind label
     * @param messageType optional SignalR message type
     * @param target optional target or path summary
     * @param invocationId optional invocation identifier
     * @param sequenceId optional sequence identifier
     * @param frameLength optional byte length
     * @param ruleId optional matched rule ID
     * @param action optional fault action
     * @param barrierName optional barrier name
     */
    private void recordEvent(
            int epoch,
            int wsEpoch,
            String direction,
            String kind,
            Integer messageType,
            String target,
            String invocationId,
            Long sequenceId,
            Integer frameLength,
            String ruleId,
            String action,
            String barrierName) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("seq", eventSeq.incrementAndGet());
        ev.put("epoch", epoch);
        ev.put("wsEpoch", wsEpoch);
        ev.put("direction", direction);
        ev.put("kind", kind);
        ev.put("messageType", messageType);
        ev.put("target", target);
        ev.put("invocationId", invocationId);
        ev.put("sequenceId", sequenceId);
        ev.put("frameLength", frameLength);
        ev.put("ruleId", ruleId);
        ev.put("action", action);
        ev.put("barrierName", barrierName);
        ev.put("timestampNanos", System.nanoTime() - startedNanos);
        events.add(Collections.unmodifiableMap(ev));
    }

    /** Registers all private loopback HTTP/JSON control API endpoints under {@code /__relay/*}. */
    private void registerControlRoutes() {
        controlServer.createContext("/__relay/", exchange -> {
            try {
                if (controlToken != null && !controlToken.isEmpty()) {
                    String supplied = exchange.getRequestHeaders().getFirst(CONTROL_TOKEN_HEADER);
                    if (!controlToken.equals(supplied)) {
                        sendJson(exchange, 401, Map.of("ok", false, "error", "unauthorized"));
                        return;
                    }
                }
                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();
                if ("/__relay/status".equals(path) && "GET".equals(method)) {
                    Map<String, Object> status = new LinkedHashMap<>();
                    status.put("ok", true);
                    status.put("relayUri", relayUri().toString());
                    status.put("controlUri", controlUri().toString());
                    status.put("upstreamUri", upstreamUri.toString());
                    status.put("activeEpochs", activeConnections.size());
                    status.put("totalEpochs", epochSeq.get());
                    status.put("totalWsEpochs", wsEpochSeq.get());
                    status.put("ruleCount", rules.size());
                    status.put("eventCount", events.size());
                    sendJson(exchange, 200, status);
                } else if ("/__relay/rules".equals(path) && "POST".equals(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    RelayRule rule = RelayRule.fromJson(body, "rule-" + ruleSeq.incrementAndGet());
                    addRule(rule);
                    sendJson(exchange, 200, Map.of("ok", true, "id", rule.id()));
                } else if ("/__relay/rules".equals(path) && "GET".equals(method)) {
                    List<Map<String, Object>> list = rules.stream().map(RelayRule::toStatusMap).toList();
                    sendJson(exchange, 200, Map.of("ok", true, "rules", list));
                } else if (path.startsWith("/__relay/rules/") && "DELETE".equals(method)) {
                    String id = path.substring("/__relay/rules/".length());
                    boolean removed = removeRule(id);
                    sendJson(exchange, removed ? 200 : 404, Map.of("ok", removed, "id", id));
                } else if ("/__relay/barriers/wait".equals(path) && "POST".equals(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    String name = RawJson.optionalString(body, "barrierName");
                    Integer timeout = RawJson.optionalInt(body, "timeoutMs");
                    long timeoutMs = timeout != null ? timeout : 15_000L;
                    boolean reached = waitForBarrier(name, timeoutMs);
                    BarrierState bs = barriers.get(name);
                    int count = bs == null ? 0 : bs.arrivedCount();
                    sendJson(exchange, reached ? 200 : 408,
                        Map.of("ok", reached, "barrierName", name, "reached", reached, "count", count));
                } else if ("/__relay/barriers/release".equals(path) && "POST".equals(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    String name = RawJson.optionalString(body, "barrierName");
                    String action = RawJson.optionalString(body, "action");
                    int released = releaseBarrier(name, action);
                    sendJson(exchange, 200, Map.of("ok", true, "barrierName", name, "releasedCount", released));
                } else if ("/__relay/connections/cut".equals(path) && "POST".equals(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    Integer ep = RawJson.optionalInt(body, "epoch");
                    Integer wsEp = RawJson.optionalInt(body, "wsEpoch");
                    String mode = RawJson.optionalString(body, "mode");
                    String dir = RawJson.optionalString(body, "direction");
                    int affected = cutConnections(ep, wsEp, mode, dir);
                    sendJson(exchange, 200, Map.of("ok", true, "affectedCount", affected));
                } else if ("/__relay/verify".equals(path) && "POST".equals(method)) {
                    List<RelayRule> missed = findMissedRules();
                    List<Map<String, Object>> allRules = rules.stream().map(RelayRule::toStatusMap).toList();
                    if (missed.isEmpty()) {
                        sendJson(exchange, 200, Map.of("ok", true, "rules", allRules));
                    } else {
                        List<Map<String, Object>> missedMaps = missed.stream().map(RelayRule::toStatusMap).toList();
                        sendJson(exchange, 409, Map.of("ok", false, "missedRules", missedMaps, "rules", allRules));
                    }
                } else if ("/__relay/events".equals(path) && "GET".equals(method)) {
                    sendJson(exchange, 200, Map.of("ok", true, "events", events()));
                } else if ("/__relay/reset".equals(path) && "POST".equals(method)) {
                    reset();
                    sendJson(exchange, 200, Map.of("ok", true));
                } else if ("/__relay/shutdown".equals(path) && "POST".equals(method)) {
                    sendJson(exchange, 200, Map.of("ok", true));
                    executor.submit(this::close);
                } else {
                    sendJson(exchange, 404, Map.of("ok", false, "error", "not_found"));
                }
            } catch (Exception ex) {
                try {
                    sendJson(exchange, 400, Map.of("ok", false, "error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
                } catch (IOException ignored) {
                    // Client closed control connection.
                }
            }
        });
    }

    /**
     * Reads and parses a JSON object from an HTTP control request body (returning an empty map for empty bodies).
     *
     * @param exchange HTTP exchange
     * @return parsed JSON object map
     * @throws IOException if reading the request stream fails
     */
    private static Map<String, Object> readJsonBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            return Map.of();
        }
        return RawJson.parseObjectUtf8(bytes);
    }

    /**
     * Writes a UTF-8 JSON response with {@code Cache-Control: no-store} to a control HTTP exchange.
     *
     * @param exchange HTTP exchange
     * @param status HTTP status code
     * @param body JSON-serializable map
     * @throws IOException if writing the response fails
     */
    private static void sendJson(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
        byte[] bytes = RawJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * Reads an HTTP/1.1 request or response head (start line + headers) byte-by-byte up to {@code \r\n\r\n}.
     *
     * @param in source stream
     * @return parsed {@link HttpHead} or null on clean EOF before the first byte
     * @throws IOException if the head is malformed or exceeds 64 KiB
     */
    private static HttpHead readHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(512);
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (raw.size() == 0) {
                    return null;
                }
                throw new EOFException("Truncated HTTP header block");
            }
            raw.write(b);
            if (raw.size() > 65_536) {
                throw new IOException("HTTP header block exceeds 64 KiB");
            }
            if (state == 0 && b == '\r') {
                state = 1;
            } else if (state == 1 && b == '\n') {
                state = 2;
            } else if (state == 2 && b == '\r') {
                state = 3;
            } else if (state == 3 && b == '\n') {
                break;
            } else {
                state = b == '\r' ? 1 : 0;
            }
        }
        byte[] rawBytes = raw.toByteArray();
        String text = new String(rawBytes, StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) {
            throw new IOException("Empty HTTP start line");
        }
        List<String> headerLines = new ArrayList<>();
        Map<String, String> headerMap = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            headerLines.add(line);
            int colon = line.indexOf(':');
            if (colon > 0) {
                String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                headerMap.merge(key, val, (a, bVal) -> a + ", " + bVal);
            }
        }
        return new HttpHead(lines[0], headerLines, headerMap, rawBytes);
    }

    /**
     * Forwards HTTP request headers while rewriting the {@code Host} header to the loopback upstream authority.
     *
     * @param req parsed HTTP request head
     * @param out upstream output stream
     * @throws IOException if writing fails
     */
    private void writeRewrittenRequestHeaders(HttpHead req, OutputStream out) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append(req.startLine).append("\r\n");
        boolean hostWritten = false;
        String upstreamAuthority = upstreamUri.getHost() + ":" + upstreamUri.getPort();
        for (String line : req.headerLines) {
            int colon = line.indexOf(':');
            if (colon > 0 && "host".equalsIgnoreCase(line.substring(0, colon).trim())) {
                sb.append("Host: ").append(upstreamAuthority).append("\r\n");
                hostWritten = true;
            } else {
                sb.append(line).append("\r\n");
            }
        }
        if (!hostWritten) {
            sb.append("Host: ").append(upstreamAuthority).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * Forwards an HTTP request body (Content-Length or chunked) to the upstream stream.
     *
     * @param req parsed request head
     * @param in client input stream
     * @param out upstream output stream
     * @throws IOException if copying fails
     */
    private static void forwardHttpBody(HttpHead req, InputStream in, OutputStream out) throws IOException {
        String te = req.header("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            forwardChunkedBody(in, out);
            return;
        }
        String cl = req.header("content-length");
        if (cl != null) {
            long remaining = Long.parseLong(cl.trim());
            copyExactBytes(in, out, remaining);
        }
    }

    /**
     * Forwards an HTTP response body (including immediately flushed chunked SSE and close-delimited streams).
     *
     * @param method originating HTTP method
     * @param statusCode HTTP response status code
     * @param resp parsed response head
     * @param in upstream input stream
     * @param out client output stream
     * @return true if the connection remains reusable for HTTP/1.1 keep-alive
     * @throws IOException if copying fails
     */
    private static boolean forwardHttpResponseBody(
            String method,
            int statusCode,
            HttpHead resp,
            InputStream in,
            OutputStream out) throws IOException {
        if ("HEAD".equalsIgnoreCase(method) || statusCode == 204 || statusCode == 304 || (statusCode >= 100 && statusCode < 200)) {
            return true;
        }
        String te = resp.header("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            forwardChunkedBody(in, out);
            return true;
        }
        String cl = resp.header("content-length");
        if (cl != null) {
            long remaining = Long.parseLong(cl.trim());
            copyExactBytes(in, out, remaining);
            return true;
        }
        // Close-delimited streaming response (e.g., non-chunked SSE): flush every chunk immediately.
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            out.flush();
        }
        return false;
    }

    /**
     * Forwards an HTTP/1.1 chunked transfer-encoded body while flushing every chunk immediately for SSE/LP responsiveness.
     *
     * @param in source stream
     * @param out destination stream
     * @throws IOException if the chunk stream is malformed or interrupted
     */
    private static void forwardChunkedBody(InputStream in, OutputStream out) throws IOException {
        while (true) {
            byte[] sizeLine = readLineCrlf(in);
            out.write(sizeLine);
            String sizeText = new String(sizeLine, StandardCharsets.ISO_8859_1).trim();
            int semi = sizeText.indexOf(';');
            if (semi >= 0) {
                sizeText = sizeText.substring(0, semi).trim();
            }
            long chunkSize = Long.parseLong(sizeText, 16);
            if (chunkSize == 0) {
                while (true) {
                    byte[] trailer = readLineCrlf(in);
                    out.write(trailer);
                    if (trailer.length == 2 && trailer[0] == '\r' && trailer[1] == '\n') {
                        break;
                    }
                }
                out.flush();
                return;
            }
            copyExactBytes(in, out, chunkSize);
            byte[] crlf = readExact(in, 2);
            out.write(crlf);
            out.flush();
        }
    }

    /**
     * Reads one CRLF-terminated line including its terminating {@code \r\n}.
     *
     * @param in source stream
     * @return raw line bytes ending in {@code \r\n}
     * @throws IOException on premature EOF
     */
    private static byte[] readLineCrlf(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(64);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Unexpected EOF while reading CRLF line");
            }
            line.write(b);
            if (prev == '\r' && b == '\n') {
                return line.toByteArray();
            }
            prev = b;
        }
    }

    /**
     * Copies an exact number of bytes between streams while flushing every read chunk.
     *
     * @param in source stream
     * @param out destination stream
     * @param count exact byte count to copy
     * @throws IOException on EOF before {@code count} bytes or I/O error
     */
    private static void copyExactBytes(InputStream in, OutputStream out, long count) throws IOException {
        byte[] buf = new byte[8192];
        long remaining = count;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n < 0) {
                throw new EOFException("Truncated HTTP body: " + remaining + " bytes remaining");
            }
            out.write(buf, 0, n);
            out.flush();
            remaining -= n;
        }
    }

    /**
     * Reads exactly {@code length} bytes from a stream.
     *
     * @param in source stream
     * @param length exact byte count
     * @return byte array of length {@code length}
     * @throws IOException if EOF occurs early
     */
    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(out, offset, length - offset);
            if (n < 0) {
                throw new EOFException("Expected " + length + " bytes, got " + offset);
            }
            offset += n;
        }
        return out;
    }

    /**
     * Writes a minimal HTTP/1.1 error response with zero body and {@code Connection: close}.
     *
     * @param out client output stream
     * @param status HTTP status code
     * @param reason HTTP reason phrase
     * @throws IOException if writing fails
     */
    private static void writeSimpleHttpResponse(OutputStream out, int status, String reason) throws IOException {
        String resp = "HTTP/1.1 " + status + " " + reason + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /**
     * Parses the numeric status code from an HTTP/1.1 status line.
     *
     * @param statusLine HTTP status line (e.g., {@code HTTP/1.1 101 Switching Protocols})
     * @return numeric HTTP status code
     */
    private static int parseStatusCode(String statusLine) {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) {
            return 500;
        }
        return Integer.parseInt(parts[1]);
    }

    /**
     * Strips any query string from an HTTP request target so tokens are never logged in relay events.
     *
     * @param target raw HTTP request target
     * @return path portion without query string
     */
    private static String stripQuery(String target) {
        int q = target.indexOf('?');
        return q >= 0 ? target.substring(0, q) : target;
    }

    /**
     * Maps common HTTP error status codes to standard reason phrases.
     *
     * @param status HTTP status code
     * @return ASCII reason phrase
     */
    private static String reasonPhrase(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 408 -> "Request Timeout";
            case 409 -> "Conflict";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> "Error";
        };
    }

    /** Parsed HTTP/1.1 start line and headers. */
    private static final class HttpHead {
        /** Raw start line (request line or status line). */
        private final String startLine;
        /** Raw header lines in original order. */
        private final List<String> headerLines;
        /** Lowercase-keyed header lookup map. */
        private final Map<String, String> headers;
        /** Exact raw bytes of the header block including trailing CRLFCRLF. */
        private final byte[] rawHeaderBytes;

        /**
         * Creates a parsed HTTP head descriptor.
         *
         * @param startLine start line text
         * @param headerLines raw header lines
         * @param headers lowercase-keyed header map
         * @param rawHeaderBytes raw wire header bytes
         */
        private HttpHead(String startLine, List<String> headerLines, Map<String, String> headers, byte[] rawHeaderBytes) {
            this.startLine = startLine;
            this.headerLines = headerLines;
            this.headers = headers;
            this.rawHeaderBytes = rawHeaderBytes;
        }

        /**
         * Looks up a header value case-insensitively.
         *
         * @param name header name
         * @return value or null
         */
        private String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** Decoded RFC 6455 WebSocket frame retaining original wire bytes and unmasked payload. */
    private static final class WsFrame {
        /** FIN bit. */
        private final boolean fin;
        /** 4-bit opcode. */
        private final int opcode;
        /** Unmasked payload bytes. */
        private final byte[] payload;
        /** Exact unmodified wire bytes of the WebSocket frame. */
        private final byte[] rawFrameBytes;

        /**
         * Creates a WebSocket frame descriptor.
         *
         * @param fin FIN flag
         * @param opcode RFC 6455 opcode
         * @param payload unmasked payload bytes
         * @param rawFrameBytes exact raw wire bytes
         */
        private WsFrame(boolean fin, int opcode, byte[] payload, byte[] rawFrameBytes) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
            this.rawFrameBytes = rawFrameBytes;
        }
    }

    /** Active client/upstream socket pair owned by one physical relay epoch. */
    private static final class ActiveConnection {
        /** Physical TCP connection epoch. */
        private final int epoch;
        /** Client-facing socket. */
        private final Socket clientSocket;
        /** Whether an explicit abort/reset has already been triggered. */
        private final AtomicBoolean aborted = new AtomicBoolean(false);
        /** Assigned WebSocket epoch (0 while purely HTTP). */
        private volatile int wsEpoch;
        /** Lazily opened upstream socket. */
        private volatile Socket upstreamSocket;

        /**
         * Wraps an accepted client socket for epoch tracking and fault injection.
         *
         * @param epoch physical TCP epoch
         * @param clientSocket accepted client socket
         */
        private ActiveConnection(int epoch, Socket clientSocket) {
            this.epoch = epoch;
            this.clientSocket = clientSocket;
        }

        /**
         * Opens or returns the connected upstream loopback socket, enforcing strict TLS verification for HTTPS/WSS.
         *
         * @param upstreamUri validated loopback upstream URI
         * @param sslContext verified client SSLContext
         * @return connected upstream socket
         * @throws IOException if connecting or TLS handshake fails
         */
        private synchronized Socket ensureUpstream(URI upstreamUri, SSLContext sslContext) throws IOException {
            if (upstreamSocket != null && !upstreamSocket.isClosed()) {
                return upstreamSocket;
            }
            boolean tls = "https".equalsIgnoreCase(upstreamUri.getScheme()) || "wss".equalsIgnoreCase(upstreamUri.getScheme());
            Socket sock;
            if (tls) {
                SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory()
                    .createSocket(upstreamUri.getHost(), upstreamUri.getPort());
                LoopbackTls.enableStrictHostnameVerification(ssl);
                ssl.setTcpNoDelay(true);
                ssl.startHandshake();
                sock = ssl;
            } else {
                sock = new Socket(upstreamUri.getHost(), upstreamUri.getPort());
                sock.setTcpNoDelay(true);
            }
            this.upstreamSocket = sock;
            return sock;
        }

        /**
         * Performs an ordered TCP half-close ({@code shutdownOutput}) on the selected socket(s),
         * falling back to close on TLS sockets that do not support half-close.
         *
         * @param direction {@code both}, {@code client}, or {@code upstream}
         */
        private void halfClose(String direction) {
            if ("both".equals(direction) || "client".equals(direction)) {
                halfCloseOrClose(clientSocket);
            }
            if ("both".equals(direction) || "upstream".equals(direction)) {
                halfCloseOrClose(upstreamSocket);
            }
        }

        /**
         * Shuts down output on a plain TCP socket or closes a TLS socket that does not support half-close.
         *
         * @param socket target socket
         */
        private static void halfCloseOrClose(Socket socket) {
            if (socket == null || socket.isClosed() || socket.isOutputShutdown()) {
                return;
            }
            if (socket instanceof SSLSocket) {
                closeSocketQuietly(socket);
                return;
            }
            try {
                socket.shutdownOutput();
            } catch (IOException | UnsupportedOperationException ignored) {
                closeSocketQuietly(socket);
            }
        }

        /**
         * Performs an ungraceful TCP reset ({@code SO_LINGER=0} abort without sending a WS Close frame).
         *
         * @param direction {@code both}, {@code client}, or {@code upstream}
         */
        private void abortReset(String direction) {
            aborted.set(true);
            if ("both".equals(direction) || "client".equals(direction)) {
                resetSocket(clientSocket);
            }
            if ("both".equals(direction) || "upstream".equals(direction)) {
                resetSocket(upstreamSocket);
            }
        }

        /**
         * Closes both client and upstream sockets quietly during normal teardown.
         */
        private void closeQuietly() {
            closeSocketQuietly(clientSocket);
            closeSocketQuietly(upstreamSocket);
        }

        /**
         * Forces an immediate TCP RST via {@code SO_LINGER=0} and closes the socket.
         *
         * @param socket socket to abort
         */
        private static void resetSocket(Socket socket) {
            if (socket == null) {
                return;
            }
            try {
                socket.setSoLinger(true, 0);
            } catch (IOException ignored) {
                // Best effort before close.
            }
            closeSocketQuietly(socket);
        }

        /**
         * Closes a socket while ignoring close errors.
         *
         * @param socket socket to close
         */
        private static void closeSocketQuietly(Socket socket) {
            if (socket == null) {
                return;
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    /** Named synchronization barrier holding matching HTTP requests or SignalR frames until released. */
    private static final class BarrierState {
        /** Barrier name for diagnostics. */
        private final String name;
        /** Count of waiters that have reached this barrier. */
        private int arrivedCount;
        /** Pending release directive once released, or null while closed. */
        private String releaseAction;

        /**
         * Creates an initially closed barrier.
         *
         * @param name barrier name
         */
        private BarrierState(String name) {
            this.name = name;
        }

        /**
         * Records arrival of a held request/frame and blocks until {@link #release(String)} is called.
         *
         * @return release directive ({@code forward}, {@code drop}, or {@code cut})
         * @throws InterruptedException if interrupted while waiting
         */
        private synchronized String arriveAndWait() throws InterruptedException {
            arrivedCount++;
            notifyAll();
            while (releaseAction == null) {
                wait();
            }
            return releaseAction;
        }

        /**
         * Waits until at least one waiter has reached this barrier or the timeout elapses.
         *
         * @param timeoutMs maximum wait duration in milliseconds
         * @return true if reached
         * @throws InterruptedException if interrupted while waiting
         */
        private synchronized boolean awaitReached(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            while (arrivedCount == 0) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return arrivedCount > 0;
                }
                wait(remainingMs);
            }
            return true;
        }

        /**
         * Releases all threads currently waiting on this barrier with the given action.
         *
         * @param action release directive
         * @return number of waiters that arrived
         */
        private synchronized int release(String action) {
            this.releaseAction = action;
            notifyAll();
            return arrivedCount;
        }

        /**
         * Returns the number of arrivals recorded on this barrier.
         *
         * @return arrival count
         */
        private synchronized int arrivedCount() {
            return arrivedCount;
        }
    }
}
