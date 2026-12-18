package io.github.izuloom.korda.mcp.device;

import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import java.util.concurrent.CompletionStage;

/**
 * Host security authority port issuing scoped outbound device grants, validating inbound reverse
 * device contexts into attenuated MCP identities, and rechecking result disclosure permissions at
 * both ends of a {@link McpDeviceBridge}.
 *
 * <p>A stale decision, {@code false}, exception or unavailable authority must deny admission or
 * suppress result disclosure without leaking protected content. Exceptional denials complete with
 * {@link io.github.izuloom.korda.mcp.McpFailure} code {@code AUTH} and a sanitized trace ID only.
 */
public interface BridgeAuthority {

    /**
     * Authorizes an outbound MCP invocation for the fixed {@code route}, fresh 128-bit hex
     * {@code requestId}, eight-field DEV-C01 {@code digest}, and clamped UTC {@code deadlineMs}.
     *
     * @param incoming authenticated MCP invocation
     * @param route fixed target route
     * @param requestId fresh 128-bit lowercase hex device request ID
     * @param digest lowercase 64-hex DEV-C01 eight-field dispatch digest
     * @param deadlineMs clamped exclusive UTC epoch deadline in milliseconds
     * @return stage resolving to an unexpired {@link DeviceGrant} covering {@code deadlineMs}
     */
    public CompletionStage<DeviceGrant> issue(
            Invocation incoming, DeviceRoute route, String requestId, String digest, long deadlineMs);

    /**
     * Validates a live inbound {@link InvocationContext}, target endpoint, capability, downstream
     * grant binding, lease epoch and recomputed {@code digest}, returning a freshly attenuated
     * MCP {@link Identity} for local handler invocation.
     *
     * @param context authenticated DEV-C01 invocation context
     * @param route matched local route from the frozen receiver snapshot
     * @param digest recomputed eight-field DEV-C01 dispatch digest
     * @return stage resolving to a live attenuated MCP {@link Identity}
     */
    public CompletionStage<Identity> receive(InvocationContext context, DeviceRoute route, String digest);

    /**
     * Rechecks whether {@code identity} remains authorized to disclose results for {@code route}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param route exact invoked route
     * @return stage resolving to {@code true} only when disclosure is still permitted
     */
    public CompletionStage<Boolean> disclosure(Identity identity, DeviceRoute route);
}
