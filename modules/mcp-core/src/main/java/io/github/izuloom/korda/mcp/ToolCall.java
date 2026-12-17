package io.github.izuloom.korda.mcp;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Nonblocking, thread-safe handle to a single started MCP tool invocation.
 *
 * <p>All accessors are nonblocking and safe for concurrent callers. Operational outcomes are
 * delivered via {@link #result()}, optional backpressure-aware progress via {@link #progress()},
 * and at-most-once cancellation signalling via {@link #cancel()}. Cancelling a progress
 * subscription never stops the underlying tool operation.
 */
public interface ToolCall {

    /**
     * Returns the shared read-only terminal stage for this invocation.
     *
     * <p>Every call returns the same terminal computation, representing operational outcomes in
     * {@link ToolResult}.
     *
     * @return non-null read-only completion stage resolving to the terminal {@link ToolResult}
     */
    public CompletionStage<ToolResult> result();

    /**
     * Returns a single-subscriber {@link Flow.Publisher} emitting coalesced {@link Progress} samples.
     *
     * <p>The publisher accepts at most one subscriber, enforces positive demand, coalesces to the
     * newest pending sample under pressure, and drops undemanded samples upon termination. Any
     * additional subscriber fails via {@code onError} with {@link IllegalStateException}, and
     * nonpositive demand fails via {@code onError} with {@link IllegalArgumentException}.
     *
     * @return non-null progress publisher bound to this invocation
     */
    public Flow.Publisher<Progress> progress();

    /**
     * Requests cancellation of the invocation at most once and shares the acknowledgement stage.
     *
     * <p>Subsequent calls before termination share the same pending acknowledgement stage; calls
     * after terminal resolution return a stage completed with {@link CancelStatus#ALREADY_TERMINAL}.
     * A cancellation acknowledgement never asserts rollback.
     *
     * @return non-null completion stage resolving to the {@link CancelStatus}
     */
    public CompletionStage<CancelStatus> cancel();
}
