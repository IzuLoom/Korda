package io.github.izuloom.korda.mcp.server;

/**
 * Lease-like handle representing one unique tool, resource, or prompt registration in an
 * {@link McpServerBuilder} catalog.
 *
 * <p>Removal is atomic and bound strictly to the captured entry token so a stale registration can
 * never remove a later replacement registered under the same name or URI.
 */
public interface Registration extends AutoCloseable {

    /**
     * Atomically removes the captured entry token if it is still active and invalidates directory
     * cursors immediately.
     *
     * @return {@code true} to exactly one successful remover, and {@code false} thereafter or if a
     *     replacement now occupies the key
     */
    boolean unregister();

    /**
     * Invokes {@link #unregister()} idempotently and ignores its boolean outcome.
     */
    @Override
    void close();
}
