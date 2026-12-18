package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.TransferCoordinator;
import io.github.izuloom.korda.workspace.BlobRef;
import java.time.Clock;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/**
 * Asynchronous multipart content transfer service verifying part and whole-object SHA-256 digests,
 * enforcing quota and expiry bounds, and atomically publishing objects without full-object heap
 * buffering.
 */
public interface TransferService {
    /**
     * Opens a {@link TransferService} borrowing a durable receiving {@link TransferStore}, UTC
     * {@link Clock}, and worker {@link Executor}.
     *
     * @param store durable receiving transfer store
     * @param utc UTC wall clock for expiry validation
     * @param io bounded worker executor
     * @return opened {@link TransferService}
     * @throws NullPointerException if any argument is null
     */
    static TransferService open(TransferStore store, Clock utc, Executor io) {
        return TransferCoordinator.open(store, utc, io);
    }

    /**
     * Reserves quota and idempotently begins a transfer bound to {@code spec} and {@code ctx}.
     *
     * @param spec validated transfer specification
     * @param ctx trusted caller context
     * @return stage completing with the {@link TransferState}
     */
    CompletionStage<TransferState> begin(TransferSpec spec, CallContext ctx);

    /**
     * Verifies index, exact part length, and SHA-256 {@code digest}, stages the part copy
     * idempotently (rejecting conflicting bytes with {@code IDEMPOTENCY_CONFLICT}), and returns the
     * updated state.
     *
     * @param id transfer identifier
     * @param index zero-based part index
     * @param bytes raw part payload bytes
     * @param digest expected 64-character lowercase SHA-256 hex digest of {@code bytes}
     * @param ctx trusted caller context
     * @return stage completing with the updated {@link TransferState}
     */
    CompletionStage<TransferState> putPart(
            String id, int index, byte[] bytes, String digest, CallContext ctx);

    /**
     * Returns a freshly authorized snapshot of transfer {@code id}.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing with the current {@link TransferState}
     */
    CompletionStage<TransferState> status(String id, CallContext ctx);

    /**
     * Verifies all required parts in numeric order by streaming reread, checks total length and
     * whole-object SHA-256, and atomically publishes the object once.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing with the committed {@link BlobRef}
     */
    CompletionStage<BlobRef> commit(String id, CallContext ctx);

    /**
     * Idempotently aborts an uncommitted transfer and releases staging; aborting an already
     * committed transfer preserves the committed object.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing when abort settles
     */
    CompletionStage<Void> abort(String id, CallContext ctx);
}
