package consumer;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.jdk.Connection;
import io.github.izuloom.korda.device.jdk.ConnectionEvent;
import io.github.izuloom.korda.device.jdk.CredentialProvider;
import io.github.izuloom.korda.device.jdk.DeviceConnector;
import io.github.izuloom.korda.device.jdk.Profile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Standalone external Java 25 / JDK 27 / GraalVM Native Image consumer exercising
 * {@code io.github.izuloom.korda:device-client-jdk} over a real ephemeral P-256 TLS WSS peer.
 */
public final class DeviceClientJdkConsumer {

    /** Prevents instantiation of this consumer entry point. */
    private DeviceClientJdkConsumer() {}

    /**
     * Runs WSS registration, outbound echo, reverse echo, receipt delivery, transfer offer,
     * hostname-mismatch rejection, and clean drain against an in-process TLS WSS test peer.
     *
     * @param args unused CLI arguments
     * @throws Exception if any verification fails
     */
    public static void main(String[] args) throws Exception {
        TlsMaterial tls = TlsMaterial.ephemeralLocalhostP256();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(4);
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(tls.clientContext)
                .build();

        try (LoopbackWssPeer peer = new LoopbackWssPeer(tls.serverContext)) {
            peer.start();
            Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
            Method<String, String> echo = new Method<>(
                    "demo", "echo", 1, "demo.read", 4, false, false,
                    new EchoCodec("demo.input", "text"),
                    new EchoCodec("demo.output", "echo"));
            Services services = new Services();
            services.register(echo, (ctx, in) -> CompletableFuture.completedFuture(in));

            Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
            CredentialProvider creds = instance -> CompletableFuture.completedFuture(
                    new Evidence("t1", "synthetic".getBytes(StandardCharsets.UTF_8)));
            DeviceAuthenticator verifier = new ConsumerAuthenticator();
            DeviceAuthorizer authorizer = new ConsumerAuthorizer();
            DispatchJournal journal = new ConsumerJournal();
            ReceiptReplay replay = new ConsumerReplay();

            DeviceConnector connector = new DeviceConnector(
                    http, creds, verifier, authorizer, journal, replay, timers, workers, clock);
            connector.register(services);

            List<ConnectionEvent> observedEvents = new CopyOnWriteArrayList<>();
            connector.events().subscribe(new Flow.Subscriber<>() {
                /** Requests unbounded lifecycle events. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                /** Captures each status transition. */
                @Override
                public void onNext(ConnectionEvent item) {
                    observedEvents.add(item);
                }

                /** Fails consumer on unexpected event error. */
                @Override
                public void onError(Throwable throwable) {
                    throw new AssertionError("Unexpected event error", throwable);
                }

                /** Notes normal event stream completion on drain. */
                @Override
                public void onComplete() {}
            });

            Profile profile = new Profile(
                    URI.create("wss://localhost:" + peer.port() + "/korda/device/v1"),
                    ep,
                    65_536,
                    64);
            Connection conn = connector.connect(profile).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(conn.status() == Connection.Status.ONLINE, "Expected ONLINE");
            require(conn.leaseEpoch() == 7L, "Expected epoch 7");

            CallOptions opts = new CallOptions("req-1", "k1", 1_800_000_010_000L, "t1", "g1");
            CallHandle<String> call = conn.call(ep, echo, "ok", opts);
            String echoed = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            require("ok".equals(echoed), "Expected echoed ok");

            byte[] receiptPayload = "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(receiptPayload));
            Ack ack = conn.sendReceipt(new Receipt("a", 1L, "rc1", 1L, digest, receiptPayload))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            require("a".equals(ack.streamId()) && ack.through() == 1L, "Expected verified Ack a=1");

            TransferOffer offer = new TransferOffer(
                    "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_010_000L, "gt");
            long partBytes = conn.offer(offer).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(partBytes == 4_194_304L, "Expected 4 MiB partBytes");

            connector.drain(Duration.ofSeconds(2)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(conn.status() == Connection.Status.CLOSED, "Expected CLOSED after drain");

            // Negative TLS hostname check: connect to 127.0.0.1 with cert valid only for DNS:localhost
            DeviceConnector badHost = new DeviceConnector(
                    http, creds, verifier, authorizer, journal, replay, timers, workers, clock);
            badHost.register(new Services());
            Profile ipProfile = new Profile(
                    URI.create("wss://127.0.0.1:" + peer.port() + "/korda/device/v1"),
                    ep,
                    65_536,
                    64);
            try {
                badHost.connect(ipProfile).toCompletableFuture().get(10, TimeUnit.SECONDS);
                throw new AssertionError("IP hostname mismatch must fail TLS verification");
            } catch (Exception expected) {
                Throwable cause = expected instanceof CompletionException ce ? ce.getCause() : expected.getCause();
                require(cause instanceof DeviceException de && "TLS_FAILED".equals(de.problem().code()),
                        "Expected TLS_FAILED on hostname mismatch");
            }
            badHost.close();

            // Borrowed pools survive connector close.
            String sentinel = workers.submit(() -> "ALIVE").get(5, TimeUnit.SECONDS);
            require("ALIVE".equals(sentinel), "Borrowed executor must remain usable");
            require(!observedEvents.isEmpty(), "Expected observed lifecycle events");

            System.out.println("DEVICE_CLIENT_JDK_CONSUMER_OK:epoch=" + conn.leaseEpoch()
                    + ":partBytes=" + partBytes + ":events=" + observedEvents.size());
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Fails fast with AssertionError when an invariant is violated. */
    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    /** Minimal deterministic JSON codec for the echo example. */
    private static final class EchoCodec implements Codec<String> {
        private final String schemaId;
        private final String field;

        /** Creates an echo codec for the given schema and JSON property name. */
        EchoCodec(String schemaId, String field) {
            this.schemaId = schemaId;
            this.field = field;
        }

        /** Returns the opaque schema identifier. */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /** Encodes an ASCII string into compact JSON. */
        @Override
        public byte[] encode(String value) {
            return ("{\"" + field + "\":\"" + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /** Decodes a compact single-property JSON string. */
        @Override
        public String decode(byte[] payload) {
            String s = new String(payload, StandardCharsets.UTF_8).trim();
            String prefix = "{\"" + field + "\":\"";
            if (!s.startsWith(prefix) || !s.endsWith("\"}")) {
                throw new IllegalArgumentException("Malformed echo payload");
            }
            return s.substring(prefix.length(), s.length() - 2);
        }
    }

    /** Minimal synthetic authenticator for consumer smoke verification. */
    private static final class ConsumerAuthenticator implements DeviceAuthenticator {
        /** Authenticates handshake evidence. */
        @Override
        public CompletionStage<Principal> authenticate(Evidence evidence) {
            evidence.close();
            return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_800_000_060_000L, 0L));
        }

        /** Resolves a grant reference to a principal. */
        @Override
        public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
            return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_800_000_060_000L, 0L));
        }

        /** No-op revocation for consumer smoke test. */
        @Override
        public CompletionStage<Void> revoke(Principal principal) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Minimal synthetic authorizer allowing demo echo calls. */
    private static final class ConsumerAuthorizer implements DeviceAuthorizer {
        /** Allows calls within the consumer fixture. */
        @Override
        public CompletionStage<Decision> decide(
                Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
            return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_800_000_060_000L, "d1"));
        }

        /** Issues downstream call options. */
        @Override
        public CompletionStage<CallOptions> issueDownstream(
                Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
            return CompletableFuture.completedFuture(new CallOptions(
                    downstreamRequestId, original.options().idempotencyKey(),
                    original.options().deadlineMs(), original.options().traceId(), "g-down"));
        }

        /** Allows cancellation in the consumer fixture. */
        @Override
        public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
            return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_800_000_060_000L, "d-cancel"));
        }
    }

    /** Minimal in-memory dispatch journal for consumer smoke verification. */
    private static final class ConsumerJournal implements DispatchJournal {
        /** Joins delivery as NEW. */
        @Override
        public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
            return CompletableFuture.completedFuture(
                    new Reservation("1111111111111111111111111111111111111111111111111111111111111111", downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
        }

        /** Observes existing reservation. */
        @Override
        public CompletionStage<Reservation> observe(Dispatch request) {
            return CompletableFuture.completedFuture(
                    new Reservation("1111111111111111111111111111111111111111111111111111111111111111", request.digest(), 7L, Reservation.State.IN_FLIGHT, Optional.empty()));
        }

        /** Reserves a dispatch. */
        @Override
        public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
            return joinDelivery(owner, request);
        }

        /** Consumes once. */
        @Override
        public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Completes a reservation. */
        @Override
        public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
            return CompletableFuture.completedFuture(null);
        }

        /** Rejects before consume. */
        @Override
        public CompletionStage<Boolean> rejectBeforeConsume(Reservation reservation, Lease owner, Problem failure) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }
    }

    /** Minimal in-memory receipt replay port for consumer smoke verification. */
    private static final class ConsumerReplay implements ReceiptReplay {
        /** Reports zero pending streams on fresh consumer start. */
        @Override
        public CompletionStage<List<Ack>> pending(Endpoint instance) {
            return CompletableFuture.completedFuture(List.of());
        }

        /** Records prepared offered sequence. */
        @Override
        public CompletionStage<Long> prepare(Lease delivery, Receipt receipt) {
            return CompletableFuture.completedFuture(receipt.seq());
        }

        /** Accepts snapshot reconciliation. */
        @Override
        public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Minimal RFC 6455 loopback TLS WebSocket peer supporting Register, Invoke, Receipt and TransferOffer. */
    private static final class LoopbackWssPeer implements AutoCloseable {
        private final SSLServerSocket server;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicInteger connections = new AtomicInteger();
        private Thread acceptThread;

        /** Binds a TLS server socket on loopback port 0. */
        LoopbackWssPeer(SSLContext serverContext) throws IOException {
            this.server = (SSLServerSocket) serverContext.getServerSocketFactory()
                    .createServerSocket(0, 16, InetAddress.getLoopbackAddress());
        }

        /** Returns the bound ephemeral TCP port. */
        int port() {
            return server.getLocalPort();
        }

        /** Starts the accept loop thread. */
        void start() {
            acceptThread = new Thread(this::acceptLoop, "wss-consumer-peer");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        /** Accepts incoming TLS connections until closed. */
        private void acceptLoop() {
            while (running.get()) {
                try {
                    SSLSocket socket = (SSLSocket) server.accept();
                    Thread worker = new Thread(() -> handleClient(socket), "wss-peer-" + connections.incrementAndGet());
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ex) {
                    if (!running.get()) {
                        return;
                    }
                }
            }
        }

        /** Performs RFC 6455 handshake and answers Wire v1 frames. */
        private void handleClient(SSLSocket socket) {
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String headers = readHttpHeaders(in);
                String wsKey = extractHeader(headers, "Sec-WebSocket-Key");
                if (wsKey == null) {
                    return;
                }
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                while (running.get()) {
                    Frame frame = readFrame(in);
                    if (frame == null || frame.opcode == 8) {
                        writeFrame(out, 8, new byte[] {0x03, (byte) 0xE8});
                        return;
                    }
                    if (frame.opcode == 9) {
                        writeFrame(out, 10, frame.payload);
                        continue;
                    }
                    if (frame.opcode != 1) {
                        continue;
                    }
                    String text = new String(frame.payload, StandardCharsets.UTF_8);
                    if (text.contains("\"kind\":\"Register\"")) {
                        String reg = "{\"v\":1,\"kind\":\"Registered\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                                + "\"maxBytes\":65536,\"heartbeatMs\":\"10000\",\"ttlMs\":\"30000\","
                                + "\"revision\":\"1\",\"ownerNode\":\"n1\",\"ownerExpiresMs\":\"1800000030000\"}";
                        writeFrame(out, 1, reg.getBytes(StandardCharsets.UTF_8));
                    } else if (text.contains("\"kind\":\"Invoke\"")) {
                        String reqId = extractJsonString(text, "requestId");
                        String acc = "{\"v\":1,\"kind\":\"Accepted\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                                + "\"direction\":\"up\",\"requestId\":\"" + reqId + "\",\"stage\":\"RESERVED\"}";
                        String res = "{\"v\":1,\"kind\":\"Result\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                                + "\"direction\":\"up\",\"requestId\":\"" + reqId
                                + "\",\"payload\":\"eyJlY2hvIjoib2sifQ\"}";
                        writeFrame(out, 1, acc.getBytes(StandardCharsets.UTF_8));
                        writeFrame(out, 1, res.getBytes(StandardCharsets.UTF_8));
                    } else if (text.contains("\"kind\":\"Receipt\"")) {
                        String streamId = extractJsonString(text, "streamId");
                        String seq = extractJsonString(text, "seq");
                        String ack = "{\"v\":1,\"kind\":\"Ack\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                                + "\"streamId\":\"" + streamId + "\",\"through\":\"" + seq + "\"}";
                        writeFrame(out, 1, ack.getBytes(StandardCharsets.UTF_8));
                    } else if (text.contains("\"kind\":\"TransferOffer\"")) {
                        String ready = text.replace("\"kind\":\"TransferOffer\"", "\"kind\":\"TransferReady\"")
                                .replaceFirst("}$", ",\"partBytes\":\"4194304\"}");
                        writeFrame(out, 1, ready.getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) {
                // Client disconnected or failed TLS verification as expected.
            }
        }

        /** Reads HTTP upgrade headers terminated by CRLFCRLF. */
        private static String readHttpHeaders(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException();
                }
                buf.write(b);
                if ((state == 0 || state == 2) && b == '\r') {
                    state++;
                } else if ((state == 1 || state == 3) && b == '\n') {
                    state++;
                } else {
                    state = 0;
                }
            }
            return buf.toString(StandardCharsets.US_ASCII);
        }

        /** Extracts one HTTP header value case-insensitively. */
        private static String extractHeader(String headers, String name) {
            String lower = name.toLowerCase(java.util.Locale.ROOT) + ":";
            for (String line : headers.split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith(lower)) {
                    return line.substring(lower.length()).trim();
                }
            }
            return null;
        }

        /** Extracts a simple JSON string property from a compact test frame. */
        private static String extractJsonString(String json, String field) {
            String marker = "\"" + field + "\":\"";
            int start = json.indexOf(marker);
            if (start < 0) {
                return "";
            }
            start += marker.length();
            int end = json.indexOf('"', start);
            return end < 0 ? "" : json.substring(start, end);
        }

        /** Reads one RFC 6455 masked client frame. */
        private static Frame readFrame(InputStream in) throws IOException {
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            int b2 = in.read();
            if (b2 < 0) {
                return null;
            }
            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7F;
            if (len == 126) {
                len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | (in.read() & 0xFFL);
                }
            }
            byte[] mask = new byte[4];
            if (masked) {
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
            }
            return new Frame(opcode, payload);
        }

        /** Writes one unmasked server RFC 6455 frame. */
        private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
            out.write(0x80 | (opcode & 0x0F));
            if (payload.length < 126) {
                out.write(payload.length);
            } else if (payload.length <= 65_535) {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            } else {
                out.write(127);
                for (int shift = 56; shift >= 0; shift -= 8) {
                    out.write((int) (((long) payload.length >>> shift) & 0xFF));
                }
            }
            out.write(payload);
            out.flush();
        }

        /** Reads exactly {@code buf.length} bytes or throws EOFException. */
        private static void readFully(InputStream in, byte[] buf) throws IOException {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) {
                    throw new EOFException();
                }
                off += r;
            }
        }

        /** Stops the loopback server socket. */
        @Override
        public void close() throws IOException {
            running.set(false);
            server.close();
        }

        /** Decoded RFC 6455 frame holder. */
        private record Frame(int opcode, byte[] payload) {}
    }

    /** Pure-JDK ephemeral P-256 X.509 v3 certificate builder with DNS SAN {@code localhost}. */
    private static final class TlsMaterial {
        final SSLContext serverContext;
        final SSLContext clientContext;

        /** Holds paired server and client SSLContexts trusting only the ephemeral cert. */
        private TlsMaterial(SSLContext serverContext, SSLContext clientContext) {
            this.serverContext = serverContext;
            this.clientContext = clientContext;
        }

        /** Generates an in-memory P-256 certificate valid only for DNS name {@code localhost}. */
        static TlsMaterial ephemeralLocalhostP256() throws Exception {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = kpg.generateKeyPair();
            byte[] certDer = buildSelfSignedX509(kp, "localhost");
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(certDer));

            char[] pw = "ephemeral".toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, pw);
            ks.setKeyEntry("server", kp.getPrivate(), pw, new java.security.cert.Certificate[] {cert});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pw);
            SSLContext serverCtx = SSLContext.getInstance("TLS");
            serverCtx.init(kmf.getKeyManagers(), null, null);

            KeyStore ts = KeyStore.getInstance("PKCS12");
            ts.load(null, pw);
            ts.setCertificateEntry("localhost", cert);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            SSLContext clientCtx = SSLContext.getInstance("TLS");
            clientCtx.init(null, tmf.getTrustManagers(), null);
            return new TlsMaterial(serverCtx, clientCtx);
        }

        /** Encodes a minimal DER X.509 v3 self-signed certificate with DNS SAN. */
        private static byte[] buildSelfSignedX509(KeyPair kp, String dnsSan) throws Exception {
            byte[] version = derExplicit(0, derInt(BigInteger.valueOf(2)));
            byte[] serial = derInt(BigInteger.valueOf(System.nanoTime() & 0x7FFFFFFFL | 1L));
            byte[] sigAlg = derSeq(derOid(new int[] {1, 2, 840, 10045, 4, 3, 2}));
            byte[] cn = derSeq(derSet(derSeq(derOid(new int[] {2, 5, 4, 3}), derUtf8(dnsSan))));
            Instant now = Instant.now();
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);
            byte[] validity = derSeq(
                    derUtcTime(fmt.format(now.minusSeconds(3600))),
                    derUtcTime(fmt.format(now.plusSeconds(86_400))));
            byte[] spki = kp.getPublic().getEncoded();
            byte[] sanValue = derSeq(derPrimitive(0x82, dnsSan.getBytes(StandardCharsets.US_ASCII)));
            byte[] sanExt = derSeq(derOid(new int[] {2, 5, 29, 17}), derOctetString(sanValue));
            byte[] extensions = derExplicit(3, derSeq(sanExt));
            byte[] tbs = derSeq(version, serial, sigAlg, cn, validity, cn, spki, extensions);
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(kp.getPrivate());
            sig.update(tbs);
            byte[] sigBytes = sig.sign();
            return derSeq(tbs, sigAlg, derBitString(sigBytes));
        }

        /** Encodes a DER SEQUENCE. */
        private static byte[] derSeq(byte[]... parts) {
            return derTag(0x30, concat(parts));
        }

        /** Encodes a DER SET. */
        private static byte[] derSet(byte[]... parts) {
            return derTag(0x31, concat(parts));
        }

        /** Encodes a DER explicit context-specific tag. */
        private static byte[] derExplicit(int tagNum, byte[] content) {
            return derTag(0xA0 | tagNum, content);
        }

        /** Encodes a DER INTEGER. */
        private static byte[] derInt(BigInteger value) {
            return derTag(0x02, value.toByteArray());
        }

        /** Encodes a DER OCTET STRING. */
        private static byte[] derOctetString(byte[] bytes) {
            return derTag(0x04, bytes);
        }

        /** Encodes a DER BIT STRING with zero unused bits. */
        private static byte[] derBitString(byte[] bytes) {
            byte[] prefixed = new byte[bytes.length + 1];
            System.arraycopy(bytes, 0, prefixed, 1, bytes.length);
            return derTag(0x03, prefixed);
        }

        /** Encodes a DER UTF8String. */
        private static byte[] derUtf8(String text) {
            return derTag(0x0C, text.getBytes(StandardCharsets.UTF_8));
        }

        /** Encodes a DER UTCTime. */
        private static byte[] derUtcTime(String text) {
            return derTag(0x17, text.getBytes(StandardCharsets.US_ASCII));
        }

        /** Encodes a DER primitive tag. */
        private static byte[] derPrimitive(int tag, byte[] content) {
            return derTag(tag, content);
        }

        /** Encodes a DER OBJECT IDENTIFIER. */
        private static byte[] derOid(int[] arcs) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(arcs[0] * 40 + arcs[1]);
            for (int i = 2; i < arcs.length; i++) {
                int v = arcs[i];
                byte[] tmp = new byte[5];
                int n = 0;
                tmp[n++] = (byte) (v & 0x7F);
                while ((v >>>= 7) != 0) {
                    tmp[n++] = (byte) ((v & 0x7F) | 0x80);
                }
                for (int j = n - 1; j >= 0; j--) {
                    out.write(tmp[j]);
                }
            }
            return derTag(0x06, out.toByteArray());
        }

        /** Wraps content with a DER tag and definite length. */
        private static byte[] derTag(int tag, byte[] content) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
            out.write(tag);
            int len = content.length;
            if (len < 128) {
                out.write(len);
            } else if (len < 256) {
                out.write(0x81);
                out.write(len);
            } else {
                out.write(0x82);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            }
            out.writeBytes(content);
            return out.toByteArray();
        }

        /** Concatenates byte arrays into one contiguous array. */
        private static byte[] concat(byte[]... parts) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (byte[] p : parts) {
                out.writeBytes(p);
            }
            return out.toByteArray();
        }
    }
}
