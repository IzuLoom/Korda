package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.workspace.BlobRef;
import java.io.InputStream;
import java.time.Instant;

/**
 * Synchronous durable receiving-store SPI used by {@link TransferService} for quota reservation,
 * CAS part staging, streaming reread verification, atomic publication, discard, and expiry sweeps.
 */
public interface TransferStore {
    /**
     * Reserves quota and durably binds {@code spec} under the scoped replay key in {@code ctx},
     * returning revision 1 or an exact idempotent existing row.
     *
     * @param spec immutable transfer specification
     * @param ctx trusted caller context
     * @return reserved {@link TransferRow}
     */
    TransferRow reserve(TransferSpec spec, CallContext ctx);

    /**
     * Reauthorizes {@code ctx} and loads one consistent {@link TransferRow} view including
     * committed or aborted status.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return current {@link TransferRow}
     */
    TransferRow load(String id, CallContext ctx);

    /**
     * Conditionally stages a verified copy of part {@code index} at {@code revision}, incrementing
     * revision atomically on success.
     *
     * @param id transfer identifier
     * @param revision expected current CAS revision
     * @param index zero-based part index
     * @param bytes raw part bytes
     * @param digest verified lowercase SHA-256 hex digest of {@code bytes}
     * @param ctx trusted caller context
     * @return {@code true} if staged; {@code false} on stale CAS revision
     */
    boolean stage(String id, long revision, int index, byte[] bytes, String digest, CallContext ctx);

    /**
     * Opens a caller-owned immutable {@link InputStream} for staged part {@code index} at
     * {@code revision}. Caller must close the returned stream.
     *
     * @param id transfer identifier
     * @param revision expected transfer revision
     * @param index zero-based part index
     * @param ctx trusted caller context
     * @return immutable part byte stream
     */
    InputStream openPart(String id, long revision, int index, CallContext ctx);

    /**
     * Rechecks authorization and atomically publishes {@code blob} at {@code revision}, making the
     * object visible once.
     *
     * @param id transfer identifier
     * @param revision expected current CAS revision
     * @param blob verified whole-object {@link BlobRef}
     * @param ctx trusted caller context
     * @return {@code true} if published; {@code false} on stale CAS revision
     */
    boolean publish(String id, long revision, BlobRef blob, CallContext ctx);

    /**
     * Conditionally marks an uncommitted row at {@code revision} as aborted and frees staging.
     *
     * @param id transfer identifier
     * @param revision expected current CAS revision
     * @param ctx trusted caller context
     * @return {@code true} if discarded; {@code false} on stale CAS revision
     */
    boolean discard(String id, long revision, CallContext ctx);

    /**
     * Removes up to {@code limit} (1..256) expired uncommitted transfers as of {@code now} in
     * expiry then ID order, returning the number removed.
     *
     * @param now current UTC instant in whole milliseconds
     * @param limit maximum expired rows to sweep ({@code 1..256})
     * @return count of expired uncommitted transfers removed
     */
    int sweep(Instant now, int limit);
}
