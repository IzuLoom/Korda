package io.github.izuloom.korda.device.spring.internal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded single-in-flight serialized frame writer for Spring WebSocket sessions enforcing
 * DEV-C01 ordinary (240 frames / 960 KiB) and total (256 frames / 1 MiB) limits, reserved control
 * space (16 frames / 64 KiB), single-slot coalesced progress replacement, and a 5-second stalled
 * blocking-send close watchdog.
 */
public final class SerialWriter {

    /** Total maximum frames queued or in flight. */
    public static final int MAX_TOTAL_FRAMES = 256;

    /** Total maximum UTF-8 bytes queued or in flight (1 MiB). */
    public static final int MAX_TOTAL_BYTES = 1_048_576;

    /** Maximum ordinary frames queued or in flight (240). */
    public static final int MAX_ORDINARY_FRAMES = 240;

    /** Maximum ordinary UTF-8 bytes queued or in flight (960 KiB). */
    public static final int MAX_ORDINARY_BYTES = 983_040;

    /** Stalled blocking-send abort timeout in milliseconds (5 seconds). */
    public static final long SEND_TIMEOUT_MS = 5_000L;

    /**
     * Minimal transport bridge decoupling servlet {@code WebSocketSession} for deterministic tests.
     */
    public interface SessionSink {
        /**
         * Sends one complete UTF-8 text message synchronously on the writer worker.
         *
         * @param text complete compact UTF-8 JSON message
         * @throws Exception if the underlying WebSocket send fails
         */
        void sendText(String text) throws Exception;

        /**
         * Forcibly closes the underlying WebSocket session when a write stalls or fails.
         */
        void closeOnAbort();
    }

    private final Object lock = new Object();
    private final SessionSink sink;
    private final Executor workers;
    private final ScheduledExecutorService timers;
    private final Runnable onAbort;
    private final Deque<QueuedFrame> controlQueue = new ArrayDeque<>();
    private final Deque<QueuedFrame> ordinaryQueue = new ArrayDeque<>();
    private final Map<String, QueuedFrame> progressByKey = new HashMap<>();
    private final AtomicBoolean aborted = new AtomicBoolean();

    private int ordinaryFrames;
    private int ordinaryBytes;
    private int totalFrames;
    private int totalBytes;
    private boolean pumping;
    private boolean closed;
    private QueuedFrame activeFrame;
    private ScheduledFuture<?> activeTimeout;

    /**
     * Creates a bounded serialized writer sending outside WebSocket receive callbacks.
     *
     * @param sink session write bridge
     * @param workers borrowed worker executor executing sends off receive threads
     * @param timers borrowed scheduler driving the 5-second stalled-send watchdog
     * @param onAbort callback invoked once upon stalled send or fatal write error
     */
    public SerialWriter(
            SessionSink sink, Executor workers, ScheduledExecutorService timers, Runnable onAbort) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.onAbort = Objects.requireNonNull(onAbort, "onAbort");
    }

    /**
     * Attempts to enqueue an ordinary frame within the 240-frame / 960-KiB ordinary budget.
     *
     * @param utf8Bytes canonical compact UTF-8 JSON frame bytes
     * @return stage completing once sent, or {@code null} if closed or saturated
     */
    public CompletionStage<Void> enqueueOrdinary(byte[] utf8Bytes) {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        return enqueue(false, utf8Bytes);
    }

    /**
     * Attempts to enqueue a control frame within total capacity (including reserved 16 / 64 KiB).
     *
     * @param utf8Bytes canonical compact UTF-8 JSON frame bytes
     * @return stage completing once sent, or {@code null} if closed or saturated
     */
    public CompletionStage<Void> enqueueControl(byte[] utf8Bytes) {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        return enqueue(true, utf8Bytes);
    }

    /**
     * Offers a coalescible progress frame replacing any unsent sample for {@code progressKey}.
     *
     * @param progressKey unique call correlation key
     * @param utf8Bytes canonical compact UTF-8 JSON progress frame bytes
     * @return {@code true} if admitted or coalesced, {@code false} if closed or over budget
     */
    public boolean offerProgress(String progressKey, byte[] utf8Bytes) {
        Objects.requireNonNull(progressKey, "progressKey");
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        boolean startPump = false;
        synchronized (lock) {
            if (closed) {
                return false;
            }
            int size = utf8Bytes.length;
            QueuedFrame existing = progressByKey.get(progressKey);
            if (existing != null) {
                int delta = size - existing.bytes;
                if (ordinaryBytes + delta > MAX_ORDINARY_BYTES || totalBytes + delta > MAX_TOTAL_BYTES) {
                    return false;
                }
                existing.text = new String(utf8Bytes, StandardCharsets.UTF_8);
                existing.bytes = size;
                ordinaryBytes += delta;
                totalBytes += delta;
                return true;
            }
            if (ordinaryFrames + 1 > MAX_ORDINARY_FRAMES
                    || ordinaryBytes + size > MAX_ORDINARY_BYTES
                    || totalFrames + 1 > MAX_TOTAL_FRAMES
                    || totalBytes + size > MAX_TOTAL_BYTES) {
                return false;
            }
            QueuedFrame frame = new QueuedFrame(false, progressKey, new String(utf8Bytes, StandardCharsets.UTF_8), size);
            ordinaryQueue.addLast(frame);
            progressByKey.put(progressKey, frame);
            ordinaryFrames++;
            ordinaryBytes += size;
            totalFrames++;
            totalBytes += size;
            if (!pumping) {
                pumping = true;
                startPump = true;
            }
        }
        if (startPump) {
            workers.execute(this::pumpLoop);
        }
        return true;
    }

    /**
     * Closes the writer, cancelling any active watchdog and failing all pending frames.
     *
     * @param cause terminal failure cause
     */
    public void close(Throwable cause) {
        QueuedFrame[] pending;
        ScheduledFuture<?> watchdog;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            watchdog = activeTimeout;
            activeTimeout = null;
            int count = controlQueue.size() + ordinaryQueue.size() + (activeFrame != null ? 1 : 0);
            pending = new QueuedFrame[count];
            int i = 0;
            if (activeFrame != null) {
                pending[i++] = activeFrame;
                activeFrame = null;
            }
            while (!controlQueue.isEmpty()) {
                pending[i++] = controlQueue.pollFirst();
            }
            while (!ordinaryQueue.isEmpty()) {
                pending[i++] = ordinaryQueue.pollFirst();
            }
            progressByKey.clear();
            ordinaryFrames = 0;
            ordinaryBytes = 0;
            totalFrames = 0;
            totalBytes = 0;
            pumping = false;
        }
        if (watchdog != null) {
            watchdog.cancel(false);
        }
        Throwable failure = cause != null ? cause : new IllegalStateException("Session writer closed");
        for (QueuedFrame f : pending) {
            if (f != null) {
                f.done.completeExceptionally(failure);
            }
        }
    }

    /** Returns total queued and in-flight frame count. */
    public int totalFrames() {
        synchronized (lock) {
            return totalFrames;
        }
    }

    /** Returns ordinary queued and in-flight frame count. */
    public int ordinaryFrames() {
        synchronized (lock) {
            return ordinaryFrames;
        }
    }

    /** Enqueues a frame and launches the single pump task when idle. */
    private CompletionStage<Void> enqueue(boolean control, byte[] utf8Bytes) {
        int size = utf8Bytes.length;
        QueuedFrame frame;
        boolean startPump = false;
        synchronized (lock) {
            if (closed) {
                return null;
            }
            if (control) {
                if (totalFrames + 1 > MAX_TOTAL_FRAMES || totalBytes + size > MAX_TOTAL_BYTES) {
                    return null;
                }
                frame = new QueuedFrame(true, null, new String(utf8Bytes, StandardCharsets.UTF_8), size);
                controlQueue.addLast(frame);
                totalFrames++;
                totalBytes += size;
            } else {
                if (ordinaryFrames + 1 > MAX_ORDINARY_FRAMES
                        || ordinaryBytes + size > MAX_ORDINARY_BYTES
                        || totalFrames + 1 > MAX_TOTAL_FRAMES
                        || totalBytes + size > MAX_TOTAL_BYTES) {
                    return null;
                }
                frame = new QueuedFrame(false, null, new String(utf8Bytes, StandardCharsets.UTF_8), size);
                ordinaryQueue.addLast(frame);
                ordinaryFrames++;
                ordinaryBytes += size;
                totalFrames++;
                totalBytes += size;
            }
            if (!pumping) {
                pumping = true;
                startPump = true;
            }
        }
        if (startPump) {
            workers.execute(this::pumpLoop);
        }
        return frame.done;
    }

    /** Drains queued frames sequentially (control first, then ordinary) with 5-second watchdogs. */
    private void pumpLoop() {
        while (true) {
            QueuedFrame next;
            synchronized (lock) {
                if (closed) {
                    pumping = false;
                    return;
                }
                next = controlQueue.pollFirst();
                if (next == null) {
                    next = ordinaryQueue.pollFirst();
                    if (next != null && next.progressKey != null) {
                        progressByKey.remove(next.progressKey, next);
                    }
                }
                if (next == null) {
                    pumping = false;
                    return;
                }
                activeFrame = next;
                QueuedFrame watched = next;
                activeTimeout = timers.schedule(
                        () -> abortStalled(watched), SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            Throwable sendErr = null;
            try {
                sink.sendText(next.text);
            } catch (Throwable ex) {
                sendErr = ex;
            }
            ScheduledFuture<?> watchdog;
            synchronized (lock) {
                watchdog = activeTimeout;
                activeTimeout = null;
                if (activeFrame == next) {
                    activeFrame = null;
                    totalFrames = Math.max(0, totalFrames - 1);
                    totalBytes = Math.max(0, totalBytes - next.bytes);
                    if (!next.control) {
                        ordinaryFrames = Math.max(0, ordinaryFrames - 1);
                        ordinaryBytes = Math.max(0, ordinaryBytes - next.bytes);
                    }
                }
            }
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            if (sendErr != null) {
                next.done.completeExceptionally(sendErr);
                triggerAbort(sendErr);
                return;
            }
            next.done.complete(null);
        }
    }

    /** Aborts the session if a blocking servlet send stalls beyond 5 seconds. */
    private void abortStalled(QueuedFrame watched) {
        boolean stalled;
        synchronized (lock) {
            stalled = !closed && activeFrame == watched;
        }
        if (stalled) {
            triggerAbort(new IllegalStateException("WebSocket send stalled beyond 5000 ms"));
        }
    }

    /** Closes writer, forcibly closes session, and invokes abort callback once. */
    private void triggerAbort(Throwable cause) {
        if (aborted.compareAndSet(false, true)) {
            close(cause);
            try {
                sink.closeOnAbort();
            } finally {
                onAbort.run();
            }
        }
    }

    /** Internal queued frame entry. */
    private static final class QueuedFrame {
        final boolean control;
        final String progressKey;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        String text;
        int bytes;

        /** Creates a queued frame entry. */
        QueuedFrame(boolean control, String progressKey, String text, int bytes) {
            this.control = control;
            this.progressKey = progressKey;
            this.text = text;
            this.bytes = bytes;
        }
    }
}
