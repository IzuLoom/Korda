package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Objects;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;

/** One bounded byte queue. Only the IO owner releases its native endpoint. */
final class StreamEndpoint {
    final boolean input;
    /** Bound individual allocations when a large ring doubles under heap pressure. */
    private static final int PAGE_BYTES = 1024 * 1024;
    private static final byte[][] EMPTY = new byte[0][];
    private byte[][] queue = EMPTY;
    private int allocated;
    private final int capacity;
    private final long closeNanos;
    private final PipeWakeup pipeWait;
    private int head;
    private int size;
    private long accepted;
    private long delivered;
    private boolean closing;
    private boolean released;
    private boolean eof;
    private boolean forced;
    private IOException failure;
    private IOException closeFailure;
    private final InputStream reader = new Reader();
    private final OutputStream writer = new Writer();

    /** Creates a bounded stream endpoint with a close wait budget in nanoseconds. */
    StreamEndpoint(boolean input, int capacity, Duration closeTimeout) {
        this(input, capacity, closeTimeout, null);
    }
    /** Shares the owner's optional wakeup across stdin, stdout and stderr. */
    StreamEndpoint(boolean input, int capacity, Duration closeTimeout, PipeWakeup pipeWait) {
        this.input = input;
        this.capacity = capacity;
        closeNanos = closeTimeout.toNanos();
        this.pipeWait = pipeWait;
    }
    /** Returns the borrowed input stream used to consume this output endpoint. */
    InputStream reader() { return reader; }
    /** Returns the borrowed output stream used to write this input endpoint. */
    OutputStream writer() { return writer; }
    /** Returns the number of bytes currently in the endpoint queue. */
    synchronized int size() { return size; }
    /** Returns the unused capacity of the endpoint queue. */
    synchronized int remaining() { return capacity - size; }
    /** The IO owner is the sole producer on an output endpoint. */
    synchronized int writableForRead(int maximum) {
        if (closing || released || size == capacity) return 0;
        if (size == allocated) grow(size + 1);
        return Math.min(maximum, allocated - size);
    }
    /** Reports whether the native owner has released the endpoint. */
    synchronized boolean released() { return released; }
    /** Reports whether closure of the endpoint has been requested. */
    synchronized boolean closing() { return closing; }
    /** Reports whether the owner can close now, including after graceful stdin delivery. */
    synchronized boolean shouldClose() { return closing && (!input || forced || size == 0); }
    /** Returns the first retained endpoint failure, or null if none was observed. */
    synchronized IOException failure() { return failure; }

    /** Appends as much of the requested slice as fits in the open queue. */
    synchronized int enqueue(byte[] source, int offset, int length) {
        // A direct reader may close while the owner is in a native read.
        if (closing || released) return 0;
        int count = Math.min(length, capacity - size);
        if (count == 0) return 0;
        grow(size + count);
        int tail = (head + size) % allocated;
        for (int copied = 0; copied < count;) {
            byte[] page = queue[tail / PAGE_BYTES];
            int start = tail % PAGE_BYTES;
            int chunk = Math.min(count - copied, page.length - start);
            System.arraycopy(source, offset + copied, page, start, chunk);
            copied += chunk;
            tail = tail + chunk == allocated ? 0 : tail + chunk;
        }
        size += count;
        ResourceCounters.queuedBytes(count);
        if (input) {
            accepted += count;
            if (size == count && pipeWait != null) pipeWait.signal();
        }
        notifyAll();
        return count;
    }
    /**
     * Reserves a complete replacement before a native read. Native Image can admit one large
     * array beyond the heap limit and fail on the next allocation inside an FFM downcall.
     * Build the replacement in bounded pages while retaining the original ring, so a failed
     * reservation leaves both its readable prefix and its accounting intact.
     */
    private void grow(int minimum) {
        if (minimum <= allocated) return;
        int length = Math.min(capacity, Math.max(minimum, Math.max(4096, allocated * 2)));
        byte[][] next = new byte[(length + PAGE_BYTES - 1) / PAGE_BYTES][];
        int previous = allocated;
        int reserved = 0;
        try {
            for (int i = 0; i < next.length; i++) {
                int offset = i * PAGE_BYTES;
                next[i] = new byte[Math.min(PAGE_BYTES, length - offset)];
                ResourceCounters.endpointBufferBytes(next[i].length);
                reserved += next[i].length;
                if (offset < size) copyOut(offset, next[i], 0, Math.min(size - offset, next[i].length));
            }
            queue = next;
            allocated = length;
            head = 0;
        } catch (OutOfMemoryError failure) {
            // Keep the allocation exception edge through the rollback in Native Image.
            throw failure;
        } finally {
            ResourceCounters.endpointBufferBytes(queue == next ? -previous : -reserved);
        }
    }
    /** Copies a logical slice across page boundaries and the end of the ring without consuming it. */
    private void copyOut(int from, byte[] target, int offset, int count) {
        if (count == 0) return;
        int position = (head + from) % allocated;
        for (int copied = 0; copied < count;) {
            byte[] page = queue[position / PAGE_BYTES];
            int start = position % PAGE_BYTES;
            int chunk = Math.min(count - copied, page.length - start);
            System.arraycopy(page, start, target, offset + copied, chunk);
            copied += chunk;
            position = position + chunk == allocated ? 0 : position + chunk;
        }
    }
    /** Copies queued bytes to the start of the target buffer without consuming them. */
    synchronized int peek(byte[] target, int maximum) {
        int count = Math.min(size, maximum);
        copyOut(0, target, 0, count);
        return count;
    }
    /** Removes completed queue bytes and updates delivery and resource accounting. */
    synchronized void remove(int count) {
        if (count < 0 || count > size) throw new IllegalStateException("Queue progress exceeds queued bytes");
        if (count == 0) return;
        head = (head + count) % allocated;
        if (!input && size == capacity && pipeWait != null) pipeWait.signal();
        size -= count;
        ResourceCounters.queuedBytes(-count);
        if (input) delivered += count;
        releaseBufferIfDone();
        notifyAll();
    }
    /**
     * Accounts for successful native input delivery even if a forced close has already discarded the
     * queue.
     */
    synchronized void completeWrite(int count) {
        if (forced) {
            // A forced close discarded and uncharged the queue while this owner's
            // copy was in flight. Account only for the bytes the kernel accepted.
            delivered += count;
            notifyAll();
        } else {
            remove(count);
        }
    }
    /** Drops all queued bytes and wakes callers waiting for progress. */
    synchronized void discard() {
        ResourceCounters.queuedBytes(-size);
        head = 0; size = 0;
        releaseBufferIfDone();
        notifyAll();
    }
    /**
     * Records closure, discarding buffered output or forced input while permitting graceful input to
     * drain.
     */
    synchronized void requestClose(boolean force) {
        boolean changed = !closing || (force && !forced);
        closing = true;
        forced |= force;
        if (force || !input) discard();
        if (changed && pipeWait != null) pipeWait.signal();
        notifyAll();
    }
    /** Records natural output EOF and wakes blocked readers. */
    synchronized void naturalEof() { eof = true; notifyAll(); }
    /** Records the first failure and forces closure, discarding undeliverable input. */
    synchronized void failed(IOException error) {
        if (failure == null) failure = error;
        closing = true;
        forced = true;
        if (input) discard();
        notifyAll();
    }
    /** Records native release and clears physical buffer storage once no data remains. */
    synchronized void releasedByOwner() { released = true; releaseBufferIfDone(); notifyAll(); }
    /** Frees accounting for the backing buffer once its owner and all queued bytes are released. */
    private void releaseBufferIfDone() {
        if (released && size == 0 && allocated != 0) {
            ResourceCounters.endpointBufferBytes(-allocated);
            queue = EMPTY;
            allocated = 0;
            head = 0;
        }
    }

    /** Requests stream close and waits within the configured limit for native release. */
    private synchronized void closeStream() throws IOException {
        if (closeFailure != null) throw observed(closeFailure);
        if (released) { requestClose(true); if (input && failure != null) throw observed(failure); return; }
        requestClose(false);
        long start = System.nanoTime();
        while (!released) {
            long remaining = closeNanos - (System.nanoTime() - start);
            if (remaining <= 0) {
                requestClose(true);
                closeFailure = new IOException(input ? "Stdin close did not complete delivery within its budget"
                        : "Output endpoint release remains in progress");
                throw observed(closeFailure);
            }
            try { timedWait(remaining); }
            catch (InterruptedException interrupted) {
                requestClose(true);
                closeFailure = interrupted("Endpoint close interrupted", 0);
                throw observed(closeFailure);
            }
        }
        if (input && failure != null) { closeFailure = failure; throw observed(failure); }
    }

    /** Waits on this endpoint's monitor for the supplied nanosecond budget. */
    private void timedWait(long nanos) throws InterruptedException {
        long millis = nanos / 1_000_000;
        int remainder = (int) (nanos % 1_000_000);
        wait(millis, remainder);
    }
    /**
     * Restores thread interruption and describes how many bytes were transferred before the interruption.
     */
    private static InterruptedIOException interrupted(String message, int count) {
        Thread.currentThread().interrupt();
        InterruptedIOException error = new InterruptedIOException(message);
        error.bytesTransferred = count;
        return error;
    }
    /** Copies a retained failure while preserving interruption progress for an observing caller. */
    private static IOException observed(IOException failure) {
        // Separate observations must not share the thrown instance: write/close in
        // try-with-resources would otherwise trigger Throwable self-suppression.
        if (failure instanceof InterruptedIOException interrupted) {
            InterruptedIOException copy = new InterruptedIOException(interrupted.getMessage());
            copy.bytesTransferred = interrupted.bytesTransferred;
            copy.initCause(failure);
            return copy;
        }
        return new IOException(failure.getMessage(), failure);
    }

    /** Borrowed output reader that consumes the bounded endpoint queue. */
    private final class Reader extends InputStream {
        /** Returns the next unsigned byte or minus one at natural EOF. */
        @Override public synchronized int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }
        /** Reads queued output into a caller buffer, waiting for data, EOF or failure. */
        @Override public synchronized int read(byte[] target, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, target.length);
            if (length == 0) return 0;
            synchronized (StreamEndpoint.this) {
                while (size == 0) {
                    if (failure != null) throw observed(failure);
                    if (eof) return -1;
                    if (closing || released) throw new IOException("Output endpoint is closed");
                    try { StreamEndpoint.this.wait(); }
                    catch (InterruptedException interrupted) { throw interrupted("Output read interrupted", 0); }
                }
                int count = Math.min(length, size);
                copyOut(0, target, offset, count);
                remove(count);
                return count;
            }
        }
        /** Returns the number of queued bytes that can be read without waiting. */
        @Override public synchronized int available() { return size(); }
        /** Requests endpoint close and waits for native release within the budget. */
        @Override public void close() throws IOException { closeStream(); }
    }

    /** Borrowed input writer that queues bytes for asynchronous native delivery. */
    private final class Writer extends OutputStream {
        /** Queues the low eight bits of the supplied value for delivery to process stdin. */
        @Override public synchronized void write(int value) throws IOException { write(new byte[] {(byte) value}); }
        /** Queues the requested bytes and waits for space when the endpoint reaches capacity. */
        @Override public synchronized void write(byte[] source, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, source.length);
            int progress = 0;
            synchronized (StreamEndpoint.this) {
                while (progress < length) {
                    if (failure != null) throw observed(failure);
                    if (closing || released) throw new IOException("Stdin is closed");
                    if (size == capacity) {
                        try { StreamEndpoint.this.wait(); }
                        catch (InterruptedException interrupted) { throw interrupted("Stdin write interrupted", progress); }
                    } else progress += enqueue(source, offset + progress, length - progress);
                }
            }
        }
        /** Waits until the native process has received the bytes accepted before this call. */
        @Override public synchronized void flush() throws IOException {
            synchronized (StreamEndpoint.this) {
                long target = accepted;
                while (delivered < target) {
                    if (failure != null) throw observed(failure);
                    if (forced || released) throw new IOException("Stdin delivery is incomplete");
                    try { StreamEndpoint.this.wait(); }
                    catch (InterruptedException interrupted) { throw interrupted("Stdin flush interrupted", 0); }
                }
            }
        }
        /** Requests input closure, preserving graceful delivery within the close wait budget. */
        @Override public void close() throws IOException { closeStream(); }
    }
}
