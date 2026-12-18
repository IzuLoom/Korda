package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.ToolDirectory;
import java.time.Instant;
import java.util.concurrent.CompletionStage;

/**
 * Lifetime handle for one started MCP stdio or Servlet endpoint.
 *
 * <p>Exposes the read-only identity-filtered {@link ToolDirectory} and coordinated nonblocking
 * shutdown via {@link #drain(Instant)} and {@link #close()}. Host-owned executors, Servlet
 * containers, handlers, and providers remain untouched on shutdown.
 */
public interface RunningServer extends AutoCloseable {

    /**
     * Returns the endpoint's read-only identity-filtered {@link ToolDirectory}.
     *
     * @return non-null directory view (operations fail with {@code CLOSED} once closed)
     */
    ToolDirectory directory();

    /**
     * Seals admission of new work, allows active invocations to settle up to {@code deadline},
     * releases owned transports and cursors, and resolves once cleanup is complete.
     *
     * <p>The first call creates a shared stage observed by subsequent calls. Missing cleanup proof
     * completes exceptionally with {@link io.github.izuloom.korda.mcp.McpFailure} code
     * {@code UNAVAILABLE}.
     *
     * @param deadline exclusive UTC ceiling for graceful drain
     * @return shared completion stage resolving on verified cleanup
     */
    CompletionStage<Void> drain(Instant deadline);

    /**
     * Initiates one idempotent nonblocking drain capped at five seconds without closing host-owned
     * executors or Servlet containers.
     */
    @Override
    void close();
}
