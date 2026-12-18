package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.InputChunk;
import io.github.izuloom.korda.execution.InputMode;
import io.github.izuloom.korda.execution.WriteAck;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serialized single-writer standard input coordinator enforcing {@link InputMode#CLOSED} vs
 * {@link InputMode#STREAM}, bounded 65,536-entry idempotent write ledger, gap detection
 * ({@code INPUT_GAP}), flush-ambiguity sealing ({@code INPUT_UNKNOWN}), and idempotent EOF closing.
 */
public final class InputWriter {
    /** Maximum number of confirmed writes retained in the private per-live-writer ledger. */
    public static final int MAX_LEDGER_ENTRIES = 65_536;

    private final InputMode mode;
    private final Executor io;
    private final String traceId;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Long, LedgerEntry> ledger = new HashMap<>();

    private OutputStream stream;
    private boolean streamBound;
    private long confirmedSeq;
    private long acceptedThrough;
    private boolean closed;
    private boolean sealedUnknown;

    /**
     * Creates a new standard input writer for one live execution handle.
     *
     * @param mode configured {@link InputMode}
     * @param io bounded blocking I/O executor
     * @param traceId correlation trace identifier
     */
    public InputWriter(InputMode mode, Executor io, String traceId) {
        this.mode = Objects.requireNonNull(mode, "mode");
        this.io = Objects.requireNonNull(io, "io");
        this.traceId = Objects.requireNonNull(traceId, "traceId");
    }

    /**
     * Binds the live process stdin stream upon process handoff; immediately closes stdin when
     * {@link InputMode#CLOSED} or when {@link #closeInput()} was requested before launch.
     *
     * @param stdin borrowed process standard input stream
     */
    public void bind(OutputStream stdin) {
        Objects.requireNonNull(stdin, "stdin");
        lock.lock();
        try {
            if (streamBound) {
                return;
            }
            this.stream = stdin;
            this.streamBound = true;
            if (mode == InputMode.CLOSED || closed || sealedUnknown) {
                closeQuietly();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Permanently seals this writer with {@code INPUT_UNKNOWN} on disconnect, owner loss, or
     * abrupt process exit, discarding the volatile write ledger and closing the underlying stream.
     */
    public void sealUnknown() {
        lock.lock();
        try {
            sealedUnknown = true;
            ledger.clear();
            closeQuietly();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes one sequenced {@link InputChunk} to stdin on the borrowed I/O executor, acknowledging
     * only after {@link OutputStream#flush()} succeeds.
     *
     * @param chunk validated sequenced input chunk
     * @return stage completing with cumulative {@link WriteAck}
     */
    public CompletionStage<WriteAck> write(InputChunk chunk) {
        Objects.requireNonNull(chunk, "chunk");
        if (mode == InputMode.CLOSED) {
            return CompletableFuture.failedFuture(Errors.of("CLOSED", traceId));
        }
        byte[] payload = chunk.bytes();
        String hash = ExecutionCodec.sha256Hex(payload);
        long seq = chunk.seq();

        CompletableFuture<WriteAck> future = new CompletableFuture<>();
        try {
            io.execute(() -> executeWrite(seq, payload, hash, future));
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(Errors.busy(traceId, Duration.ofSeconds(1)));
        }
        return future;
    }

    /**
     * Idempotently closes standard input after any unambiguous in-flight write completes, sending
     * at most one EOF to the child process.
     *
     * @return stage completing once stdin is closed
     */
    public CompletionStage<Void> closeInput() {
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            io.execute(() -> {
                lock.lock();
                try {
                    if (!closed) {
                        closed = true;
                        closeQuietly();
                    }
                    future.complete(null);
                } catch (Throwable ex) {
                    future.completeExceptionally(Errors.sanitize(ex, "INPUT_UNKNOWN", traceId));
                } finally {
                    lock.unlock();
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(Errors.busy(traceId, Duration.ofSeconds(1)));
        }
        return future;
    }

    /**
     * Executes one serialized write under the writer lock, enforcing idempotency, gap checks,
     * ledger capacity, and flush-failure sealing.
     */
    private void executeWrite(long seq, byte[] payload, String hash, CompletableFuture<WriteAck> future) {
        lock.lock();
        try {
            if (sealedUnknown) {
                future.completeExceptionally(Errors.of("INPUT_UNKNOWN", traceId));
                return;
            }
            if (seq <= confirmedSeq) {
                LedgerEntry existing = ledger.get(seq);
                if (existing != null && existing.sha256.equals(hash)) {
                    future.complete(new WriteAck(seq, existing.acceptedThrough));
                } else {
                    future.completeExceptionally(Errors.of("IDEMPOTENCY_CONFLICT", traceId));
                }
                return;
            }
            if (closed) {
                future.completeExceptionally(Errors.of("CLOSED", traceId));
                return;
            }
            if (seq > confirmedSeq + 1L) {
                future.completeExceptionally(Errors.of("INPUT_GAP", traceId));
                return;
            }
            if (ledger.size() >= MAX_LEDGER_ENTRIES) {
                closed = true;
                closeQuietly();
                future.completeExceptionally(Errors.of("LIMIT_UNENFORCEABLE", traceId));
                return;
            }
            if (!streamBound || stream == null) {
                future.completeExceptionally(Errors.unavailable(traceId, java.util.Optional.of(Duration.ofMillis(100))));
                return;
            }

            try {
                stream.write(payload);
                stream.flush();
                if (Thread.currentThread().isInterrupted()) {
                    sealedUnknown = true;
                    ledger.clear();
                    closeQuietly();
                    future.completeExceptionally(Errors.of("INPUT_UNKNOWN", traceId));
                    return;
                }
                acceptedThrough = Math.addExact(acceptedThrough, payload.length);
                confirmedSeq = seq;
                ledger.put(seq, new LedgerEntry(hash, acceptedThrough));
                future.complete(new WriteAck(seq, acceptedThrough));
            } catch (IOException | RuntimeException ex) {
                sealedUnknown = true;
                ledger.clear();
                closeQuietly();
                future.completeExceptionally(Errors.of("INPUT_UNKNOWN", traceId));
            }
        } finally {
            lock.unlock();
        }
    }

    /** Closes the bound stdin stream at most once, ignoring close I/O errors. */
    private void closeQuietly() {
        if (stream != null) {
            OutputStream toClose = stream;
            stream = null;
            try {
                toClose.close();
            } catch (IOException ignored) {
                // Closing an already broken child pipe is harmless during teardown
            }
        }
    }

    /** Saved digest and cumulative offset for one confirmed write sequence. */
    private record LedgerEntry(String sha256, long acceptedThrough) {}
}
