package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.device.BridgeAuthority;
import io.github.izuloom.korda.mcp.device.DeviceRoute;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Policy intersection helper enforcing live identity expiry, {@link ToolPolicy#visible},
 * {@link ToolPolicy#authorize}, and {@link BridgeAuthority#disclosure} at both outbound and
 * receiver boundaries without caching decisions across revocations.
 */
public final class TargetPolicy {

    private final BridgeAuthority authority;
    private final ToolPolicy localPolicy;
    private final Clock clock;

    /**
     * Creates a policy evaluator borrowing the host authority, local MCP policy, and UTC clock.
     *
     * @param authority host bridge authority
     * @param localPolicy host local MCP tool policy
     * @param clock host UTC clock
     */
    public TargetPolicy(BridgeAuthority authority, ToolPolicy localPolicy, Clock clock) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.localPolicy = Objects.requireNonNull(localPolicy, "localPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Evaluates visibility, identity expiry, and local {@link ToolPolicy#authorize} for
     * {@code invocation} against {@code route}.
     *
     * @param invocation validated MCP invocation
     * @param route fixed route
     * @return stage resolving to {@code true} only when {@code visible} and {@link Decision#ALLOW}
     *     both succeed while the identity remains live
     */
    public CompletionStage<Boolean> checkExecutionAllowed(Invocation invocation, DeviceRoute route) {
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(route, "route");
        if (!invocation.identity().expiresAt().isAfter(clock.instant())) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        boolean vis;
        try {
            vis = localPolicy.visible(invocation.identity(), route.definition().key());
        } catch (Throwable ex) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        if (!vis) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        CompletionStage<Decision> authStage;
        try {
            authStage = localPolicy.authorize(invocation);
        } catch (Throwable ex) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        if (authStage == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return authStage.handle((decision, err) ->
                err == null
                        && decision == Decision.ALLOW
                        && invocation.identity().expiresAt().isAfter(clock.instant()));
    }

    /**
     * Rechecks live identity expiry and {@link BridgeAuthority#disclosure} before releasing any
     * result content. Any denial, {@code false}, exception or expiry returns {@code false}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param route exact invoked route
     * @return stage resolving to {@code true} only when disclosure is currently permitted
     */
    public CompletionStage<Boolean> checkDisclosureAllowed(Identity identity, DeviceRoute route) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(route, "route");
        if (!identity.expiresAt().isAfter(clock.instant())) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        CompletionStage<Boolean> stage;
        try {
            stage = authority.disclosure(identity, route);
        } catch (Throwable ex) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        if (stage == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return stage.handle((allowed, err) ->
                err == null
                        && Boolean.TRUE.equals(allowed)
                        && identity.expiresAt().isAfter(clock.instant()));
    }
}
