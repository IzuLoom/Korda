package consumer;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.Child;
import io.github.izuloom.korda.mcp.client.ChildTarget;
import io.github.izuloom.korda.mcp.client.CredentialSource;
import io.github.izuloom.korda.mcp.client.McpClientFactory;
import io.github.izuloom.korda.mcp.client.McpPeer;
import io.github.izuloom.korda.mcp.client.McpProcessSupervisor;
import io.github.izuloom.korda.mcp.client.ServerSpec;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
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
 * Getting-started example demonstrating how to connect an {@link McpPeer}, traverse its tool
 * directory, execute a revision-pinned tool call, and drain cleanly.
 */
public final class McpClientConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    /** Prevents instantiation of this example entry point. */
    private McpClientConsumer() {}

    /**
     * Connects to a supervised modern MCP echo peer, invokes {@code echo}, and drains cleanly.
     *
     * @param args unused command-line arguments
     * @throws Exception if the example fails
     */
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.systemUTC();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            Identity identity = new Identity(
                    "d1", "u1", Set.of("mcp:read", "mcp:call"), 1L, clock.instant().plusSeconds(300));
            CredentialSource credentials = (id, uri, ref) -> CompletableFuture.completedFuture("unused");
            McpProcessSupervisor supervisor = (id, specId, deadline) ->
                    CompletableFuture.completedFuture(new EchoChild(executor));
            ToolPolicy policy = new AllowEchoPolicy();

            McpClientFactory factory = new McpClientFactory(
                    credentials, Optional.of(supervisor), policy, executor, clock);
            ServerSpec spec = new ServerSpec(
                    "local_origin",
                    Profile.MODERN_20260728,
                    new ChildTarget("echo_spec"),
                    identity,
                    Duration.ofSeconds(20));

            McpPeer peer = factory.connect(spec).toCompletableFuture().get(10, TimeUnit.SECONDS);
            try {
                String revision = peer.directoryRevision();
                Page<ToolDef> tools = peer.listTools(Optional.empty())
                        .toCompletableFuture().get(10, TimeUnit.SECONDS);
                ToolDef echo = tools.items().getFirst();

                ToolRequest request = new ToolRequest(
                        echo.key(), "{\"text\":\"ok\"}", "call_1", "idem_1", clock.instant().plusSeconds(15));
                ToolCall call = peer.call(request, revision);
                ToolResult result = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
                if (result.outcome() != Outcome.SUCCESS) {
                    throw new AssertionError("Expected SUCCESS, saw " + result.outcome());
                }
            } finally {
                peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
                peer.close();
            }
            System.out.println("MCP_CLIENT_EXAMPLE_OK");
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Policy allowing the {@code echo} tool for this standalone example. */
    private static final class AllowEchoPolicy implements ToolPolicy {
        /** Returns true when {@code key.name()} equals {@code "echo"}. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return "echo".equals(key.name());
        }

        /** Allows execution of the visible {@code echo} tool. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(
                    "echo".equals(invocation.request().key().name()) ? Decision.ALLOW : Decision.DENY);
        }
    }

    /** Minimal piped child speaking modern MCP {@code 2026-07-28} for this example. */
    private static final class EchoChild implements Child {
        private final PipedInputStream outRead;
        private final PipedOutputStream outWrite;
        private final PipedInputStream inRead;
        private final PipedOutputStream inWrite;
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();
        private final AtomicBoolean stopped = new AtomicBoolean();

        /** Creates and starts the in-process piped echo loop. */
        private EchoChild(ExecutorService executor) {
            try {
                this.outRead = new PipedInputStream(65_536);
                this.outWrite = new PipedOutputStream(outRead);
                this.inRead = new PipedInputStream(65_536);
                this.inWrite = new PipedOutputStream(inRead);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            executor.execute(this::runLoop);
        }

        /** Returns child stdout. */
        @Override
        public InputStream stdout() {
            return outRead;
        }

        /** Returns child stdin. */
        @Override
        public OutputStream stdin() {
            return inWrite;
        }

        /** Returns child exit stage. */
        @Override
        public CompletionStage<Integer> exit() {
            return exit.minimalCompletionStage();
        }

        /** Stops the piped echo loop and confirms cleanup. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            stopped.set(true);
            closeQuietly(inWrite);
            closeQuietly(inRead);
            closeQuietly(outWrite);
            closeQuietly(outRead);
            exit.complete(0);
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Closes the example child handle. */
        @Override
        public void close() {
            stop(Instant.now().plusSeconds(5));
        }

        /** Processes modern MCP JSON-RPC requests until stopped. */
        private void runLoop() {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(inRead, StandardCharsets.UTF_8))) {
                String line;
                while (!stopped.get() && (line = br.readLine()) != null) {
                    int idx = line.indexOf("\"id\"");
                    if (idx < 0) {
                        continue;
                    }
                    int colon = line.indexOf(':', idx + 4);
                    int p = colon + 1;
                    while (p < line.length() && Character.isWhitespace(line.charAt(p))) {
                        p++;
                    }
                    String id;
                    if (line.charAt(p) == '"') {
                        id = line.substring(p, line.indexOf('"', p + 1) + 1);
                    } else {
                        int e = p;
                        while (e < line.length() && (Character.isDigit(line.charAt(e)) || line.charAt(e) == '-')) {
                            e++;
                        }
                        id = line.substring(p, e);
                    }
                    String reply;
                    if (line.contains("\"server/discover\"")) {
                        reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"supportedVersions\":[\"2026-07-28\"],"
                                + "\"capabilities\":{\"tools\":{}}}}";
                    } else if (line.contains("\"tools/list\"")) {
                        reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                                + "\"inputSchema\":" + ECHO_SCHEMA + "}],\"resultType\":\"complete\"}}";
                    } else {
                        reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                                + "\"isError\":false,\"resultType\":\"complete\"}}";
                    }
                    outWrite.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                    outWrite.flush();
                }
            } catch (IOException ignored) {
                // Closed on shutdown.
            } finally {
                closeQuietly(outWrite);
                exit.complete(0);
            }
        }

        /** Silently closes a stream during cleanup. */
        private static void closeQuietly(AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }
}
