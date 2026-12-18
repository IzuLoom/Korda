package consumer;

import io.github.izuloom.korda.mcp.Block;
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
import io.github.izuloom.korda.mcp.client.McpClientFactory;
import io.github.izuloom.korda.mcp.client.McpPeer;
import io.github.izuloom.korda.mcp.client.ServerSpec;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * External integration suite exercising {@code io.github.izuloom.korda:mcp-client} across 100
 * repeated connect-list-call-drain cycles (MX03), resources and prompts (ML05), and both protocol
 * profiles without source access.
 */
public final class McpClientIntegration {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    /** Prevents instantiation of this integration entry point. */
    private McpClientIntegration() {}

    /**
     * Executes MX03 100-cycle lifetime verification plus ML05 resource and prompt round-trips on
     * both {@link Profile#MODERN_20260728} and {@link Profile#LEGACY_20251125}.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            verifyResourcesAndPrompts(Profile.MODERN_20260728, executor);
            verifyResourcesAndPrompts(Profile.LEGACY_20251125, executor);
            verifyOneHundredCycles(executor);
            System.out.println("MCP_CLIENT_INTEGRATION_OK:100_CYCLES");
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies resource listing/reading and prompt listing/getting for {@code profile}. */
    private static void verifyResourcesAndPrompts(Profile profile, ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("read", "call"), 1L, clock.instant().plusSeconds(300));
        McpClientFactory factory = new McpClientFactory(
                (ident, uri, ref) -> CompletableFuture.completedFuture("tok"),
                Optional.of((ident, specId, dl) -> CompletableFuture.completedFuture(new FullChild(profile, executor))),
                new AllowAllPolicy(),
                executor,
                clock);
        McpPeer peer = factory.connect(new ServerSpec(
                "local_origin", profile, new ChildTarget("full_spec"), id, Duration.ofSeconds(20)))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        try {
            Page<URI> resources = peer.listResources(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(resources.items().equals(List.of(URI.create("korda:sample"))), "Resource list");
            List<Block> readBlocks = peer.readResource(URI.create("korda:sample"))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(readBlocks.size() == 1 && readBlocks.getFirst().json().contains("\"text\":\"sample\""),
                    "Resource read");

            Page<String> prompts = peer.listPrompts(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(prompts.items().equals(List.of("welcome")), "Prompt list");
            List<Block> promptBlocks = peer.getPrompt("welcome", Map.of("name", "A"))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(promptBlocks.size() == 1 && promptBlocks.getFirst().json().contains("Hi A"),
                    "Prompt get");
        } finally {
            peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            peer.close();
        }
    }

    /** Repeats connect, list, call, and drain 100 times verifying zero leaked child handles. */
    private static void verifyOneHundredCycles(ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        AtomicInteger liveChildren = new AtomicInteger();
        Identity id = new Identity("d1", "u1", Set.of("read", "call"), 1L, clock.instant().plusSeconds(600));
        McpClientFactory factory = new McpClientFactory(
                (ident, uri, ref) -> CompletableFuture.completedFuture("tok"),
                Optional.of((ident, specId, dl) -> {
                    liveChildren.incrementAndGet();
                    Profile p = (liveChildren.get() % 2 == 0) ? Profile.LEGACY_20251125 : Profile.MODERN_20260728;
                    return CompletableFuture.completedFuture(new FullChild(p, executor, liveChildren::decrementAndGet));
                }),
                new AllowAllPolicy(),
                executor,
                clock);
        for (int i = 0; i < 100; i++) {
            Profile profile = (i % 2 == 0) ? Profile.MODERN_20260728 : Profile.LEGACY_20251125;
            ServerSpec spec = new ServerSpec(
                    "cycle_origin", profile, new ChildTarget("cycle_spec"), id, Duration.ofSeconds(15));
            McpPeer peer = factory.connect(spec).toCompletableFuture().get(10, TimeUnit.SECONDS);
            String rev = peer.directoryRevision();
            Page<ToolDef> tools = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            ToolDef echo = tools.items().getFirst();
            ToolCall call = peer.call(
                    new ToolRequest(echo.key(), "{\"text\":\"ok\"}", "c_" + i, "k_" + i, clock.instant().plusSeconds(10)),
                    rev);
            ToolResult res = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(res.outcome() == Outcome.SUCCESS, "Cycle " + i + " outcome");
            peer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            peer.close();
        }
        require(liveChildren.get() == 0, "Expected zero leaked children after 100 cycles, saw " + liveChildren.get());
    }

    /** Fails fast when an integration invariant does not hold. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Policy allowing all visible operations for integration testing. */
    private static final class AllowAllPolicy implements ToolPolicy {
        /** Allows visibility of all keys. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return true;
        }

        /** Allows execution of all invocations. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(Decision.ALLOW);
        }
    }

    /** Piped test child implementing tools, resources, and prompts for both MCP profiles. */
    private static final class FullChild implements Child {
        private final PipedInputStream outRead;
        private final PipedOutputStream outWrite;
        private final PipedInputStream inRead;
        private final PipedOutputStream inWrite;
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final Runnable onStop;

        /** Creates a full child without a custom stop counter hook. */
        private FullChild(Profile profile, ExecutorService executor) {
            this(profile, executor, () -> {});
        }

        /** Creates a full child invoking {@code onStop} exactly once on cleanup. */
        private FullChild(Profile profile, ExecutorService executor, Runnable onStop) {
            this.onStop = onStop;
            try {
                this.outRead = new PipedInputStream(65_536);
                this.outWrite = new PipedOutputStream(outRead);
                this.inRead = new PipedInputStream(65_536);
                this.inWrite = new PipedOutputStream(inRead);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            executor.execute(() -> serve(profile));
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

        /** Stops the child idempotently and invokes {@code onStop} once. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            if (stopped.compareAndSet(false, true)) {
                onStop.run();
            }
            closeQuietly(inWrite);
            closeQuietly(inRead);
            closeQuietly(outWrite);
            closeQuietly(outRead);
            exit.complete(0);
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Closes the child idempotently. */
        @Override
        public void close() {
            stop(Instant.now().plusSeconds(5));
        }

        /** Serves MCP tools, resources, and prompts over piped stdio. */
        private void serve(Profile profile) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(inRead, StandardCharsets.UTF_8))) {
                String line;
                while (!stopped.get() && (line = br.readLine()) != null) {
                    String id = extractRawId(line);
                    if (id == null) {
                        continue;
                    }
                    String reply = replyFor(profile, id, line);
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

        /** Produces a JSON-RPC reply for {@code line}. */
        private static String replyFor(Profile profile, String id, String line) {
            boolean modern = profile == Profile.MODERN_20260728;
            String rt = modern ? ",\"resultType\":\"complete\"" : "";
            if (line.contains("\"server/discover\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"supportedVersions\":[\"2026-07-28\"],"
                        + "\"capabilities\":{\"tools\":{},\"resources\":{},\"prompts\":{}}}}";
            }
            if (line.contains("\"initialize\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                        + "\"capabilities\":{\"tools\":{\"listChanged\":false},\"resources\":{},\"prompts\":{}},"
                        + "\"serverInfo\":{\"name\":\"fixture\",\"version\":\"1\"}}}";
            }
            if (line.contains("\"tools/list\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[{\"name\":\"echo\","
                        + "\"description\":\"Echo\",\"inputSchema\":" + ECHO_SCHEMA + "}]" + rt + "}}";
            }
            if (line.contains("\"tools/call\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"isError\":false" + rt + "}}";
            }
            if (line.contains("\"resources/list\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"resources\":[{\"uri\":\"korda:sample\",\"name\":\"sample\","
                        + "\"mimeType\":\"text/plain\"}]" + rt + "}}";
            }
            if (line.contains("\"resources/read\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"contents\":[{\"uri\":\"korda:sample\",\"mimeType\":\"text/plain\","
                        + "\"text\":\"sample\"}]" + rt + "}}";
            }
            if (line.contains("\"prompts/list\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"prompts\":[{\"name\":\"welcome\",\"description\":\"Greet\","
                        + "\"arguments\":[{\"name\":\"name\",\"required\":true}]}]" + rt + "}}";
            }
            if (line.contains("\"prompts/get\"")) {
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"messages\":[{\"role\":\"user\",\"content\":{\"type\":\"text\",\"text\":\"Hi A\"}}]"
                        + rt + "}}";
            }
            return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
        }

        /** Extracts raw typed JSON-RPC ID token or null for notifications. */
        private static String extractRawId(String json) {
            int idx = json.indexOf("\"id\"");
            if (idx < 0) {
                return null;
            }
            int colon = json.indexOf(':', idx + 4);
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

        /** Silently closes a stream during cleanup. */
        private static void closeQuietly(AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Ignore close failures.
            }
        }
    }
}
