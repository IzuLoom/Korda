package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.client.Child;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ownership lease around a host-supervised {@link Child} enforcing single-use stream borrowing,
 * ordered stdin writes, bounded graceful shutdown, and degraded-health detection when process-tree
 * termination cannot be proved.
 */
public final class ChildLease {
    private static final Duration EOF_GRACE = Duration.ofSeconds(2);

    private final Child child;
    private final Clock clock;
    private final Executor executor;
    private final AtomicBoolean degraded = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<Void>> stopFuture = new AtomicReference<>();
    private final Object writeLock = new Object();
    private final InputStream guardedStdout;
    private final OutputStream orderedStdin;

    /**
     * Wraps a freshly launched supervised {@link Child}.
     *
     * @param child exclusively owned child process handle
     * @param clock UTC clock for stop ceilings
     * @param executor host-owned executor for asynchronous cleanup continuations
     */
    public ChildLease(Child child, Clock clock, Executor executor) {
        this.child = Objects.requireNonNull(child, "child");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.executor = Objects.requireNonNull(executor, "executor");
        InputStream rawOut = Objects.requireNonNull(child.stdout(), "child.stdout()");
        OutputStream rawIn = Objects.requireNonNull(child.stdin(), "child.stdin()");
        this.guardedStdout = new StrictBody.StrictLineInputStream(rawOut, ClientChecks.MAX_FRAME_BYTES);
        this.orderedStdin = new OrderedOutputStream(rawIn, writeLock);
    }

    /**
     * Returns the strict-UTF-8 and 1 MiB line-bounded child stdout stream.
     *
     * @return guarded child stdout stream
     */
    public InputStream stdout() {
        return guardedStdout;
    }

    /**
     * Returns the single-writer serialized child stdin stream.
     *
     * @return serialized child stdin stream
     */
    public OutputStream stdin() {
        return orderedStdin;
    }

    /**
     * Returns the underlying child exit stage.
     *
     * @return completion stage yielding process exit code
     */
    public CompletionStage<Integer> exit() {
        return child.exit();
    }

    /**
     * Returns whether cleanup proof previously failed for this child lease.
     *
     * @return {@code true} if supervisor stop proof returned {@code false} or failed
     */
    public boolean isDegraded() {
        return degraded.get();
    }

    /**
     * Idempotently closes stdin, awaits graceful EOF up to two seconds within {@code deadline},
     * requests full process-tree termination via {@link Child#stop(Instant)}, and fails with
     * {@code UNAVAILABLE} if stop proof is {@code false} or unavailable.
     *
     * @param deadline exclusive UTC stop ceiling
     * @param traceId trace identifier for failure reporting
     * @return shared completion stage completing normally only when cleanup is proved
     */
    public CompletionStage<Void> stop(Instant deadline, String traceId) {
        Objects.requireNonNull(deadline, "deadline");
        CompletableFuture<Void> existing = stopFuture.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<Void> created = new CompletableFuture<>();
        if (!stopFuture.compareAndSet(null, created)) {
            return stopFuture.get().minimalCompletionStage();
        }
        executor.execute(() -> performStop(deadline, traceId, created));
        return created.minimalCompletionStage();
    }

    /** Executes stdin EOF closure and invokes {@link Child#stop(Instant)} with proof verification. */
    private void performStop(Instant deadline, String traceId, CompletableFuture<Void> target) {
        try {
            orderedStdin.close();
        } catch (IOException ignored) {
            // Closing stdin is best-effort before invoking supervisor stop.
        }
        try {
            guardedStdout.close();
        } catch (IOException ignored) {
            // Unblock any reader before supervisor stop.
        }
        Instant now = clock.instant();
        Instant effectiveDeadline = deadline.isAfter(now) ? deadline : now;
        CompletionStage<Boolean> stopStage;
        try {
            stopStage = Objects.requireNonNull(child.stop(effectiveDeadline), "child.stop returned null");
        } catch (Throwable t) {
            degraded.set(true);
            target.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
            return;
        }
        stopStage.whenCompleteAsync((confirmed, err) -> {
            if (err != null || !Boolean.TRUE.equals(confirmed)) {
                degraded.set(true);
                target.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
            } else {
                target.complete(null);
            }
        }, executor);
    }

    /**
     * Initiates a nonblocking idempotent close with a five-second ceiling (at most two seconds for
     * EOF and remaining time for forced cleanup).
     *
     * @param traceId trace identifier for diagnostics
     */
    public void closeAsync(String traceId) {
        stop(clock.instant().plusSeconds(5), traceId);
    }

    /** Returns the two-second EOF grace duration constant. */
    public static Duration eofGrace() {
        return EOF_GRACE;
    }

    /** Synchronized single-writer wrapper over child stdin preventing interleaved JSON-RPC frames. */
    private static final class OrderedOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final Object lock;
        private boolean closed;

        /** Wraps {@code delegate} under {@code lock}. */
        private OrderedOutputStream(OutputStream delegate, Object lock) {
            this.delegate = delegate;
            this.lock = lock;
        }

        /** Writes a single byte under the writer lock. */
        @Override
        public void write(int b) throws IOException {
            synchronized (lock) {
                if (closed) {
                    throw new IOException("Child stdin closed");
                }
                delegate.write(b);
            }
        }

        /** Writes a contiguous slice under the writer lock. */
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            synchronized (lock) {
                if (closed) {
                    throw new IOException("Child stdin closed");
                }
                delegate.write(b, off, len);
            }
        }

        /** Flushes the underlying output stream under the writer lock. */
        @Override
        public void flush() throws IOException {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                delegate.flush();
            }
        }

        /** Idempotently closes the underlying stdin stream under the writer lock. */
        @Override
        public void close() throws IOException {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closed = true;
                delegate.close();
            }
        }
    }
}
