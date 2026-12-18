package io.github.izuloom.korda.execution;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Live running process handle supplied by an {@link ExecutionBackend}, exposing exclusive borrowed
 * pipe endpoints, exit observation, cooperative-to-forced stop, and independent cleanup proof.
 */
public interface Running {
    /**
     * Returns an immutable target-side snapshot of the process identity and state.
     *
     * @return immutable {@link ProcessView}
     */
    ProcessView view();

    /**
     * Returns the exclusive borrowed standard input stream for the process.
     *
     * @return process stdin {@link OutputStream}
     */
    OutputStream stdin();

    /**
     * Returns the exclusive borrowed standard output stream for the process.
     *
     * @return process stdout {@link InputStream}
     */
    InputStream stdout();

    /**
     * Returns the exclusive borrowed standard error stream for the process.
     *
     * @return process stderr {@link InputStream}
     */
    InputStream stderr();

    /**
     * Observes authoritative process termination without initiating any stop side effect.
     *
     * @return stage completing with the verified {@link ExitFact}
     */
    CompletionStage<ExitFact> exit();

    /**
     * Initiates idempotent cooperative termination followed by forced escalation within
     * {@code grace} (0 to 30,000 ms).
     *
     * @param grace cooperative grace duration before forced termination
     * @return stage completing when stop escalation finishes
     */
    CompletionStage<Void> stop(Duration grace);

    /**
     * Proves process-group quiescence and releases backend resources independently of process exit.
     * Safe to retry.
     *
     * @return stage completing with {@link Cleanup#CLEAN} or {@link Cleanup#CLEANUP_PENDING}
     */
    CompletionStage<Cleanup> finish();
}
