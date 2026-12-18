package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.McpServerBuilder;
import io.github.izuloom.korda.mcp.server.RunningServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * Getting-started example registering a validated {@code echo} tool on {@link McpServerBuilder},
 * serving it over stdio without Jakarta Servlet, handling one modern MCP request, and draining.
 */
public final class McpServerConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    /** Prevents instantiation of this example entry point. */
    private McpServerConsumer() {}

    /**
     * Runs a minimal modern stdio MCP server with one echo tool and verifies a single invocation.
     *
     * @param args unused command-line arguments
     * @throws Exception if the example fails
     */
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.systemUTC();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Identity identity = new Identity(
                    "d1", "u1", Set.of("mcp:call"), 1L, clock.instant().plusSeconds(300));
            ToolPolicy policy = new AllowEchoPolicy();
            McpServerBuilder builder = new McpServerBuilder(policy, executor, clock);

            ToolDef echo = new ToolDef(
                    new ToolKey("server", "echo", ECHO_VERSION),
                    "Echo bounded text",
                    ECHO_SCHEMA,
                    Optional.empty(),
                    true);
            builder.tool(echo, new EchoHandler());

            PipedInputStream serverIn = new PipedInputStream(65_536);
            PipedOutputStream clientOut = new PipedOutputStream(serverIn);
            PipedInputStream clientIn = new PipedInputStream(65_536);
            PipedOutputStream serverOut = new PipedOutputStream(clientIn);

            RunningServer server = builder.serve(Profile.MODERN_20260728, identity, serverIn, serverOut);
            try (BufferedReader br = new BufferedReader(new InputStreamReader(clientIn, StandardCharsets.UTF_8))) {
                String req = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                        + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                        + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n";
                clientOut.write(req.getBytes(StandardCharsets.UTF_8));
                clientOut.flush();
                String resp = br.readLine();
                if (resp == null || !resp.contains("\"text\":\"ok\"")) {
                    throw new AssertionError("Unexpected response: " + resp);
                }
            } finally {
                clientOut.close();
                server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
                server.close();
            }
            System.out.println("MCP_SERVER_EXAMPLE_OK");
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Policy allowing the {@code echo} tool in this getting-started example. */
    private static final class AllowEchoPolicy implements ToolPolicy {
        /** Exposes only {@code echo}. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return "echo".equals(key.name());
        }

        /** Authorizes only {@code echo}. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(
                    "echo".equals(invocation.request().key().name()) ? Decision.ALLOW : Decision.DENY);
        }
    }

    /** Handler returning {@code "ok"} as a text block. */
    private static final class EchoHandler implements ToolHandler {
        /** Returns a completed echo ToolCall. */
        @Override
        public ToolCall invoke(Invocation invocation) {
            ToolResult result = new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.empty(),
                    Optional.empty());
            return new CompletedCall(result);
        }
    }

    /** Completed ToolCall for synchronous results. */
    private static final class CompletedCall implements ToolCall {
        private final CompletionStage<ToolResult> stage;

        /** Wraps {@code result}. */
        private CompletedCall(ToolResult result) {
            this.stage = CompletableFuture.completedFuture(result).minimalCompletionStage();
        }

        /** Returns the result stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return stage;
        }

        /** Returns an immediately completing progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                /** Completes immediately on positive demand. */
                @Override
                public void request(long n) {
                    if (n <= 0) {
                        subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                    } else {
                        subscriber.onComplete();
                    }
                }

                /** Ignores cancel. */
                @Override
                public void cancel() {}
            });
        }

        /** Reports ALREADY_TERMINAL. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
    }
}
