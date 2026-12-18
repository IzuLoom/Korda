package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.Cancellation;
import io.github.izuloom.korda.mcp.ToolCall;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Receiver-side cooperative cancellation watcher polling {@link Cancellation#requested()} every
 * 100 ms, issuing at most one {@link ToolCall#cancel()} on the active worker executor, and
 * guaranteeing timer disposal on every terminal path or bridge drain.
 */
public final class CancelObserver {

    /** Polling period in milliseconds per MCP-02. */
    public static final long POLL_INTERVAL_MS = 100L;

    private final Cancellation source;
    private final ToolCall target;
    private final Executor worker;
    private final AtomicBoolean cancelledTarget = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile ScheduledFuture<?> task;

    /**
     * Creates a cancellation watcher binding {@code source} to {@code target}.
     *
     * @param source DEV-C01 cooperative cancellation signal
     * @param target active local MCP tool call
     * @param worker borrowed worker executor for invoking {@link ToolCall#cancel()} off timer threads
     */
    public CancelObserver(Cancellation source, ToolCall target, Executor worker) {
        this.source = Objects.requireNonNull(source, "source");
        this.target = Objects.requireNonNull(target, "target");
        this.worker = Objects.requireNonNull(worker, "worker");
    }

    /**
     * Starts polling {@code source.requested()} every 100 ms until triggered or stopped.
     *
     * @param timer borrowed scheduler
     */
    public void start(ScheduledExecutorService timer) {
        Objects.requireNonNull(timer, "timer");
        if (stopped.get()) {
            return;
        }
        ScheduledFuture<?> scheduled = timer.scheduleAtFixedRate(
                this::pollOnce, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        this.task = scheduled;
        if (stopped.get()) {
            scheduled.cancel(false);
        }
    }

    /**
     * Triggers one cooperative cancellation on the target call if not already triggered (used on
     * poll observation or bridge drain).
     */
    public void triggerCancelOnce() {
        if (cancelledTarget.compareAndSet(false, true)) {
            stop();
            worker.execute(() -> {
                try {
                    target.cancel();
                } catch (Throwable ignored) {
                    // Isolate handler cancel exceptions from bridge cleanup.
                }
            });
        }
    }

    /**
     * Stops polling immediately and cancels the scheduled timer task. Idempotent across calls.
     */
    public void stop() {
        if (stopped.compareAndSet(false, true)) {
            ScheduledFuture<?> f = task;
            task = null;
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    /** Checks the DEV-C01 cancellation flag once on the scheduler tick. */
    private void pollOnce() {
        if (stopped.get()) {
            return;
        }
        boolean requested;
        try {
            requested = source.requested();
        } catch (Throwable ex) {
            return;
        }
        if (requested) {
            triggerCancelOnce();
        }
    }
}
