package consumer;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.Capabilities;
import io.github.izuloom.korda.mcp.client.Child;
import io.github.izuloom.korda.mcp.client.ChildTarget;
import io.github.izuloom.korda.mcp.client.CredentialSource;
import io.github.izuloom.korda.mcp.client.HttpTarget;
import io.github.izuloom.korda.mcp.client.McpClientFactory;
import io.github.izuloom.korda.mcp.client.McpPeer;
import io.github.izuloom.korda.mcp.client.McpProcessSupervisor;
import io.github.izuloom.korda.mcp.client.ServerSpec;
import io.github.izuloom.korda.mcp.client.Transport;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone external Java consumer exercising all 10 public types of
 * {@code io.github.izuloom.korda:mcp-client} across both {@link Profile#MODERN_20260728} and
 * {@link Profile#LEGACY_20251125} on JVM 25, JDK 27, and GraalVM Native Image.
 */
public final class McpClientConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    /** Prevents instantiation of this standalone consumer entry point. */
    private McpClientConsumer() {}

    /**
     * Runs positive and negative client sessions across both MCP profiles and validates clean drain.
     *
     * @param args unused command-line arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        verifyValueTypes();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            runProfileRoundTrip(Profile.MODERN_20260728, executor);
            runProfileRoundTrip(Profile.LEGACY_20251125, executor);
            verifyMissingSupervisorRefusal(executor);
            System.out.println("MCP_CLIENT_CONSUMER_OK:" + ECHO_VERSION);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies transport target validation, redaction, and capability snapshots. */
    private static void verifyValueTypes() {
        Transport http = new HttpTarget(URI.create("https://mcp.example.invalid/mcp/2026"), "cred_1");
        require("HttpTarget".equals(http.toString()), "HttpTarget redaction");
        Transport child = new ChildTarget("echo_spec");
        require("ChildTarget".equals(child.toString()), "ChildTarget redaction");
        Capabilities caps = new Capabilities(Profile.MODERN_20260728, Set.of("tools/list", "tools/call"));
        require("Capabilities".equals(caps.toString()), "Capabilities redaction");
        require(caps.methods().contains("tools/call"), "Capabilities methods");
    }

    /** Runs connect, double-pass directory list, revision-pinned tool call, and drain for {@code profile}. */
    private static void runProfileRoundTrip(Profile profile, ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity identity = new Identity("d1", "u1", Set.of("mcp:read", "mcp:call"), 1L,
                clock.instant().plusSeconds(300));
        CredentialSource creds = (id, uri, ref) -> CompletableFuture.completedFuture("tok_unused_for_stdio");
        McpProcessSupervisor supervisor = (id, specId, deadline) ->
                CompletableFuture.completedFuture(new InProcessEchoChild(profile, executor));
        ToolPolicy policy = new AllowAllPolicy();
        McpClientFactory factory = new McpClientFactory(creds, Optional.of(supervisor), policy, executor, clock);

        ServerSpec spec = new ServerSpec(
                "local_origin", profile, new ChildTarget("echo_spec"), identity, Duration.ofSeconds(20));
        McpPeer peer = factory.connect(spec).toCompletableFuture().get(10, TimeUnit.SECONDS);
        try {
            require(peer.capabilities().profile() == profile, "Negotiated profile");
            require(peer.capabilities().methods().contains("tools/call"), "Advertised tools/call");
            String rev = peer.directoryRevision();
            require(rev.length() == 32, "192-bit base64url revision length");

            Page<ToolDef> page = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(page.items().size() == 1 && page.next().isEmpty(), "Single echo tool");
            ToolDef echo = page.items().getFirst();
            require("echo".equals(echo.key().name()) && ECHO_VERSION.equals(echo.key().version()),
                    "Exact schema version digest");

            ToolRequest req = new ToolRequest(
                    echo.key(), "{\"text\":\"ok\"}", "call_1", "idem_1", clock.instant().plusSeconds(15));
            ToolCall call = peer.call(req, rev);
            ToolResult result = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(result.outcome() == Outcome.SUCCESS && result.content().size() == 1, "Echo success");
            require(result.content().getFirst().json().contains("\"text\":\"ok\""), "Echo text");

            ToolCall stale = peer.call(req, "stale_revision_token_00000000000");
            ToolResult staleRes = stale.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(staleRes.outcome() == Outcome.REFUSED, "Stale revision must resolve REFUSED");
        } finally {
            peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            peer.close();
        }
    }

    /** Verifies that an absent supervisor refuses child transport before launching anything. */
    private static void verifyMissingSupervisorRefusal(ExecutorService executor) {
        Clock clock = Clock.systemUTC();
        Identity identity = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(60));
        McpClientFactory factory = new McpClientFactory(
                (id, uri, ref) -> CompletableFuture.completedFuture("tok"),
                Optional.empty(),
                new AllowAllPolicy(),
                executor,
                clock);
        ServerSpec spec = new ServerSpec(
                "local_origin", Profile.MODERN_20260728, new ChildTarget("echo_spec"), identity, Duration.ofSeconds(10));
        try {
            factory.connect(spec).toCompletableFuture().join();
            throw new AssertionError("Expected missing supervisor refusal");
        } catch (RuntimeException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            require(cause instanceof McpFailure f && "UNAVAILABLE".equals(f.code()),
                    "Missing supervisor must fail with UNAVAILABLE");
        }
    }

    /** Fails fast with {@link AssertionError} when a consumer check does not hold. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Simple policy double allowing all listed tools in this standalone consumer. */
    private static final class AllowAllPolicy implements ToolPolicy {
        /** Marks every tool key visible in this demo consumer. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return true;
        }

        /** Allows every invocation in this demo consumer. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(Decision.ALLOW);
        }
    }

    /** Minimal in-process piped {@link Child} speaking modern or legacy MCP JSON-RPC over stdio. */
    private static final class InProcessEchoChild implements Child {
        private final PipedInputStream clientReadsStdout;
        private final PipedOutputStream serverWritesStdout;
        private final PipedInputStream serverReadsStdin;
        private final PipedOutputStream clientWritesStdin;
        private final CompletableFuture<Integer> exitFuture = new CompletableFuture<>();
        private final AtomicBoolean stopped = new AtomicBoolean();

        /** Starts the piped echo loop on {@code executor} for {@code profile}. */
        private InProcessEchoChild(Profile profile, ExecutorService executor) {
            try {
                this.clientReadsStdout = new PipedInputStream(65_536);
                this.serverWritesStdout = new PipedOutputStream(clientReadsStdout);
                this.serverReadsStdin = new PipedInputStream(65_536);
                this.clientWritesStdin = new PipedOutputStream(serverReadsStdin);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            executor.execute(() -> serve(profile));
        }

        /** Returns child stdout carrying JSON-RPC responses. */
        @Override
        public InputStream stdout() {
            return clientReadsStdout;
        }

        /** Returns child stdin receiving JSON-RPC requests. */
        @Override
        public OutputStream stdin() {
            return clientWritesStdin;
        }

        /** Returns the shared process exit stage. */
        @Override
        public CompletionStage<Integer> exit() {
            return exitFuture.minimalCompletionStage();
        }

        /** Idempotently stops the in-process echo peer and confirms cleanup. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            stopped.set(true);
            closeQuietly(clientWritesStdin);
            closeQuietly(serverReadsStdin);
            closeQuietly(serverWritesStdout);
            closeQuietly(clientReadsStdout);
            exitFuture.complete(0);
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Closes the in-process child idempotently. */
        @Override
        public void close() {
            stop(Instant.now().plusSeconds(5));
        }

        /** Serves minimal MCP JSON-RPC requests for {@code profile} until stdin EOF or stop. */
        private void serve(Profile profile) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(serverReadsStdin, StandardCharsets.UTF_8))) {
                String line;
                while (!stopped.get() && (line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    String reply = handleLine(profile, line);
                    if (reply != null) {
                        serverWritesStdout.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                        serverWritesStdout.flush();
                    }
                }
            } catch (IOException ignored) {
                // Stream closed during shutdown.
            } finally {
                closeQuietly(serverWritesStdout);
                exitFuture.complete(0);
            }
        }

        /** Handles one JSON-RPC request line for the configured MCP profile. */
        private static String handleLine(Profile profile, String line) {
            String idRaw = extractRawId(line);
            if (idRaw == null) {
                return null; // Notification
            }
            if (line.contains("\"server/discover\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                        + ",\"result\":{\"supportedVersions\":[\"2026-07-28\"],"
                        + "\"capabilities\":{\"tools\":{}}}}";
            }
            if (line.contains("\"initialize\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                        + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                        + "\"capabilities\":{\"tools\":{\"listChanged\":false}},"
                        + "\"serverInfo\":{\"name\":\"fixture\",\"version\":\"1\"}}}";
            }
            if (line.contains("\"tools/list\"")) {
                if (profile == Profile.MODERN_20260728) {
                    return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                            + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                            + "\"inputSchema\":" + ECHO_SCHEMA + "}],\"resultType\":\"complete\"}}";
                }
                return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                        + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                        + "\"inputSchema\":" + ECHO_SCHEMA + "}]}}";
            }
            if (line.contains("\"tools/call\"")) {
                if (profile == Profile.MODERN_20260728) {
                    return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                            + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                            + "\"isError\":false,\"resultType\":\"complete\"}}";
                }
                return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                        + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"isError\":false}}";
            }
            return "{\"jsonrpc\":\"2.0\",\"id\":" + idRaw
                    + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
        }

        /** Extracts the raw JSON token for top-level {@code "id"} preserving string vs integer type. */
        private static String extractRawId(String json) {
            int idx = json.indexOf("\"id\"");
            if (idx < 0) {
                return null;
            }
            int colon = json.indexOf(':', idx + 4);
            if (colon < 0) {
                return null;
            }
            int p = colon + 1;
            while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
                p++;
            }
            if (p >= json.length()) {
                return null;
            }
            if (json.charAt(p) == '"') {
                int end = json.indexOf('"', p + 1);
                return end > p ? json.substring(p, end + 1) : null;
            }
            int end = p;
            while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
                end++;
            }
            return end > p ? json.substring(p, end) : null;
        }

        /** Closes a stream silently during shutdown. */
        private static void closeQuietly(AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Ignore close failures during cleanup.
            }
        }
    }
}
