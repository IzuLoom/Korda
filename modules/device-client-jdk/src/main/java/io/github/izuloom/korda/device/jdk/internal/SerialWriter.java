package io.github.izuloom.korda.device.jdk.internal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-in-flight bounded WebSocket frame writer enforcing DEV-C01 ordinary and reserved control
 * frame/byte quotas, per-call coalesced progress replacement, and a 5-second stalled-write abort.
 *
 * <p>Total capacity is 256 frames and 1,048,576 bytes (1 MiB), including the single in-flight
 * frame. Ordinary traffic may consume at most 240 frames and 983,040 bytes (960 KiB), preserving
 * 16 frames and 65,536 bytes (64 KiB) exclusively for control frames (cancels, acknowledgments,
 * heartbeats, acceptances and terminal responses).
 */
public final class SerialWriter {

    /** Total maximum queued + in-flight frames across ordinary and control traffic. */
    public static final int MAX_TOTAL_FRAMES = 256;

    /** Total maximum queued + in-flight UTF-8 bytes across ordinary and control traffic. */
    public static final int MAX_TOTAL_BYTES = 1_048_576;

    /** Reserved frame slots for control traffic. */
    public static final int RESERVED_CONTROL_FRAMES = 16;

    /** Reserved UTF-8 byte budget for control traffic (64 KiB). */
    public static final int RESERVED_CONTROL_BYTES = 65_536;

    /** Maximum frames available to ordinary traffic (240). */
    public static final int MAX_ORDINARY_FRAMES = MAX_TOTAL_FRAMES - RESERVED_CONTROL_FRAMES;

    /** Maximum UTF-8 bytes available to ordinary traffic (960 KiB). */
    public static final int MAX_ORDINARY_BYTES = MAX_TOTAL_BYTES - RESERVED_CONTROL_BYTES;

    /** Stalled-send abort threshold in milliseconds (5 seconds). */
    public static final long SEND_TIMEOUT_MS = 5_000L;

    /**
     * Frame traffic priority class.
     */
    public enum Priority {
        /** Control messages: Cancel, CancelAck, Ack, Heartbeat, Accepted, Result, Error, Resume. */
        CONTROL,
        /** Ordinary messages: Invoke, Receipt, TransferOffer, Register. */
        ORDINARY,
        /** Coalescible Progress messages using a single replaceable slot per call key. */
        PROGRESS
    }

    /**
     * Minimal transport abstraction decoupling {@link SerialWriter} from JDK {@code WebSocket}
     * for deterministic stall and backpressure tests.
     */
    public interface Transport {
        /**
         * Initiates sending one complete UTF-8 text message.
         *
         * @param text complete JSON text frame
         * @return stage completing when the transport accepts the next write
         */
        CompletionStage<?> sendText(String text);

        /**
         * Immediately aborts the underlying socket upon stalled write or control overflow.
         */
        void abort();
    }

    private final Object lock = new Object();
    private final Transport transport;
    private final ScheduledExecutorService timers;
    private final Runnable onAbort;
    private final Deque<QueuedFrame> controlQueue = new ArrayDeque<>();
    private final Deque<QueuedFrame> ordinaryQueue = new ArrayDeque<>();
    private final Map<String, QueuedFrame> progressByKey = new HashMap<>();

    private int ordinaryFrames;
    private int ordinaryBytes;
    private int totalFrames;
    private int totalBytes;
    private boolean inFlight;
    private QueuedFrame activeFrame;
    private ScheduledFuture<?> activeTimeout;
    private boolean closed;
    private final AtomicBoolean aborted = new AtomicBoolean();

    /**
     * Creates a bounded serialized writer over {@code transport}.
     *
     * @param transport underlying single-send transport
     * @param timers borrowed scheduler used only for the 5-second pending-send watchdog
     * @param onAbort callback invoked at most once when a write stalls or fails fatally
     */
    public SerialWriter(Transport transport, ScheduledExecutorService timers, Runnable onAbort) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.onAbort = Objects.requireNonNull(onAbort, "onAbort");
    }

    /**
     * Attempts to enqueue an ordinary frame within the 240-frame / 960-KiB ordinary budget.
     *
     * @param utf8Bytes complete canonical UTF-8 JSON frame bytes
     * @return {@code true} if admitted into the writer queue, {@code false} if closed or full
     */
    public boolean tryEnqueueOrdinary(byte[] utf8Bytes) {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        return enqueue(Priority.ORDINARY, null, utf8Bytes) != null;
    }

    /**
     * Attempts to enqueue an ordinary frame and returns a stage completing once written.
     *
     * @param utf8Bytes complete canonical UTF-8 JSON frame bytes
     * @return stage completing when the frame finishes writing, or {@code null} if rejected
     */
    public CompletionStage<Void> enqueueOrdinary(byte[] utf8Bytes) {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        return enqueue(Priority.ORDINARY, null, utf8Bytes);
    }

    /**
     * Attempts to enqueue a control frame using total capacity including reserved control space.
     *
     * @param utf8Bytes complete canonical UTF-8 JSON frame bytes
     * @return stage completing when the frame finishes writing, or {@code null} if closed or full
     */
    public CompletionStage<Void> enqueueControl(byte[] utf8Bytes) {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        return enqueue(Priority.CONTROL, null, utf8Bytes);
    }

    /**
     * Offers a coalescible progress frame for {@code progressKey}. If an unsent progress frame for
     * the same key is already queued, its payload is replaced in place under global byte limits.
     *
     * @param progressKey unique call correlation key
     * @param utf8Bytes complete canonical UTF-8 JSON progress frame bytes
     * @return {@code true} if accepted or coalesced, {@code false} if closed or over budget
     */
    public boolean offerProgress(String progressKey, byte[] utf8Bytes) {
        Objects.requireNonNull(progressKey, "progressKey");
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        QueuedFrame toStart = null;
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
            QueuedFrame frame = new QueuedFrame(
                    Priority.PROGRESS, progressKey, new String(utf8Bytes, StandardCharsets.UTF_8), size);
            ordinaryQueue.addLast(frame);
            progressByKey.put(progressKey, frame);
            ordinaryFrames++;
            ordinaryBytes += size;
            totalFrames++;
            totalBytes += size;
            if (!inFlight) {
                toStart = pollNextLocked();
            }
        }
        if (toStart != null) {
            dispatchSend(toStart);
        }
        return true;
    }

    /**
     * Closes the writer, cancelling any pending watchdog and failing all unsent frames.
     *
     * @param cause terminal failure reason
     */
    public void close(Throwable cause) {
        QueuedFrame[] pending;
        ScheduledFuture<?> timeoutToCancel;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            timeoutToCancel = activeTimeout;
            activeTimeout = null;
            int count = controlQueue.size() + ordinaryQueue.size() + (activeFrame != null ? 1 : 0);
            pending = new QueuedFrame[count];
            int idx = 0;
            if (activeFrame != null) {
                pending[idx++] = activeFrame;
                activeFrame = null;
                inFlight = false;
            }
            while (!controlQueue.isEmpty()) {
                pending[idx++] = controlQueue.pollFirst();
            }
            while (!ordinaryQueue.isEmpty()) {
                pending[idx++] = ordinaryQueue.pollFirst();
            }
            progressByKey.clear();
            ordinaryFrames = 0;
            ordinaryBytes = 0;
            totalFrames = 0;
            totalBytes = 0;
        }
        if (timeoutToCancel != null) {
            timeoutToCancel.cancel(false);
        }
        Throwable failure = cause != null ? cause : new IllegalStateException("Writer closed");
        for (QueuedFrame frame : pending) {
            if (frame != null) {
                frame.done.completeExceptionally(failure);
            }
        }
    }

    /**
     * Returns the current number of frames queued or in flight.
     *
     * @return total frame count
     */
    public int totalFrames() {
        synchronized (lock) {
            return totalFrames;
        }
    }

    /**
     * Returns the current number of UTF-8 bytes queued or in flight.
     *
     * @return total queued/in-flight byte count
     */
    public int totalBytes() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    /**
     * Returns the current number of ordinary frames queued or in flight.
     *
     * @return ordinary frame count
     */
    public int ordinaryFrames() {
        synchronized (lock) {
            return ordinaryFrames;
        }
    }

    /**
     * Returns the current number of ordinary UTF-8 bytes queued or in flight.
     *
     * @return ordinary byte count
     */
    public int ordinaryBytes() {
        synchronized (lock) {
            return ordinaryBytes;
        }
    }

    /**
     * Returns whether a single write is currently in flight.
     *
     * @return {@code true} if a send is active
     */
    public boolean isInFlight() {
        synchronized (lock) {
            return inFlight;
        }
    }

    /** Enqueues a control or ordinary frame under capacity bounds and starts pumping if idle. */
    private CompletionStage<Void> enqueue(Priority priority, String progressKey, byte[] utf8Bytes) {
        int size = utf8Bytes.length;
        QueuedFrame frame;
        QueuedFrame toStart = null;
        synchronized (lock) {
            if (closed) {
                return null;
            }
            if (priority == Priority.CONTROL) {
                if (totalFrames + 1 > MAX_TOTAL_FRAMES || totalBytes + size > MAX_TOTAL_BYTES) {
                    return null;
                }
                frame = new QueuedFrame(priority, progressKey, new String(utf8Bytes, StandardCharsets.UTF_8), size);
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
                frame = new QueuedFrame(priority, progressKey, new String(utf8Bytes, StandardCharsets.UTF_8), size);
                ordinaryQueue.addLast(frame);
                ordinaryFrames++;
                ordinaryBytes += size;
                totalFrames++;
                totalBytes += size;
            }
            if (!inFlight) {
                toStart = pollNextLocked();
            }
        }
        if (toStart != null) {
            dispatchSend(toStart);
        }
        return frame.done;
    }

    /** Selects the next queued frame (control first, then ordinary) while holding {@code lock}. */
    private QueuedFrame pollNextLocked() {
        QueuedFrame next = controlQueue.pollFirst();
        if (next == null) {
            next = ordinaryQueue.pollFirst();
            if (next != null && next.progressKey != null) {
                progressByKey.remove(next.progressKey, next);
            }
        }
        if (next != null) {
            inFlight = true;
            activeFrame = next;
        }
        return next;
    }

    /** Sends one frame over the transport with a 5-second watchdog timer. */
    private void dispatchSend(QueuedFrame frame) {
        ScheduledFuture<?> watchdog = timers.schedule(
                () -> onSendStalled(frame), SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        synchronized (lock) {
            if (closed || activeFrame != frame) {
                watchdog.cancel(false);
                return;
            }
            activeTimeout = watchdog;
        }
        CompletionStage<?> stage;
        try {
            stage = transport.sendText(frame.text);
        } catch (Throwable ex) {
            onSendCompleted(frame, ex);
            return;
        }
        if (stage == null) {
            onSendCompleted(frame, new IllegalStateException("Transport returned null send stage"));
            return;
        }
        stage.whenComplete((ignored, err) -> onSendCompleted(frame, err));
    }

    /** Handles send completion, releasing accounting and advancing to the next queued frame. */
    private void onSendCompleted(QueuedFrame frame, Throwable error) {
        QueuedFrame next = null;
        ScheduledFuture<?> watchdog;
        boolean triggerAbort = false;
        synchronized (lock) {
            if (activeFrame != frame) {
                return;
            }
            watchdog = activeTimeout;
            activeTimeout = null;
            activeFrame = null;
            inFlight = false;
            totalFrames = Math.max(0, totalFrames - 1);
            totalBytes = Math.max(0, totalBytes - frame.bytes);
            if (frame.priority != Priority.CONTROL) {
                ordinaryFrames = Math.max(0, ordinaryFrames - 1);
                ordinaryBytes = Math.max(0, ordinaryBytes - frame.bytes);
            }
            if (error != null) {
                triggerAbort = true;
            } else if (!closed) {
                next = pollNextLocked();
            }
        }
        if (watchdog != null) {
            watchdog.cancel(false);
        }
        if (error != null) {
            frame.done.completeExceptionally(error);
            if (triggerAbort) {
                abortTransport(error);
            }
        } else {
            frame.done.complete(null);
            if (next != null) {
                dispatchSend(next);
            }
        }
    }

    /** Aborts the transport if the active frame remains unacknowledged after 5 seconds. */
    private void onSendStalled(QueuedFrame frame) {
        boolean stalled;
        synchronized (lock) {
            stalled = !closed && activeFrame == frame;
        }
        if (stalled) {
            abortTransport(new IllegalStateException("WebSocket send stalled beyond 5000 ms"));
        }
    }

    /** Closes writer, aborts socket, and invokes abort callback once. */
    private void abortTransport(Throwable cause) {
        if (aborted.compareAndSet(false, true)) {
            close(cause);
            try {
                transport.abort();
            } finally {
                onAbort.run();
            }
        }
    }

    /** Internal queued frame record. */
    private static final class QueuedFrame {
        final Priority priority;
        final String progressKey;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        String text;
        int bytes;

        /** Creates a queued frame entry. */
        QueuedFrame(Priority priority, String progressKey, String text, int bytes) {
            this.priority = priority;
            this.progressKey = progressKey;
            this.text = text;
            this.bytes = bytes;
        }
    }
}
