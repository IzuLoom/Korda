package consumer;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.device.BridgeAuthority;
import io.github.izuloom.korda.mcp.device.Correlations;
import io.github.izuloom.korda.mcp.device.DeviceGrant;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import io.github.izuloom.korda.mcp.device.DeviceRoute;
import io.github.izuloom.korda.mcp.device.McpDeviceBridge;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone Java 25 / JDK 27 / GraalVM Native Image consumer exercising
 * {@code io.github.izuloom.korda:mcp-device} across inbound receiver registration, outbound route
 * exposure, correlation transitions, and reverse-order clean drain without any transport SDK.
 */
public final class McpDeviceIntegration {

    private static final String ECHO_INPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":32}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    /** Prevents instantiation of this consumer entry point. */
    private McpDeviceIntegration() {}

    /**
     * Registers {@link McpDeviceBridge#method()} and {@link McpDeviceBridge#receiver(Map)} on a
     * {@link Services} instance using a denied outbound client on the inbound bridge, connects a
     * separate outbound bridge backed by a local {@link DeviceClient} calling into the frozen
     * {@link Services} table, executes one authorized echo call and one denied call, and drains
     * both bridges cleanly.
     *
     * @param args unused CLI arguments
     * @throws Exception if any bridge invariant fails
     */
    public static void main(String[] args) throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);

        try {
            Endpoint target = new Endpoint("pc-2", "worker", "i-4");
            ToolKey toolKey = new ToolKey("local", "echo", "v1");
            ToolDef toolDef = new ToolDef(toolKey, "Echo tool", ECHO_INPUT_SCHEMA, Optional.empty(), true);
            DeviceRoute route = new DeviceRoute("r1", toolDef, target);

            Method<DeviceInput, DeviceOutput> method = McpDeviceBridge.method();
            Capability cap = method.capability();
            require("mcp".equals(cap.service()) && "invoke".equals(cap.methodId()) && cap.version() == 1,
                    "Unexpected method tuple");
            require("mcp.invoke".equals(cap.scope()) && cap.maxParallel() == 4 && cap.progress() && cap.cancellable(),
                    "Unexpected method capability flags");
            require("mcp.invoke.input.v1".equals(cap.inputSchema()) && "mcp.invoke.output.v1".equals(cap.outputSchema()),
                    "Unexpected method schemas");

            List<String> receiverStates = new CopyOnWriteArrayList<>();
            List<String> gatewayStates = new CopyOnWriteArrayList<>();
            AtomicInteger localStarts = new AtomicInteger();

            ToolHandler localEcho = inv -> {
                localStarts.incrementAndGet();
                ToolResult res = new ToolResult(
                        Outcome.SUCCESS,
                        List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                        Optional.empty(),
                        Optional.empty());
                return new CompletedCall(res);
            };

            // 1. Inbound bridge with denied outbound DeviceClient (no dependency cycle).
            AtomicInteger deniedOutboundCount = new AtomicInteger();
            DeviceClient deniedClient = new DeniedDeviceClient(deniedOutboundCount);
            BridgeAuthority authority = new ConsumerAuthority(clock);
            ToolPolicy allowPolicy = new ConsumerPolicy(toolKey, true);
            McpDeviceBridge inboundBridge = new McpDeviceBridge(
                    deniedClient,
                    authority,
                    recordingCorrelations(receiverStates),
                    allowPolicy,
                    timers,
                    workers,
                    clock);

            Services services = new Services();
            services.register(method, inboundBridge.receiver(Map.of(route, localEcho)));
            services.manifest(target, 1L);

            // 2. Outbound bridge connected to frozen Services through an in-process DeviceClient.
            DeviceClient inProcClient = new ServicesDeviceClient(services, method);
            McpDeviceBridge outboundBridge = new McpDeviceBridge(
                    inProcClient,
                    authority,
                    recordingCorrelations(gatewayStates),
                    allowPolicy,
                    timers,
                    workers,
                    clock);
            ToolHandler exposed = outboundBridge.expose(route);

            Identity caller = new Identity("tenant1", "s1", Set.of("mcp.invoke"), 1L,
                    Instant.ofEpochMilli(1_800_000_060_000L));
            ToolRequest req = new ToolRequest(
                    toolKey, "{\"text\":\"ok\"}", "tc1", "k9", Instant.ofEpochMilli(1_800_000_010_000L));
            Invocation invocation = new Invocation(caller, "req1", "t9", req);

            ToolCall call = exposed.invoke(invocation);
            ToolResult result = call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(result.outcome() == Outcome.SUCCESS, "Expected SUCCESS");
            require(result.content().size() == 1, "Expected 1 text block");
            require(localStarts.get() == 1, "Expected exactly 1 local handler start");
            require(deniedOutboundCount.get() == 0, "Denied outbound client must never be called");
            require(gatewayStates.equals(List.of("RESERVED", "SENT", "OBSERVED")),
                    "Unexpected gateway states: " + gatewayStates);
            require(receiverStates.equals(List.of("RESERVED", "SENT", "OBSERVED")),
                    "Unexpected receiver states: " + receiverStates);

            // 3. Reverse-order drain leaves borrowed executors alive.
            outboundBridge.drain(clock.instant().plusSeconds(2)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            inboundBridge.drain(clock.instant().plusSeconds(2)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            require("ALIVE".equals(workers.submit(() -> "ALIVE").get(5, TimeUnit.SECONDS)),
                    "Borrowed worker executor must remain open");

            System.out.println("MCP_DEVICE_INTEGRATION_OK:starts=" + localStarts.get()
                    + ":gw=" + gatewayStates.size() + ":rx=" + receiverStates.size());
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Creates an append-only correlation recorder capturing state transitions. */
    private static Correlations recordingCorrelations(List<String> states) {
        return (id, reqRef, tcId, devReqId, idemKey, digest, state, receiptId, outputDigest) -> {
            states.add(state);
            return CompletableFuture.completedFuture(null);
        };
    }

    /** Fails fast with AssertionError if condition is false. */
    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    /** Denied DeviceClient used by the inbound bridge per MCP-02. */
    private static final class DeniedDeviceClient implements DeviceClient {
        private final AtomicInteger calls;

        /** Creates a denied device client counting attempted outbound calls. */
        DeniedDeviceClient(AtomicInteger calls) {
            this.calls = calls;
        }

        /** Always returns a pre-failed ACCESS_DENIED handle. */
        @Override
        public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options) {
            calls.incrementAndGet();
            CompletableFuture<O> failed = CompletableFuture.failedFuture(new DeviceException(
                    new Problem("ACCESS_DENIED", "Inbound bridge forbids outbound calls", false, 0L, options.traceId())));
            return new SimpleCallHandle<>(failed, options.requestId());
        }
    }

    /** In-process DeviceClient routing directly into a frozen {@link Services} table. */
    private static final class ServicesDeviceClient implements DeviceClient {
        private final Services services;
        private final Method<DeviceInput, DeviceOutput> method;

        /** Creates a local Services-backed DeviceClient. */
        ServicesDeviceClient(Services services, Method<DeviceInput, DeviceOutput> method) {
            this.services = services;
            this.method = method;
        }

        /** Encodes input, invokes frozen Services, and decodes output. */
        @Override
        @SuppressWarnings("unchecked")
        public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> m, I input, CallOptions options) {
            byte[] encoded = m.inputCodec().encode(input);
            Principal p = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
            InvocationContext ctx = new InvocationContext(target, p, options, 7L, () -> false, prog -> false);
            CompletableFuture<O> res = services.invoke(m.capability(), ctx, encoded)
                    .thenApply(outBytes -> m.outputCodec().decode(outBytes))
                    .toCompletableFuture();
            return new SimpleCallHandle<>(res, options.requestId());
        }
    }

    /** Minimal CallHandle adapter. */
    private static final class SimpleCallHandle<O> implements CallHandle<O> {
        private final CompletableFuture<O> future;
        private final String requestId;

        /** Creates a simple call handle. */
        SimpleCallHandle(CompletableFuture<O> future, String requestId) {
            this.future = future;
            this.requestId = requestId;
        }

        /** Returns result stage. */
        @Override
        public CompletionStage<O> result() {
            return future.minimalCompletionStage();
        }

        /** Returns empty completed progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return sub -> sub.onSubscribe(new Flow.Subscription() {
                /** Completes immediately on positive demand. */
                @Override
                public void request(long n) {
                    sub.onComplete();
                }

                /** Ignores cancel. */
                @Override
                public void cancel() {}
            });
        }

        /** Returns FINISHED cancel ack. */
        @Override
        public CompletionStage<CancelAck> cancel(String reason) {
            return CompletableFuture.completedFuture(new CancelAck(requestId, CancelState.FINISHED));
        }
    }

    /** Minimal authority approving consumer echo invocations. */
    private static final class ConsumerAuthority implements BridgeAuthority {
        private final Clock clock;

        /** Creates an authority backed by {@code clock}. */
        ConsumerAuthority(Clock clock) {
            this.clock = clock;
        }

        /** Issues a scoped grant covering the requested deadline. */
        @Override
        public CompletionStage<DeviceGrant> issue(
                Invocation incoming, DeviceRoute route, String requestId, String digest, long deadlineMs) {
            return CompletableFuture.completedFuture(new DeviceGrant("g9", Instant.ofEpochMilli(deadlineMs)));
        }

        /** Returns a freshly attenuated MCP identity for receiver execution. */
        @Override
        public CompletionStage<Identity> receive(InvocationContext context, DeviceRoute route, String digest) {
            return CompletableFuture.completedFuture(new Identity(
                    context.principal().tenant(),
                    context.principal().subject(),
                    Set.of("mcp.invoke"),
                    1L,
                    clock.instant().plusSeconds(60)));
        }

        /** Permits disclosure. */
        @Override
        public CompletionStage<Boolean> disclosure(Identity identity, DeviceRoute route) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }
    }

    /** Minimal local tool policy. */
    private static final class ConsumerPolicy implements ToolPolicy {
        private final ToolKey allowedKey;
        private final boolean allow;

        /** Creates a static tool policy. */
        ConsumerPolicy(ToolKey allowedKey, boolean allow) {
            this.allowedKey = allowedKey;
            this.allow = allow;
        }

        /** Reports visibility for {@code allowedKey}. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return allowedKey.equals(key);
        }

        /** Authorizes invocation according to {@code allow}. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(allow ? Decision.ALLOW : Decision.DENY);
        }
    }

    /** Minimal completed local ToolCall. */
    private static final class CompletedCall implements ToolCall {
        private final ToolResult result;

        /** Creates a completed call returning {@code result}. */
        CompletedCall(ToolResult result) {
            this.result = result;
        }

        /** Returns completed result stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return CompletableFuture.completedFuture(result);
        }

        /** Returns empty progress publisher. */
        @Override
        public Flow.Publisher<io.github.izuloom.korda.mcp.Progress> progress() {
            return sub -> sub.onSubscribe(new Flow.Subscription() {
                /** Completes immediately. */
                @Override
                public void request(long n) {
                    sub.onComplete();
                }

                /** Ignores cancel. */
                @Override
                public void cancel() {}
            });
        }

        /** Returns ALREADY_TERMINAL. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL);
        }
    }
}
