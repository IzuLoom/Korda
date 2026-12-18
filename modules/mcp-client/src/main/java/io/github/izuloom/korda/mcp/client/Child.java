package io.github.izuloom.korda.mcp.client;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.concurrent.CompletionStage;

/**
 * Exclusively borrowed stdio handle and shutdown control for a supervised MCP child process.
 *
 * <p>{@link #stdout()} and {@link #stdin()} carry UTF-8 JSON-RPC lines only; separate stderr output
 * must never appear on either stream. Raw streams are never reused across generations.
 */
public interface Child extends AutoCloseable {

    /**
     * Returns the exclusively borrowed child standard output stream carrying protocol responses.
     *
     * @return non-null binary input stream reading child stdout
     */
    InputStream stdout();

    /**
     * Returns the exclusively borrowed child standard input stream receiving protocol requests.
     *
     * @return non-null binary output stream writing to child stdin
     */
    OutputStream stdin();

    /**
     * Returns a shared completion stage resolving to the child's actual process exit code, or
     * failing exceptionally if exit evidence cannot be obtained.
     *
     * @return completion stage yielding the process exit code
     */
    CompletionStage<Integer> exit();

    /**
     * Idempotently closes input and stops the complete owned process tree by {@code deadline}.
     *
     * @param deadline exclusive UTC ceiling for graceful EOF and forced process-tree termination
     * @return completion stage yielding {@code true} only when the entire owned process tree is
     *     confirmed stopped before {@code deadline}, or {@code false} when cleanup could not be
     *     verified
     */
    CompletionStage<Boolean> stop(Instant deadline);

    /**
     * Initiates an idempotent stop capped at five seconds (at most two seconds for graceful EOF and
     * remaining time for forced cleanup).
     */
    @Override
    void close();
}
