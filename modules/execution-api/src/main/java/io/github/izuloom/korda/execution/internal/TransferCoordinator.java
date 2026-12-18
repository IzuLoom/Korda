package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.TransferRow;
import io.github.izuloom.korda.execution.TransferService;
import io.github.izuloom.korda.execution.TransferSpec;
import io.github.izuloom.korda.execution.TransferState;
import io.github.izuloom.korda.execution.TransferStore;
import io.github.izuloom.korda.workspace.BlobRef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Default {@link TransferService} coordinator enforcing expiry bounds, part and whole-object
 * SHA-256 verification, idempotent replay, bounded three-attempt CAS retries, and abort-after-commit
 * preservation.
 */
public final class TransferCoordinator implements TransferService {
    private static final int MAX_CAS_ATTEMPTS = 3;

    private final TransferStore store;
    private final Clock utc;
    private final Executor io;

    /**
     * Constructs a transfer coordinator over borrowed store, clock, and worker executor.
     *
     * @param store durable receiving transfer store
     * @param utc UTC wall clock
     * @param io bounded worker executor
     */
    private TransferCoordinator(TransferStore store, Clock utc, Executor io) {
        this.store = Objects.requireNonNull(store, "store");
        this.utc = Objects.requireNonNull(utc, "utc");
        this.io = Objects.requireNonNull(io, "io");
    }

    /**
     * Opens a new {@link TransferService} borrowing {@code store}, {@code utc}, and {@code io}.
     *
     * @param store durable receiving transfer store
     * @param utc UTC wall clock
     * @param io bounded worker executor
     * @return opened {@link TransferService}
     * @throws NullPointerException if any argument is null
     */
    public static TransferService open(TransferStore store, Clock utc, Executor io) {
        return new TransferCoordinator(store, utc, io);
    }

    /**
     * Validates {@code spec} and {@code ctx}, verifies live expiry within 24 hours, and reserves
     * the transfer idempotently on the borrowed I/O executor.
     *
     * @param spec immutable transfer specification
     * @param ctx trusted caller context
     * @return stage completing with the reserved {@link TransferState}
     */
    @Override
    public CompletionStage<TransferState> begin(TransferSpec spec, CallContext ctx) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            Instant now = currentUtc();
            checkCallDeadline(now, ctx);
            if (!spec.expiresAt().isAfter(now)) {
                throw Errors.of("TRANSFER_EXPIRED", ctx.traceId());
            }
            if (spec.expiresAt().isAfter(now.plusMillis(Validation.MAX_DURATION_MILLIS))) {
                throw Errors.of("INVALID_SPEC", ctx.traceId());
            }
            TransferRow row = requireNonNullRow(store.reserve(spec, ctx), ctx.traceId());
            return row.state();
        });
    }

    /**
     * Validates arguments, defensively copies {@code bytes}, checks part length and SHA-256,
     * compares duplicate bytes on replay, and stages under bounded CAS retry.
     *
     * @param id transfer identifier
     * @param index zero-based part index
     * @param bytes raw part payload
     * @param digest expected lowercase SHA-256 hex digest
     * @param ctx trusted caller context
     * @return stage completing with the updated {@link TransferState}
     */
    @Override
    public CompletionStage<TransferState> putPart(
            String id, int index, byte[] bytes, String digest, CallContext ctx) {
        Validation.requireId(id, "id");
        if (index < 0) {
            throw new IllegalArgumentException("index must be nonnegative");
        }
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length < 1 || bytes.length > Validation.TRANSFER_PART_SIZE) {
            throw new IllegalArgumentException("bytes length must be 1..4194304");
        }
        Validation.requireHex64(digest, "digest");
        Objects.requireNonNull(ctx, "ctx");
        byte[] copy = bytes.clone();

        return runAsync(ctx, () -> {
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                Instant now = currentUtc();
                checkCallDeadline(now, ctx);
                TransferRow row = requireNonNullRow(store.load(id, ctx), ctx.traceId());
                if (row.aborted()) {
                    throw Errors.of("CANCELLED", ctx.traceId());
                }
                if (row.state().committed()) {
                    if (row.state().present().contains(index)
                            && PartVerifier.matchesStagedPart(store, row, index, copy, ctx)) {
                        return row.state();
                    }
                    throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
                }
                if (!row.spec().expiresAt().isAfter(now)) {
                    throw Errors.of("TRANSFER_EXPIRED", ctx.traceId());
                }
                PartVerifier.verifyPartBytes(
                        row.spec().blob().length(), index, copy, digest, ctx.traceId());
                if (row.state().present().contains(index)) {
                    if (PartVerifier.matchesStagedPart(store, row, index, copy, ctx)) {
                        return row.state();
                    }
                    throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
                }
                if (store.stage(id, row.revision(), index, copy.clone(), digest, ctx)) {
                    TransferRow updated = requireNonNullRow(store.load(id, ctx), ctx.traceId());
                    return updated.state();
                }
            }
            throw Errors.busy(ctx.traceId(), Duration.ofSeconds(1));
        });
    }

    /**
     * Loads and returns the freshly authorized current state of transfer {@code id}.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing with the current {@link TransferState}
     */
    @Override
    public CompletionStage<TransferState> status(String id, CallContext ctx) {
        Validation.requireId(id, "id");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            Instant now = currentUtc();
            checkCallDeadline(now, ctx);
            TransferRow row = requireNonNullRow(store.load(id, ctx), ctx.traceId());
            if (!row.state().committed() && !row.aborted() && !row.spec().expiresAt().isAfter(now)) {
                throw Errors.of("TRANSFER_EXPIRED", ctx.traceId());
            }
            return row.state();
        });
    }

    /**
     * Verifies all parts in numeric order via streaming reread, validates whole-object SHA-256 and
     * length, and atomically publishes under bounded CAS retry.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing with the committed {@link BlobRef}
     */
    @Override
    public CompletionStage<BlobRef> commit(String id, CallContext ctx) {
        Validation.requireId(id, "id");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                Instant now = currentUtc();
                checkCallDeadline(now, ctx);
                TransferRow row = requireNonNullRow(store.load(id, ctx), ctx.traceId());
                if (row.state().committed()) {
                    return row.spec().blob();
                }
                if (row.aborted()) {
                    throw Errors.of("CANCELLED", ctx.traceId());
                }
                if (!row.spec().expiresAt().isAfter(now)) {
                    throw Errors.of("TRANSFER_EXPIRED", ctx.traceId());
                }
                BlobRef verified = PartVerifier.verifyCompleteTransfer(store, row, ctx);
                if (store.publish(id, row.revision(), verified, ctx)) {
                    return verified;
                }
            }
            throw Errors.busy(ctx.traceId(), Duration.ofSeconds(1));
        });
    }

    /**
     * Idempotently discards an uncommitted transfer under bounded CAS retry while preserving any
     * already committed object.
     *
     * @param id transfer identifier
     * @param ctx trusted caller context
     * @return stage completing when abort settles
     */
    @Override
    public CompletionStage<Void> abort(String id, CallContext ctx) {
        Validation.requireId(id, "id");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                Instant now = currentUtc();
                checkCallDeadline(now, ctx);
                TransferRow row = requireNonNullRow(store.load(id, ctx), ctx.traceId());
                if (row.state().committed() || row.aborted()) {
                    return null;
                }
                if (store.discard(id, row.revision(), ctx)) {
                    return null;
                }
            }
            throw Errors.busy(ctx.traceId(), Duration.ofSeconds(1));
        });
    }

    /**
     * Submits synchronous transfer work to the borrowed executor, returning a stage whose failure
     * is always a sanitized {@link ExecutionException}.
     *
     * @param <T> result type
     * @param ctx caller context supplying trace identity
     * @param work synchronous worker body
     * @return thread-safe completion stage
     */
    private <T> CompletionStage<T> runAsync(CallContext ctx, Supplier<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            io.execute(() -> {
                try {
                    future.complete(work.get());
                } catch (Throwable ex) {
                    future.completeExceptionally(Errors.sanitize(ex, "UNKNOWN", ctx.traceId()));
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(Errors.busy(ctx.traceId(), Duration.ofSeconds(1)));
        }
        return future;
    }

    /** Returns the current UTC instant truncated to whole milliseconds. */
    private Instant currentUtc() {
        return Instant.ofEpochMilli(utc.millis());
    }

    /** Rejects operations whose caller deadline has already elapsed. */
    private static void checkCallDeadline(Instant now, CallContext ctx) {
        if (now.isAfter(ctx.deadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", ctx.traceId());
        }
    }

    /** Ensures the receiving store returned a non-null transfer row. */
    private static TransferRow requireNonNullRow(TransferRow row, String traceId) {
        if (row == null) {
            throw Errors.of("NOT_FOUND", traceId);
        }
        return row;
    }
}
