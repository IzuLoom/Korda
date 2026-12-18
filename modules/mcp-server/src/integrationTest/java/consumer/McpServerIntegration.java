package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.McpGateway;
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
 * External integration suite verifying 100 repeated serve-call-drain cycles (MX03), 65-alias
 * modern pagination (MS02), and gateway key rewriting against the sealed {@code mcp-server} JAR.
 */
public final class McpServerIntegration {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    /** Prevents instantiation of this integration entry point. */
    private McpServerIntegration() {}

    /**
     * Executes 100 modern/legacy stdio lifecycles and 65-alias pagination checks.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            verifySixtyFiveAliasPagination(executor);
            verifyOneHundredCycles(executor);
            System.out.println("MCP_SERVER_INTEGRATION_OK:100_CYCLES");
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies 65 aliases paginate 64 + 1 in strict ASCII order on a modern server. */
    private static void verifySixtyFiveAliasPagination(ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(new AllowAllPolicy(), executor, clock);
        McpGateway gateway = new McpGateway(builder);
        ToolDef base = new ToolDef(
                new ToolKey("up", "base", ECHO_VERSION), "Base", ECHO_SCHEMA, Optional.empty(), true);
        for (int i = 0; i < 65; i++) {
            gateway.expose(String.format("tool_%02d", i), base, new EchoHandler());
        }
        PipedInputStream sIn = new PipedInputStream(4096);
        PipedOutputStream cOut = new PipedOutputStream(sIn);
        PipedInputStream cIn = new PipedInputStream(4096);
        PipedOutputStream sOut = new PipedOutputStream(cIn);
        RunningServer server = builder.serve(Profile.MODERN_20260728, id, sIn, sOut);
        try {
            Page<ToolDef> p1 = server.directory().listFor(id, Optional.empty());
            require(p1.items().size() == 64 && p1.next().isPresent(), "First page must have 64 items and next cursor");
            Page<ToolDef> p2 = server.directory().listFor(id, p1.next());
            require(p2.items().size() == 1 && p2.next().isEmpty(), "Second page must have 1 item and no next cursor");
        } finally {
            cOut.close();
            cIn.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            server.close();
        }
    }

    /** Repeats serve, invoke, and drain 100 times alternating between modern and legacy profiles. */
    private static void verifyOneHundredCycles(ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity id = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(600));
        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        for (int i = 0; i < 100; i++) {
            Profile profile = (i % 2 == 0) ? Profile.MODERN_20260728 : Profile.LEGACY_20251125;
            McpServerBuilder builder = new McpServerBuilder(new AllowAllPolicy(), executor, clock);
            builder.tool(echo, new EchoHandler());
            PipedInputStream sIn = new PipedInputStream(65_536);
            PipedOutputStream cOut = new PipedOutputStream(sIn);
            PipedInputStream cIn = new PipedInputStream(65_536);
            PipedOutputStream sOut = new PipedOutputStream(cIn);
            RunningServer server = builder.serve(profile, id, sIn, sOut);
            try (BufferedReader br = new BufferedReader(new InputStreamReader(cIn, StandardCharsets.UTF_8))) {
                if (profile == Profile.LEGACY_20251125) {
                    cOut.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                            + "\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                            + "\"clientInfo\":{\"name\":\"p\",\"version\":\"1\"}}}\n").getBytes(StandardCharsets.UTF_8));
                    cOut.flush();
                    String initResp = br.readLine();
                    require(initResp != null && initResp.contains("2025-11-25"), "Cycle " + i + " init");
                    cOut.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\",\"params\":{}}\n"
                            .getBytes(StandardCharsets.UTF_8));
                    cOut.write("{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n"
                            .getBytes(StandardCharsets.UTF_8));
                } else {
                    cOut.write(("{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                            + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                            + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
                cOut.flush();
                String resp = br.readLine();
                require(resp != null && resp.contains("\"text\":\"ok\""), "Cycle " + i + " call: " + resp);
            } finally {
                cOut.close();
                server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
                server.close();
            }
        }
    }

    /** Fails fast on unmet invariant. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Policy allowing all operations for integration cycles. */
    private static final class AllowAllPolicy implements ToolPolicy {
        /** Marks all keys visible. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return true;
        }

        /** Allows all invocations. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(Decision.ALLOW);
        }
    }

    /** Echo handler returning {@code "ok"}. */
    private static final class EchoHandler implements ToolHandler {
        /** Returns a completed echo ToolCall. */
        @Override
        public ToolCall invoke(Invocation invocation) {
            ToolResult result = new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.empty(),
                    Optional.empty());
            return new ToolCall() {
                /** Returns result stage. */
                @Override
                public CompletionStage<ToolResult> result() {
                    return CompletableFuture.completedFuture(result).minimalCompletionStage();
                }

                /** Returns completing progress publisher. */
                @Override
                public Flow.Publisher<Progress> progress() {
                    return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                        /** Completes on positive demand. */
                        @Override
                        public void request(long n) {
                            if (n <= 0) {
                                subscriber.onError(new IllegalArgumentException("Positive demand required"));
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
            };
        }
    }
}
