package io.github.izuloom.korda.mcp;

/**
 * Host or bridge service interface executing one validated, authorized MCP tool invocation.
 *
 * <p>Implementations must support concurrent independent invocations, return without blocking on
 * the caller thread, preserve the supplied operation and trace identity, abstain from implicit
 * retries, and classify post-dispatch ambiguity as {@link Outcome#UNKNOWN}.
 */
public interface ToolHandler {

    /**
     * Starts a single validated, authorized invocation and returns its handle without blocking.
     *
     * @param invocation non-null authorized invocation context and request
     * @return non-null handle observing the started invocation
     * @throws NullPointerException if {@code invocation} is null
     */
    public ToolCall invoke(Invocation invocation);
}
