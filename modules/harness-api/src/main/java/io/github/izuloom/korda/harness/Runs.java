package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Scoped asynchronous service for admitting, inspecting, watching, cancelling, and resuming runs.
 *
 * <p>Every operation reauthorizes {@link CallContext}. {@link #get(RunId, CallContext)} and
 * {@link #watch(RunId, Cursor, CallContext)} are read-only. {@link #cancel(RunId, CancelRequest, CallContext)}
 * halts scheduling independently of downstream receipts. {@link #resume(ResumeRequest, CallContext)}
 * requires a durable checkpoint, exclusive lease claim, known effects, and a verified adapter.
 */
public interface Runs {
    /**
     * Atomically reserves the branch head under the caller's idempotency key and admits a new run.
     *
     * @param request immutable run admission request
     * @param caller authenticated call context carrying subject, namespace, scopes, deadline, and idempotency key
     * @return stage completing with a scoped {@link RunHandle}, or failing with {@link HarnessException}
     */
    CompletionStage<RunHandle> submit(RunRequest request, CallContext caller);

    /**
     * Reads a point-in-time authorized snapshot of a run.
     *
     * @param id durable run identifier
     * @param caller authenticated call context
     * @return stage completing with the current {@link RunSnapshot}, or failing with {@link HarnessException}
     */
    CompletionStage<RunSnapshot> get(RunId id, CallContext caller);

    /**
     * Subscribes to ordered run events strictly after {@code after}.
     *
     * @param id durable run identifier
     * @param after empty cursor for the stream origin, or an exclusive scope-bound continuation cursor
     * @param caller authenticated call context revalidated before replay and delivery
     * @return reactive publisher emitting authorized {@link RunEvent} instances
     */
    Flow.Publisher<RunEvent> watch(RunId id, Cursor after, CallContext caller);

    /**
     * Requests cancellation of an active run using optimistic concurrency on its revision.
     *
     * @param id durable run identifier
     * @param request cancellation reason and expected run revision
     * @param caller authenticated call context
     * @return stage completing with a {@link CancelAck}, or failing with {@link HarnessException}
     */
    CompletionStage<CancelAck> cancel(RunId id, CancelRequest request, CallContext caller);

    /**
     * Explicitly resumes a suspended run from a verified durable checkpoint.
     *
     * @param request run identifier, checkpoint identifier, and expected revision
     * @param caller authenticated call context
     * @return stage completing with a {@link ResumeDecision}, or failing with {@link HarnessException}
     */
    CompletionStage<ResumeDecision> resume(ResumeRequest request, CallContext caller);
}
