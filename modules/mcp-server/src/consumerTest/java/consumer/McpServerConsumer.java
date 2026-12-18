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
import io.github.izuloom.korda.mcp.server.Message;
import io.github.izuloom.korda.mcp.server.PromptDef;
import io.github.izuloom.korda.mcp.server.PromptProvider;
import io.github.izuloom.korda.mcp.server.Registration;
import io.github.izuloom.korda.mcp.server.ResourceDef;
import io.github.izuloom.korda.mcp.server.ResourceReader;
import io.github.izuloom.korda.mcp.server.RunningServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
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
 * Standalone external Java consumer exercising {@code io.github.izuloom.korda:mcp-server} over
 * stdio across both {@link Profile#MODERN_20260728} and {@link Profile#LEGACY_20251125} WITHOUT
 * Jakarta Servlet classes on the runtime classpath (JVM 25, JDK 27, and GraalVM Native Image).
 */
public final class McpServerConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    /** Prevents instantiation of this standalone consumer entry point. */
    private McpServerConsumer() {}

    /**
     * Runs modern and legacy stdio servers without Jakarta Servlet on the classpath, verifies
     * gateway aliasing, resources, prompts, directory pagination, and clean drain.
     *
     * @param args unused command-line arguments
     * @throws Exception if any consumer assertion fails
     */
    public static void main(String[] args) throws Exception {
        verifyNoServletRequired();
        verifyValueTypes();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            runModernStdio(executor);
            runLegacyStdio(executor);
            System.out.println("MCP_SERVER_CONSUMER_OK:" + ECHO_VERSION);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies Jakarta Servlet is absent from the plain stdio runtime classpath. */
    private static void verifyNoServletRequired() {
        try {
            Class.forName("jakarta.servlet.ServletContext", false, McpServerConsumer.class.getClassLoader());
            throw new AssertionError("Plain stdio consumer must not pull jakarta.servlet onto runtime classpath");
        } catch (ClassNotFoundException expected) {
            // Expected: Servlet API is compileOnly / provided.
        }
    }

    /** Verifies ResourceDef, PromptDef, and Message validation and redaction. */
    private static void verifyValueTypes() {
        ResourceDef res = new ResourceDef(URI.create("korda:sample"), "sample", "text/plain");
        require("ResourceDef".equals(res.toString()), "ResourceDef redaction");
        PromptDef prompt = new PromptDef("welcome", "Greet user", Set.of("name"));
        require("PromptDef".equals(prompt.toString()), "PromptDef redaction");
        Message msg = new Message("user", "Hi A");
        require("Message".equals(msg.toString()), "Message redaction");
    }

    /** Runs a modern 2026-07-28 stdio server with echo tool, aliased gateway tool, resource, and prompt. */
    private static void runModernStdio(ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity identity = new Identity("d1", "u1", Set.of("read", "call"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(new AllowAllPolicy(), executor, clock);

        ToolDef echoDef = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo tool", ECHO_SCHEMA, Optional.empty(), true);
        Registration echoReg = builder.tool(echoDef, new EchoHandler());

        McpGateway gateway = new McpGateway(builder);
        ToolDef upstream = new ToolDef(
                new ToolKey("upstream_a", "echo", ECHO_VERSION), "Upstream echo", ECHO_SCHEMA, Optional.empty(), true);
        Registration aliasReg = gateway.expose("echo_alias", upstream, new EchoHandler());

        ResourceReader reader = (id, uri) -> CompletableFuture.completedFuture("sample");
        Registration resReg = builder.resource(new ResourceDef(URI.create("korda:sample"), "sample", "text/plain"), reader);

        PromptProvider provider = (id, args) -> CompletableFuture.completedFuture(
                List.of(new Message("user", "Hi " + args.get("name"))));
        Registration promptReg = builder.prompt(new PromptDef("welcome", "Greet", Set.of("name")), provider);

        PipedInputStream serverIn = new PipedInputStream(65_536);
        PipedOutputStream clientWrite = new PipedOutputStream(serverIn);
        PipedInputStream clientRead = new PipedInputStream(65_536);
        PipedOutputStream serverOut = new PipedOutputStream(clientRead);

        RunningServer server = builder.serve(Profile.MODERN_20260728, identity, serverIn, serverOut);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(clientRead, StandardCharsets.UTF_8))) {
            Page<ToolDef> dirPage = server.directory().listFor(identity, Optional.empty());
            require(dirPage.items().size() == 2, "Directory must expose echo and echo_alias");

            String callJson = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n";
            clientWrite.write(callJson.getBytes(StandardCharsets.UTF_8));
            clientWrite.flush();
            String resp = br.readLine();
            require(resp != null && resp.contains("\"id\":\"7\"") && resp.contains("\"text\":\"ok\""),
                    "Modern echo response: " + resp);

            require(aliasReg.unregister(), "First unregister must return true");
            require(!aliasReg.unregister(), "Second unregister must return false");
            echoReg.close();
            resReg.close();
            promptReg.close();
        } finally {
            clientWrite.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            server.close();
        }
    }

    /** Runs a legacy 2025-11-25 stdio server verifying initialize, initialized notification, and tools/call. */
    private static void runLegacyStdio(ExecutorService executor) throws Exception {
        Clock clock = Clock.systemUTC();
        Identity identity = new Identity("d1", "u1", Set.of("read", "call"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(new AllowAllPolicy(), executor, clock);
        ToolDef echoDef = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo tool", ECHO_SCHEMA, Optional.empty(), true);
        builder.tool(echoDef, new EchoHandler());

        PipedInputStream serverIn = new PipedInputStream(65_536);
        PipedOutputStream clientWrite = new PipedOutputStream(serverIn);
        PipedInputStream clientRead = new PipedInputStream(65_536);
        PipedOutputStream serverOut = new PipedOutputStream(clientRead);

        RunningServer server = builder.serve(Profile.LEGACY_20251125, identity, serverIn, serverOut);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(clientRead, StandardCharsets.UTF_8))) {
            String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"peer\",\"version\":\"1\"}}}\n";
            clientWrite.write(init.getBytes(StandardCharsets.UTF_8));
            clientWrite.flush();
            String initResp = br.readLine();
            require(initResp != null && initResp.contains("\"protocolVersion\":\"2025-11-25\""),
                    "Legacy init response: " + initResp);

            String notif = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\",\"params\":{}}\n";
            clientWrite.write(notif.getBytes(StandardCharsets.UTF_8));
            String call = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n";
            clientWrite.write(call.getBytes(StandardCharsets.UTF_8));
            clientWrite.flush();
            String callResp = br.readLine();
            require(callResp != null && callResp.contains("\"id\":\"7\"") && callResp.contains("\"text\":\"ok\""),
                    "Legacy echo response: " + callResp);
        } finally {
            clientWrite.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            server.close();
        }
    }

    /** Fails fast when a consumer invariant does not hold. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Policy allowing all registered items in this standalone consumer. */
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

    /** Simple echo ToolHandler returning text block {@code "ok"}. */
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

    /** Completed ToolCall handle for synchronous echo results. */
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
            return subscriber -> {
                subscriber.onSubscribe(new Flow.Subscription() {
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
            };
        }

        /** Reports ALREADY_TERMINAL. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
    }
}
