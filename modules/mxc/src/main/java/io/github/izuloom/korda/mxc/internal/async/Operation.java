package io.github.izuloom.korda.mxc.internal.async;

import io.github.izuloom.korda.mxc.CancellationDisposition;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.internal.lifetime.Notifications;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A result decision and its independently retained physical cleanup obligation. */
public final class Operation<T> implements MxcOperation<T> {
    private final Object lock;
    private final Runnable onCancel;
    private final CompletableFuture<T> result = new CompletableFuture<>();
    private final CompletionStage<T> view = result.minimalCompletionStage();
    private final CompletionStage<CleanupReport> cleanup;
    private boolean terminal;
    private boolean cancelled;

    /** Creates an observation with a dedicated lock and the supplied cancellation and cleanup hooks. */
    public Operation(Runnable onCancel, CompletionStage<CleanupReport> cleanup) {
        this(new Object(), onCancel, cleanup);
    }

    /** Creates an observation sharing the owner's lock so completion and cancellation are serialized. */
    public Operation(Object lock, Runnable onCancel, CompletionStage<CleanupReport> cleanup) {
        this.lock = Objects.requireNonNull(lock);
        this.onCancel = Objects.requireNonNull(onCancel);
        // Prevent a writable caller-provided future from escaping through this API.
        this.cleanup = Objects.requireNonNull(cleanup).toCompletableFuture().minimalCompletionStage();
    }

    /** Returns a read only view of the terminal observation. */
    @Override public CompletionStage<T> completion() { return view; }
    /** Returns a stage that completes when native cleanup has finished. */
    @Override public CompletionStage<CleanupReport> cleanup() { return cleanup; }

    /** Claims cancellation while open, signals the owner and publishes cancellation to observers. */
    @Override public CancellationDisposition cancel() {
        synchronized (lock) {
            if (cancelled) return CancellationDisposition.ALREADY_REQUESTED;
            if (terminal) return CancellationDisposition.ALREADY_COMPLETED;
            cancelled = true;
            terminal = true;
        }
        // Internal flag/registry changes only; never consumer or native code.
        try { onCancel.run(); }
        finally { Notifications.fail(result, new CancellationException("MXC operation observation cancelled")); }
        return CancellationDisposition.ACCEPTED;
    }

    /** Reports whether a caller has claimed cancellation. */
    public boolean cancelled() { synchronized (lock) { return cancelled; } }
    /** Reports whether a terminal outcome has been claimed, even before observers receive it. */
    public boolean terminal() { synchronized (lock) { return terminal; } }

    /** Publishes a successful value if no other outcome has claimed the operation. */
    public boolean succeed(T value) {
        Objects.requireNonNull(value);
        synchronized (lock) {
            if (terminal) return false;
            terminal = true;
        }
        Notifications.succeed(result, value);
        return true;
    }

    /** Publishes a failure if no other outcome has claimed the operation. */
    public boolean fail(Throwable failure) {
        Objects.requireNonNull(failure);
        synchronized (lock) {
            if (terminal) return false;
            terminal = true;
        }
        Notifications.fail(result, failure);
        return true;
    }

    /** Waits interruptibly for the value and propagates its underlying failure. */
    @Override public T await() throws InterruptedException {
        try { return result.get(); }
        catch (ExecutionException failure) { throw unchecked(failure.getCause()); }
    }

    /** Waits interruptibly up to the observation timeout without changing native execution. */
    @Override public T await(Duration timeout) throws InterruptedException, TimeoutException {
        Objects.requireNonNull(timeout);
        if (timeout.isNegative()) throw new IllegalArgumentException("Negative observation timeout");
        final long nanos;
        try { nanos = timeout.toNanos(); }
        catch (ArithmeticException overflow) { throw new IllegalArgumentException("Observation timeout is too large", overflow); }
        try { return result.get(nanos, TimeUnit.NANOSECONDS); }
        catch (ExecutionException failure) { throw unchecked(failure.getCause()); }
    }

    /** Propagates runtime failures and errors and wraps an unexpected checked failure. */
    private static RuntimeException unchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("Unexpected checked MXC operation failure", failure);
    }
}
