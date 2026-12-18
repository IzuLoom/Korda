package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.Message;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server invocation admission, 32/8/4 concurrency quota limiter, policy enforcement, lease
 * management, output validation, and post-execution disclosure checks for tools, resources, and
 * prompts.
 */
public final class Dispatch {
    /** Hard server-wide active invocation ceiling. */
    public static final int MAX_SERVER_ACTIVE = 32;

    /** Hard per-principal active invocation ceiling. */
    public static final int MAX_PRINCIPAL_ACTIVE = 8;

    /** Hard per-alias active invocation ceiling. */
    public static final int MAX_ALIAS_ACTIVE = 4;

    /** Maximum server-issued invocation deadline ceiling from receipt. */
    public static final Duration MAX_INVOCATION_DEADLINE = Duration.ofSeconds(120);

    /**
     * Normalized outcome returned by {@link #invokeTool} distinguishing protocol errors,
     * repairable tool errors, and validated successes without exposing internal secrets.
     *
     * @param kind outcome kind
     * @param jsonRpcErrorCode JSON-RPC error code when {@code kind == PROTOCOL_ERROR}
     * @param safeCode safe message or code ({@code BAD_INPUT}, {@code REFUSED}, {@code APPROVAL_REQUIRED}, {@code BUSY})
     * @param result validated {@link ToolResult} when {@code kind == TOOL_RESULT}
     */
    public record ToolDispatchOutcome(
            OutcomeKind kind, int jsonRpcErrorCode, String safeCode, ToolResult result) {

        /** High-level wire projection kind. */
        public enum OutcomeKind {
            /** Validated tool result (SUCCESS or TOOL_ERROR). */
            TOOL_RESULT,
            /** Bounded tool error with stable safe code ({@code isError=true}). */
            BOUNDED_TOOL_ERROR,
            /** JSON-RPC protocol error (-32602 or -32603). */
            PROTOCOL_ERROR
        }

        /** Creates a protocol error outcome. */
        public static ToolDispatchOutcome protocolError(int code, String message) {
            return new ToolDispatchOutcome(OutcomeKind.PROTOCOL_ERROR, code, message, null);
        }

        /** Creates a bounded tool error outcome ({@code isError=true}). */
        public static ToolDispatchOutcome boundedToolError(String code) {
            return new ToolDispatchOutcome(OutcomeKind.BOUNDED_TOOL_ERROR, 0, code, null);
        }

        /** Creates a validated tool result outcome. */
        public static ToolDispatchOutcome toolResult(ToolResult result) {
            return new ToolDispatchOutcome(OutcomeKind.TOOL_RESULT, 0, "", result);
        }
    }

    /** Active handle for a dispatched invocation tracked for graceful drain settlement. */
    private record ActiveCall(ToolCall call, CompletableFuture<ToolDispatchOutcome> done) {}

    private final Registry registry;
    private final ToolPolicy policy;
    private final Executor executor;
    private final Clock clock;

    private final Object quotaLock = new Object();
    private int activeTotal;
    private final Map<String, Integer> activeByPrincipal = new HashMap<>();
    private final Map<String, Integer> activeByAlias = new HashMap<>();
    private final Set<ActiveCall> inFlight = ConcurrentHashMap.newKeySet();
    private volatile boolean draining;

    /**
     * Creates a dispatch engine for {@code registry}.
     *
     * @param registry owning copy-on-write catalog
     * @param policy host visibility and authorization policy
     * @param executor host worker executor
     * @param clock UTC clock
     */
    public Dispatch(Registry registry, ToolPolicy policy, Executor executor, Clock clock) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Seals admission of new invocations on drain start. */
    public void sealAdmission() {
        synchronized (quotaLock) {
            draining = true;
        }
    }

    /**
     * Waits for all in-flight invocations to settle up to {@code deadline}, then requests
     * cancellation on any remaining active calls.
     *
     * @param deadline exclusive UTC drain deadline
     * @return stage completing once active invocations have settled or cancellation has been sent
     */
    public CompletionStage<Void> drainActive(Instant deadline) {
        sealAdmission();
        List<ActiveCall> snapshot = new ArrayList<>(inFlight);
        if (snapshot.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<?>[] all = snapshot.stream()
                .map(ActiveCall::done)
                .toArray(CompletableFuture[]::new);
        CompletableFuture<Void> allDone = CompletableFuture.allOf(all);
        Duration rem = Duration.between(clock.instant(), deadline);
        if (rem.isNegative() || rem.isZero()) {
            cancelAll(snapshot);
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> timer = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(Math.max(1L, rem.toMillis()), TimeUnit.MILLISECONDS, executor)
                .execute(() -> timer.complete(null));
        return CompletableFuture.anyOf(allDone, timer).thenRunAsync(() -> cancelAll(snapshot), executor);
    }

    /** Returns the current total active invocation count (for MS12 verification). */
    public int activeTotalCount() {
        synchronized (quotaLock) {
            return activeTotal;
        }
    }

    /**
     * Executes the complete tool dispatch pipeline for {@code identity} invoking {@code alias} with
     * exact raw arguments JSON {@code rawArgumentsJson}.
     *
     * @param identity freshly authenticated caller identity
     * @param alias requested discovery tool name
     * @param rawArgumentsJson exact raw UTF-8 arguments JSON span preserved from ingress
     * @return completion stage yielding the normalized wire projection
     */
    public CompletionStage<ToolDispatchOutcome> invokeTool(
            Identity identity, String alias, String rawArgumentsJson) {
        String traceId = ServerChecks.randomHex128();
        if (identity == null || alias == null || rawArgumentsJson == null) {
            return CompletableFuture.completedFuture(ToolDispatchOutcome.protocolError(-32602, "Invalid params"));
        }
        if (draining || registry.isClosed()) {
            return CompletableFuture.completedFuture(ToolDispatchOutcome.boundedToolError("REFUSED"));
        }
        Instant now = clock.instant();
        if (!identity.expiresAt().isAfter(now)) {
            return CompletableFuture.completedFuture(ToolDispatchOutcome.boundedToolError("REFUSED"));
        }

        Registry.ToolEntry entry = registry.snapshot().tools().get(alias);
        if (entry == null || !isVisibleSafe(identity, entry.definition().key())) {
            // Identical generic -32602 for hidden and unknown tools; zero handler starts.
            return CompletableFuture.completedFuture(ToolDispatchOutcome.protocolError(-32602, "Invalid params"));
        }

        ToolDef def = entry.definition();
        Instant hundredTwenty = now.plus(MAX_INVOCATION_DEADLINE);
        Instant deadline = hundredTwenty.isBefore(identity.expiresAt()) ? hundredTwenty : identity.expiresAt();
        String callAndIdem = ServerChecks.randomHex128();
        ToolRequest req;
        try {
            req = new ToolRequest(def.key(), rawArgumentsJson, callAndIdem, callAndIdem, deadline);
            McpValidation.arguments(def, req);
        } catch (McpFailure | IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(ToolDispatchOutcome.boundedToolError("BAD_INPUT"));
        }

        Invocation invocation = new Invocation(identity, ServerChecks.randomHex128(), traceId, req);
        CompletableFuture<ToolDispatchOutcome> out = new CompletableFuture<>();
        authorizeSafe(invocation).whenCompleteAsync((decision, authErr) -> {
            if (authErr != null || decision == null || decision == Decision.DENY) {
                out.complete(ToolDispatchOutcome.boundedToolError("REFUSED"));
                return;
            }
            if (decision == Decision.APPROVAL_REQUIRED) {
                out.complete(ToolDispatchOutcome.boundedToolError("APPROVAL_REQUIRED"));
                return;
            }
            if (draining || registry.isClosed() || !identity.expiresAt().isAfter(clock.instant())) {
                out.complete(ToolDispatchOutcome.boundedToolError("REFUSED"));
                return;
            }
            if (!entry.acquireLease()) {
                out.complete(ToolDispatchOutcome.protocolError(-32602, "Invalid params"));
                return;
            }
            String principalKey = identity.domain() + "\0" + identity.subjectRef();
            if (!tryAcquireQuota(principalKey, alias)) {
                entry.releaseLease();
                out.complete(ToolDispatchOutcome.boundedToolError("BUSY"));
                return;
            }

            AtomicBoolean released = new AtomicBoolean();
            Runnable releaseAll = () -> {
                if (released.compareAndSet(false, true)) {
                    releaseQuota(principalKey, alias);
                    entry.releaseLease();
                }
            };

            ToolCall call;
            try {
                call = Objects.requireNonNull(entry.handler().invoke(invocation), "handler returned null");
            } catch (Throwable handlerThrown) {
                releaseAll.run();
                out.complete(ToolDispatchOutcome.boundedToolError("TOOL_ERROR"));
                return;
            }

            ActiveCall activeRecord = new ActiveCall(call, out);
            inFlight.add(activeRecord);
            call.result().whenCompleteAsync((toolResult, callErr) -> {
                inFlight.remove(activeRecord);
                try {
                    if (callErr != null || toolResult == null) {
                        if (callErr != null && ServerChecks.unwrap(callErr) instanceof McpFailure f
                                && "BAD_OUTPUT".equals(f.code())) {
                            out.complete(ToolDispatchOutcome.protocolError(-32603, "Internal error"));
                        } else {
                            out.complete(ToolDispatchOutcome.boundedToolError("TOOL_ERROR"));
                        }
                        return;
                    }
                    // Recheck authority and expiry before disclosure (MS10 / MS13).
                    if (!identity.expiresAt().isAfter(clock.instant())
                            || !isVisibleSafe(identity, def.key())) {
                        out.complete(ToolDispatchOutcome.protocolError(-32603, "Internal error"));
                        return;
                    }
                    try {
                        McpValidation.result(def, toolResult);
                    } catch (McpFailure badOut) {
                        out.complete(ToolDispatchOutcome.protocolError(-32603, "Internal error"));
                        return;
                    }
                    if (toolResult.outcome() == Outcome.REFUSED) {
                        out.complete(ToolDispatchOutcome.boundedToolError("REFUSED"));
                    } else if (toolResult.outcome() == Outcome.UNKNOWN || toolResult.outcome() == Outcome.CANCELLED) {
                        out.complete(ToolDispatchOutcome.protocolError(-32603, "Internal error"));
                    } else {
                        out.complete(ToolDispatchOutcome.toolResult(toolResult));
                    }
                } finally {
                    releaseAll.run();
                }
            }, executor);
        }, executor);
        return out;
    }

    /**
     * Executes an explicitly registered {@code korda:} resource read with synthetic policy key
     * {@code server/resource_read/<sha256("v1\0" + uri)>}, rechecking authority before disclosure.
     *
     * @param identity freshly authenticated caller identity
     * @param rawUri exact requested URI string (no normalization or alias folding)
     * @return completion stage yielding validated text content or failing with sanitized {@link McpFailure}
     */
    public CompletionStage<String> readResource(Identity identity, String rawUri) {
        String traceId = ServerChecks.randomHex128();
        if (identity == null || rawUri == null) {
            return CompletableFuture.failedFuture(new McpFailure("BAD_INPUT", traceId));
        }
        if (draining || registry.isClosed()) {
            return CompletableFuture.failedFuture(new McpFailure("CLOSED", traceId));
        }
        Instant now = clock.instant();
        if (!identity.expiresAt().isAfter(now)) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        Registry.ResourceEntry entry = registry.snapshot().resources().get(rawUri);
        if (entry == null) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        ToolKey syntheticKey = ServerChecks.syntheticKey(ServerChecks.RESOURCE_READ_OP, rawUri);
        if (!isVisibleSafe(identity, syntheticKey)) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        StringBuilder args = new StringBuilder();
        args.append("{\"uri\":");
        ServerChecks.appendJsonString(args, rawUri);
        args.append('}');
        Instant hundredTwenty = now.plus(MAX_INVOCATION_DEADLINE);
        Instant deadline = hundredTwenty.isBefore(identity.expiresAt()) ? hundredTwenty : identity.expiresAt();
        String id = ServerChecks.randomHex128();
        Invocation inv = new Invocation(
                identity,
                ServerChecks.randomHex128(),
                traceId,
                new ToolRequest(syntheticKey, args.toString(), id, id, deadline));

        CompletableFuture<String> out = new CompletableFuture<>();
        authorizeSafe(inv).whenCompleteAsync((decision, err) -> {
            if (err != null || decision != Decision.ALLOW) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            if (!entry.acquireLease()) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            CompletionStage<String> readStage;
            try {
                readStage = Objects.requireNonNull(
                        entry.reader().read(identity, entry.definition().uri()), "reader returned null");
            } catch (Throwable t) {
                entry.releaseLease();
                out.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
                return;
            }
            readStage.whenCompleteAsync((text, readErr) -> {
                try {
                    if (readErr != null || text == null) {
                        out.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
                        return;
                    }
                    // Recheck visibility and expiry before disclosure (MS07 / MS11).
                    if (!identity.expiresAt().isAfter(clock.instant())
                            || !isVisibleSafe(identity, syntheticKey)) {
                        out.completeExceptionally(new McpFailure("AUTH", traceId));
                        return;
                    }
                    if (ServerChecks.hasUnpairedSurrogate(text)
                            || ServerChecks.utf8ByteLength(text) > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                        out.completeExceptionally(new McpFailure("BAD_OUTPUT", traceId));
                        return;
                    }
                    out.complete(text);
                } finally {
                    entry.releaseLease();
                }
            }, executor);
        }, executor);
        return out;
    }

    /**
     * Executes an explicitly registered prompt lookup with exact required argument checking,
     * synthetic policy key {@code server/prompt_get/<sha256("v1\0" + name)>}, message bounds, and
     * post-generation revocation check.
     *
     * @param identity freshly authenticated caller identity
     * @param name exact prompt name
     * @param arguments caller-supplied arguments map
     * @return completion stage yielding validated ordered {@link Message} list
     */
    public CompletionStage<List<Message>> getPrompt(
            Identity identity, String name, Map<String, String> arguments) {
        String traceId = ServerChecks.randomHex128();
        if (identity == null || name == null || arguments == null) {
            return CompletableFuture.failedFuture(new McpFailure("BAD_INPUT", traceId));
        }
        if (draining || registry.isClosed()) {
            return CompletableFuture.failedFuture(new McpFailure("CLOSED", traceId));
        }
        Instant now = clock.instant();
        if (!identity.expiresAt().isAfter(now)) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        Registry.PromptEntry entry = registry.snapshot().prompts().get(name);
        if (entry == null) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        ToolKey syntheticKey = ServerChecks.syntheticKey(ServerChecks.PROMPT_GET_OP, name);
        if (!isVisibleSafe(identity, syntheticKey)) {
            return CompletableFuture.failedFuture(new McpFailure("AUTH", traceId));
        }
        // Snapshot arguments and verify exact required argument set and 1024-byte value bounds.
        Map<String, String> frozenArgs;
        try {
            frozenArgs = Map.copyOf(arguments);
            if (!frozenArgs.keySet().equals(entry.definition().requiredArguments())) {
                return CompletableFuture.failedFuture(new McpFailure("BAD_INPUT", traceId));
            }
            for (Map.Entry<String, String> e : frozenArgs.entrySet()) {
                ServerChecks.requireBoundedUtf8(e.getValue(), "argument", ServerChecks.MAX_PROMPT_ARG_BYTES, true);
            }
        } catch (NullPointerException | IllegalArgumentException bad) {
            return CompletableFuture.failedFuture(new McpFailure("BAD_INPUT", traceId));
        }

        // Canonical sorted JSON arguments for policy authorization (MS11).
        TreeMap<String, String> sorted = new TreeMap<>(frozenArgs);
        StringBuilder argsJson = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!first) {
                argsJson.append(',');
            }
            first = false;
            ServerChecks.appendJsonString(argsJson, e.getKey());
            argsJson.append(':');
            ServerChecks.appendJsonString(argsJson, e.getValue());
        }
        argsJson.append('}');

        Instant hundredTwenty = now.plus(MAX_INVOCATION_DEADLINE);
        Instant deadline = hundredTwenty.isBefore(identity.expiresAt()) ? hundredTwenty : identity.expiresAt();
        String id = ServerChecks.randomHex128();
        Invocation inv = new Invocation(
                identity,
                ServerChecks.randomHex128(),
                traceId,
                new ToolRequest(syntheticKey, argsJson.toString(), id, id, deadline));

        CompletableFuture<List<Message>> out = new CompletableFuture<>();
        authorizeSafe(inv).whenCompleteAsync((decision, err) -> {
            if (err != null || decision != Decision.ALLOW) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            if (!entry.acquireLease()) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            CompletionStage<List<Message>> stage;
            try {
                stage = Objects.requireNonNull(
                        entry.provider().get(identity, frozenArgs), "provider returned null");
            } catch (Throwable t) {
                entry.releaseLease();
                out.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
                return;
            }
            stage.whenCompleteAsync((messages, getErr) -> {
                try {
                    if (getErr != null || messages == null) {
                        out.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
                        return;
                    }
                    // Recheck visibility and expiry before disclosure (MS11).
                    if (!identity.expiresAt().isAfter(clock.instant())
                            || !isVisibleSafe(identity, syntheticKey)) {
                        out.completeExceptionally(new McpFailure("AUTH", traceId));
                        return;
                    }
                    List<Message> snapshot = List.copyOf(messages);
                    if (snapshot.size() > ServerChecks.MAX_RESULT_ITEMS) {
                        out.completeExceptionally(new McpFailure("BAD_OUTPUT", traceId));
                        return;
                    }
                    long totalBytes = 2;
                    for (int i = 0; i < snapshot.size(); i++) {
                        Message msg = snapshot.get(i);
                        Block projected = ServerChecks.promptMessageBlock(msg.role(), msg.text());
                        totalBytes += (i > 0 ? 1 : 0) + ServerChecks.utf8ByteLength(projected.json());
                        if (totalBytes > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                            out.completeExceptionally(new McpFailure("BAD_OUTPUT", traceId));
                            return;
                        }
                    }
                    out.complete(snapshot);
                } catch (NullPointerException | IllegalArgumentException badMsg) {
                    out.completeExceptionally(new McpFailure("BAD_OUTPUT", traceId));
                } finally {
                    entry.releaseLease();
                }
            }, executor);
        }, executor);
        return out;
    }

    /** Atomically acquires all three 32/8/4 invocation counters or none. */
    private boolean tryAcquireQuota(String principalKey, String alias) {
        synchronized (quotaLock) {
            if (draining) {
                return false;
            }
            int pCount = activeByPrincipal.getOrDefault(principalKey, 0);
            int aCount = activeByAlias.getOrDefault(alias, 0);
            if (activeTotal >= MAX_SERVER_ACTIVE
                    || pCount >= MAX_PRINCIPAL_ACTIVE
                    || aCount >= MAX_ALIAS_ACTIVE) {
                return false;
            }
            activeTotal++;
            activeByPrincipal.put(principalKey, pCount + 1);
            activeByAlias.put(alias, aCount + 1);
            return true;
        }
    }

    /** Releases all three invocation counters atomically. */
    private void releaseQuota(String principalKey, String alias) {
        synchronized (quotaLock) {
            activeTotal = Math.max(0, activeTotal - 1);
            int pNext = activeByPrincipal.getOrDefault(principalKey, 1) - 1;
            if (pNext <= 0) {
                activeByPrincipal.remove(principalKey);
            } else {
                activeByPrincipal.put(principalKey, pNext);
            }
            int aNext = activeByAlias.getOrDefault(alias, 1) - 1;
            if (aNext <= 0) {
                activeByAlias.remove(alias);
            } else {
                activeByAlias.put(alias, aNext);
            }
        }
    }

    /** Evaluates {@link ToolPolicy#visible} safely, failing closed on any exception. */
    private boolean isVisibleSafe(Identity identity, ToolKey key) {
        try {
            return policy.visible(identity, key);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Evaluates {@link ToolPolicy#authorize} on the host executor, failing closed to DENY on error. */
    private CompletionStage<Decision> authorizeSafe(Invocation invocation) {
        CompletableFuture<Decision> out = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                CompletionStage<Decision> stage = policy.authorize(invocation);
                if (stage == null) {
                    out.complete(Decision.DENY);
                    return;
                }
                stage.whenCompleteAsync((dec, err) -> out.complete(err != null || dec == null ? Decision.DENY : dec),
                        executor);
            } catch (Throwable t) {
                out.complete(Decision.DENY);
            }
        });
        return out;
    }

    /** Cancels all still-active calls after drain deadline elapses. */
    private static void cancelAll(List<ActiveCall> calls) {
        for (ActiveCall ac : calls) {
            if (!ac.done().isDone()) {
                try {
                    ac.call().cancel();
                } catch (Throwable ignored) {
                    // Best-effort cancellation on drain timeout.
                }
            }
        }
    }
}
