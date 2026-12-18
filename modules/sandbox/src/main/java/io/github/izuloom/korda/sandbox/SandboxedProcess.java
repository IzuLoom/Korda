package io.github.izuloom.korda.sandbox;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CompletionStage;

/**
 * Handle to one confirmed process running inside a {@link SandboxLease}.
 *
 * <p>Callers must claim {@link #stdin()}, {@link #stdout()}, and {@link #stderr()} before waiting
 * on {@link #awaitExit()} and drain output streams concurrently. Process cleanup via
 * {@link #closeAsync()} does not release the enclosing workspace lease.
 */
public interface SandboxedProcess {

    /**
     * Returns the target-scoped opaque process reference assigned upon confirmed handoff.
     *
     * @return opaque process identifier
     */
    String processRef();

    /**
     * Returns the borrowed standard input stream wrapper for this process.
     *
     * @return standard input {@link OutputStream}
     */
    OutputStream stdin();

    /**
     * Returns the borrowed standard output stream wrapper for this process.
     *
     * @return standard output {@link InputStream}
     */
    InputStream stdout();

    /**
     * Returns the borrowed standard error stream wrapper for this process.
     *
     * @return standard error {@link InputStream}
     */
    InputStream stderr();

    /**
     * Returns a stage completing with the authoritative terminal {@link Exit} observation.
     *
     * @return stage completing with {@link Exit}
     */
    CompletionStage<Exit> awaitExit();

    /**
     * Initiates cooperative termination (EOF or verified cooperative signal) without asserting exit.
     *
     * @return stage completing once stop initiation is acknowledged
     */
    CompletionStage<Void> requestStop();

    /**
     * Initiates forceful backend termination without asserting exit.
     *
     * @return stage completing once force-stop initiation is acknowledged
     */
    CompletionStage<Void> forceStop();

    /**
     * Joins stream and process-level resource cleanup and returns a process-level
     * {@link CleanupReceipt} reporting any remaining lease-level obligations such as group proof or
     * authority release.
     *
     * @return stage completing with the cleanup receipt
     */
    CompletionStage<CleanupReceipt> closeAsync();
}
