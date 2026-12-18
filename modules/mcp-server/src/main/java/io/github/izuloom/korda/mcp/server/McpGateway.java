package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.server.internal.GatewaySupport;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import java.util.Objects;

/**
 * Explicit alias gateway mapping each exposed local alias to exactly one immutable upstream
 * {@link ToolDef} and host-injected {@link ToolHandler} route without automatic aggregation or
 * transitive trust.
 */
public final class McpGateway {
    private final McpServerBuilder builder;

    /**
     * Binds one borrowed {@link McpServerBuilder} without performing I/O.
     *
     * @param builder target server builder owning the exposed catalog
     * @throws NullPointerException if {@code builder} is null
     */
    public McpGateway(McpServerBuilder builder) {
        this.builder = Objects.requireNonNull(builder, "builder");
    }

    /**
     * Exposes {@code upstream} under the validated local discovery {@code alias}, preserving
     * upstream origin, version, schemas, and request identifiers while rewriting only the
     * invocation key back to {@code upstream.key()} and validating output before disclosure.
     *
     * @param alias unique local tool discovery name matching {@code [A-Za-z0-9_.-]{1,128}}
     * @param upstream immutable upstream tool definition
     * @param route host-injected upstream route invoked at most once per authorized call
     * @return lease-like {@link Registration} for the exposed alias
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code alias} is malformed or collides with an existing tool
     * @throws McpFailure if {@code upstream} fails schema validation or exceeds server limits
     */
    public Registration expose(String alias, ToolDef upstream, ToolHandler route) {
        ServerChecks.requireMcpName(alias, "alias");
        Objects.requireNonNull(upstream, "upstream");
        Objects.requireNonNull(route, "route");
        McpValidation.definition(upstream);

        ToolKey aliasKey = new ToolKey(upstream.key().origin(), alias, upstream.key().version());
        ToolDef aliasedDef = new ToolDef(
                aliasKey,
                upstream.description(),
                upstream.inputSchemaJson(),
                upstream.outputSchemaJson(),
                upstream.readOnlyHint());

        ToolHandler rewritingHandler = invocation -> {
            ToolRequest incoming = invocation.request();
            ToolRequest rewrittenReq = new ToolRequest(
                    upstream.key(),
                    incoming.argumentsJson(),
                    incoming.toolCallId(),
                    incoming.idempotencyKey(),
                    incoming.deadline());
            Invocation rewrittenInv = new Invocation(
                    invocation.identity(),
                    invocation.requestRef(),
                    invocation.traceId(),
                    rewrittenReq);
            ToolCall upstreamCall = Objects.requireNonNull(route.invoke(rewrittenInv), "route.invoke returned null");
            return GatewaySupport.validating(upstream, upstreamCall);
        };
        return builder.tool(aliasedDef, rewritingHandler);
    }
}
