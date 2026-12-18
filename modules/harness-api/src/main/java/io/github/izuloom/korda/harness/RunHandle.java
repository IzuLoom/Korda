package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Scoped observer handle for an admitted run returned by {@link Runs#submit(RunRequest, CallContext)}.
 *
 * <p>Captures the submitting subject at creation and revalidates authorization on every access.
 * Cancelling an event subscription has no effect on run execution. {@link #completion()} resolves to
 * a single terminal {@link RunSnapshot}, including for failed or cancelled runs.
 */
public interface RunHandle {
    /**
     * Returns the durable identifier of the bound run.
     *
     * @return the run identifier
     */
    RunId id();

    /**
     * Reads a fresh authorized snapshot of the run's current state.
     *
     * @return stage completing with the latest {@link RunSnapshot}, or failing with {@link HarnessException}
     */
    CompletionStage<RunSnapshot> snapshot();

    /**
     * Subscribes to ordered run events strictly after {@code after}.
     *
     * @param after empty cursor for the stream origin, or an exclusive continuation cursor
     * @return reactive publisher emitting authorized {@link RunEvent} items
     */
    Flow.Publisher<RunEvent> events(Cursor after);

    /**
     * Reauthorizes the captured caller on terminal delivery and issues an exclusive replay cursor.
     * Cancelling the returned stage never cancels the run.
     *
     * @return stage completing with the terminal {@link RunSnapshot}, or failing with
     *     {@link HarnessException} if access expired, was revoked or the driver lost ownership
     */
    CompletionStage<RunSnapshot> completion();
}
