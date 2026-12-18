package io.github.izuloom.korda.execution;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Scoped handle to a submitted or attached execution providing event observation, optional
 * standard input writing for the original submitter, and initial terminal receipt completion.
 *
 * <p>Cancelling a subscription or derived future never cancels the underlying process.
 */
public interface ExecutionHandle {
    /**
     * Returns the immutable execution identifier bound to this handle.
     *
     * @return owning {@link ExecutionId}
     */
    ExecutionId id();

    /**
     * Creates a new single-subscriber {@link Flow.Publisher} streaming authorized events strictly
     * after the later of this handle's attach floor and {@code after}.
     *
     * @param after requested starting cursor
     * @return single-subscriber publisher enforcing positive demand
     */
    Flow.Publisher<ExecutionEvent> events(Cursor after);

    /**
     * Writes one sequenced standard input chunk when this handle holds original {@code STREAM}
     * writer authority, acknowledging only after pipe flush.
     *
     * @param chunk sequenced input payload chunk
     * @return stage completing with the cumulative {@link WriteAck}
     */
    CompletionStage<WriteAck> write(InputChunk chunk);

    /**
     * Idempotently closes standard input after any unambiguous in-flight write completes, sending
     * a single EOF to the child process.
     *
     * @return stage completing when stdin EOF has been delivered
     */
    CompletionStage<Void> closeInput();

    /**
     * Observes the immutable initial durable terminal {@link ExecutionReceipt} (revision 1), or
     * fails explicitly with {@code UNKNOWN} if observation is irrecoverable.
     *
     * @return stage completing with the initial terminal receipt
     */
    CompletionStage<ExecutionReceipt> completion();
}
