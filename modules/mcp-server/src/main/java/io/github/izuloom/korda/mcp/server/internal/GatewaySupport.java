package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolResult;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Internal gateway call decorator enforcing upstream output schema validation before disclosure.
 */
public final class GatewaySupport {
    /** Prevents instantiation of this static helper class. */
    private GatewaySupport() {
        throw new UnsupportedOperationException("GatewaySupport cannot be instantiated");
    }

    /**
     * Wraps {@code delegate} so every successful {@link ToolResult} is validated against
     * {@code upstream} via {@link McpValidation#result(ToolDef, ToolResult)} before disclosure.
     *
     * @param upstream immutable upstream tool definition
     * @param delegate upstream tool call handle
     * @return validating {@link ToolCall} decorator
     */
    public static ToolCall validating(ToolDef upstream, ToolCall delegate) {
        return new ValidatingToolCall(upstream, delegate);
    }

    /** Decorator validating upstream tool results against the pinned upstream schema before disclosure. */
    private static final class ValidatingToolCall implements ToolCall {
        private final ToolDef upstream;
        private final ToolCall delegate;
        private final CompletionStage<ToolResult> validatedResult;

        /** Wraps {@code delegate} enforcing {@link McpValidation#result} before exposing results. */
        private ValidatingToolCall(ToolDef upstream, ToolCall delegate) {
            this.upstream = upstream;
            this.delegate = delegate;
            this.validatedResult = delegate.result().handle((res, err) -> {
                if (err != null || res == null) {
                    throw new McpFailure("BAD_OUTPUT", "local");
                }
                if (res.outcome() == Outcome.SUCCESS) {
                    McpValidation.result(this.upstream, res);
                }
                return res;
            });
        }

        /** Returns the schema-validated result stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return validatedResult;
        }

        /** Delegates progress observation to the upstream call. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return delegate.progress();
        }

        /** Delegates cancellation to the upstream call. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return delegate.cancel();
        }
    }
}
