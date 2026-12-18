package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/**
 * Policy evaluation helper executing host {@link ToolPolicy} visibility and authorization checks
 * on the injected executor while failing closed on any policy exception or null return.
 */
public final class InvocationPolicy {
    /** Synthetic operation name for resource read authorization. */
    public static final String RESOURCE_READ_OP = "resource_read";

    /** Synthetic operation name for prompt get authorization. */
    public static final String PROMPT_GET_OP = "prompt_get";

    private final ToolPolicy policy;
    private final String origin;
    private final Executor executor;

    /**
     * Binds the host policy, configured peer origin, and host executor.
     *
     * @param policy host visibility and authorization policy
     * @param origin configured peer origin
     * @param executor host executor
     */
    public InvocationPolicy(ToolPolicy policy, String origin, Executor executor) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.origin = Objects.requireNonNull(origin, "origin");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * Evaluates tool visibility synchronously and fails closed ({@code false}) if the policy
     * throws any exception.
     *
     * @param identity authenticated caller identity
     * @param key tool key to inspect
     * @return {@code true} only if {@link ToolPolicy#visible} returns {@code true}
     */
    public boolean isVisible(Identity identity, ToolKey key) {
        try {
            return policy.visible(identity, key);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Evaluates visibility for a remote resource URI using its synthetic {@code resource_read} key.
     *
     * @param identity authenticated caller identity
     * @param uri exact resource URI
     * @return {@code true} only if policy marks the synthetic resource key visible
     */
    public boolean isResourceVisible(Identity identity, URI uri) {
        return isVisible(identity, ClientChecks.syntheticKey(origin, RESOURCE_READ_OP, uri.toString()));
    }

    /**
     * Evaluates visibility for a remote prompt name using its synthetic {@code prompt_get} key.
     *
     * @param identity authenticated caller identity
     * @param promptName exact prompt name
     * @return {@code true} only if policy marks the synthetic prompt key visible
     */
    public boolean isPromptVisible(Identity identity, String promptName) {
        return isVisible(identity, ClientChecks.syntheticKey(origin, PROMPT_GET_OP, promptName));
    }

    /**
     * Evaluates {@link ToolPolicy#authorize(Invocation)} on the host executor, mapping null or
     * exceptional completions to {@link Decision#DENY}.
     *
     * @param invocation invocation descriptor carrying identity, references, and request
     * @return completion stage yielding a non-null {@link Decision}
     */
    public CompletionStage<Decision> authorize(Invocation invocation) {
        CompletableFuture<Decision> out = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                CompletionStage<Decision> stage = policy.authorize(invocation);
                if (stage == null) {
                    out.complete(Decision.DENY);
                    return;
                }
                stage.whenCompleteAsync((decision, err) -> {
                    if (err != null || decision == null) {
                        out.complete(Decision.DENY);
                    } else {
                        out.complete(decision);
                    }
                }, executor);
            } catch (Throwable t) {
                out.complete(Decision.DENY);
            }
        });
        return out.minimalCompletionStage();
    }

    /**
     * Builds the synthetic {@link Invocation} for a resource read with canonical arguments
     * {@code {"uri":"<uri>"}}.
     *
     * @param identity authenticated caller identity
     * @param uri exact visible resource URI
     * @param deadline exclusive UTC deadline
     * @param traceId trace identifier
     * @return synthetic resource read invocation
     */
    public Invocation resourceReadInvocation(Identity identity, URI uri, Instant deadline, String traceId) {
        ToolKey key = ClientChecks.syntheticKey(origin, RESOURCE_READ_OP, uri.toString());
        StringBuilder args = new StringBuilder();
        args.append("{\"uri\":");
        ClientChecks.appendJsonString(args, uri.toString());
        args.append('}');
        String id = ClientChecks.randomHex128();
        ToolRequest req = new ToolRequest(key, args.toString(), id, id, deadline);
        return new Invocation(identity, ClientChecks.randomHex128(), traceId, req);
    }

    /**
     * Builds the synthetic {@link Invocation} for a prompt lookup with arguments sorted by ASCII
     * key name.
     *
     * @param identity authenticated caller identity
     * @param promptName exact prompt name
     * @param arguments validated snapshot of exact required arguments
     * @param deadline exclusive UTC deadline
     * @param traceId trace identifier
     * @return synthetic prompt get invocation
     */
    public Invocation promptGetInvocation(
            Identity identity,
            String promptName,
            Map<String, String> arguments,
            Instant deadline,
            String traceId) {
        ToolKey key = ClientChecks.syntheticKey(origin, PROMPT_GET_OP, promptName);
        TreeMap<String, String> sorted = new TreeMap<>(arguments);
        StringBuilder args = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (!first) {
                args.append(',');
            }
            first = false;
            ClientChecks.appendJsonString(args, entry.getKey());
            args.append(':');
            ClientChecks.appendJsonString(args, entry.getValue());
        }
        args.append('}');
        String id = ClientChecks.randomHex128();
        ToolRequest req = new ToolRequest(key, args.toString(), id, id, deadline);
        return new Invocation(identity, ClientChecks.randomHex128(), traceId, req);
    }

    /**
     * Validates prompt argument bounds (at most 16 entries, valid MCP names, values at most 1024
     * UTF-8 bytes without unpaired surrogates) and snapshots them immutably.
     *
     * @param arguments caller-supplied map
     * @return immutable defensive copy
     */
    public static Map<String, String> validateAndSnapshotPromptArgs(Map<String, String> arguments) {
        Objects.requireNonNull(arguments, "arguments");
        Map<String, String> snapshot = Map.copyOf(arguments);
        if (snapshot.size() > ClientChecks.MAX_PROMPT_ARGS) {
            throw new IllegalArgumentException("prompt arguments must contain at most 16 entries");
        }
        for (Map.Entry<String, String> entry : snapshot.entrySet()) {
            ClientChecks.requireMcpName(entry.getKey(), "argumentName");
            String val = entry.getValue();
            if (ClientChecks.hasUnpairedSurrogate(val)
                    || ClientChecks.utf8ByteLength(val) > ClientChecks.MAX_PROMPT_ARG_BYTES) {
                throw new IllegalArgumentException("prompt argument value exceeds bounds or is malformed");
            }
        }
        return snapshot;
    }

    /**
     * Throws {@link McpFailure} with {@code AUTH} when {@code decision} is not {@link Decision#ALLOW}.
     *
     * @param decision evaluated policy decision
     * @param traceId trace identifier
     */
    public static void requireAllowed(Decision decision, String traceId) {
        if (decision != Decision.ALLOW) {
            throw new McpFailure("AUTH", traceId);
        }
    }
}
