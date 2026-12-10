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
    final int fd;
    final boolean input;
    private static final byte[] EMPTY = new byte[0];
    private byte[] queue = EMPTY;
    private final int capacity;
    private final long closeNanos;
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

    StreamEndpoint(int fd, boolean input, int capacity, Duration closeTimeout) {
        this.fd = fd;
        this.input = input;
        this.capacity = capacity;
        closeNanos = closeTimeout.toNanos();
    }
    InputStream reader() { return reader; }
    OutputStream writer() { return writer; }
    synchronized int size() { return size; }
    synchronized int remaining() { return capacity - size; }
    /** The IO owner is the sole producer on an output endpoint. */
    synchronized int writableForRead(int maximum) {
        if (closing || released || size == capacity) return 0;
        if (size == queue.length) grow(size + 1);
        return Math.min(maximum, queue.length - size);
    }
    synchronized boolean released() { return released; }
    synchronized boolean closing() { return closing; }
    synchronized boolean shouldClose() { return closing && (!input || forced || size == 0); }
    synchronized IOException failure() { return failure; }

    synchronized int enqueue(byte[] source, int offset, int length) {
        // A direct reader may close while the owner is in a native read.
        if (closing || released) return 0;
        int count = Math.min(length, capacity - size);
        if (count == 0) return 0;
        grow(size + count);
        int tail = (head + size) % queue.length;
        int first = Math.min(count, queue.length - tail);
        System.arraycopy(source, offset, queue, tail, first);
        System.arraycopy(source, offset + first, queue, 0, count - first);
        size += count;
        ResourceCounters.queuedBytes(count);
        if (input) accepted += count;
        notifyAll();
        return count;
    }
    private void grow(int minimum) {
        if (minimum <= queue.length) return;
        int length = Math.min(capacity, Math.max(minimum, Math.max(4096, queue.length * 2)));
        byte[] next = new byte[length];
        int previousLength = queue.length;
        ResourceCounters.endpointBufferBytes(length);
        boolean replaced = false;
        try {
            int first = Math.min(size, previousLength - head);
            System.arraycopy(queue, head, next, 0, first);
            System.arraycopy(queue, 0, next, first, size - first);
            queue = next;
            head = 0;
            replaced = true;
        } finally {
            ResourceCounters.endpointBufferBytes(replaced ? -previousLength : -length);
        }
    }
    synchronized int peek(byte[] target, int maximum) {
        int count = Math.min(size, maximum);
        int first = Math.min(count, queue.length - head);
        System.arraycopy(queue, head, target, 0, first);
        System.arraycopy(queue, 0, target, first, count - first);
        return count;
    }
    synchronized void remove(int count) {
        if (count < 0 || count > size) throw new IllegalStateException("Queue progress exceeds queued bytes");
        if (count == 0) return;
        head = (head + count) % queue.length;
        size -= count;
        ResourceCounters.queuedBytes(-count);
        if (input) delivered += count;
        releaseBufferIfDone();
        notifyAll();
    }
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
    synchronized void discard() {
        ResourceCounters.queuedBytes(-size);
        head = 0; size = 0;
        releaseBufferIfDone();
        notifyAll();
    }
    synchronized void requestClose(boolean force) {
        closing = true;
        forced |= force;
        if (force || !input) discard();
        notifyAll();
    }
    synchronized void naturalEof() { eof = true; notifyAll(); }
    synchronized void failed(IOException error) {
        if (failure == null) failure = error;
        closing = true;
        forced = true;
        if (input) discard();
        notifyAll();
    }
    synchronized void releasedByOwner() { released = true; releaseBufferIfDone(); notifyAll(); }
    private void releaseBufferIfDone() {
        if (released && size == 0 && queue.length != 0) {
            ResourceCounters.endpointBufferBytes(-queue.length);
            queue = EMPTY;
            head = 0;
        }
    }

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

    private void timedWait(long nanos) throws InterruptedException {
        long millis = nanos / 1_000_000;
        int remainder = (int) (nanos % 1_000_000);
        wait(millis, remainder);
    }
    private static InterruptedIOException interrupted(String message, int count) {
        Thread.currentThread().interrupt();
        InterruptedIOException error = new InterruptedIOException(message);
        error.bytesTransferred = count;
        return error;
    }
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

    private final class Reader extends InputStream {
        @Override public synchronized int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }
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
                int first = Math.min(count, queue.length - head);
                System.arraycopy(queue, head, target, offset, first);
                System.arraycopy(queue, 0, target, offset + first, count - first);
                remove(count);
                return count;
            }
        }
        @Override public synchronized int available() { return size(); }
        @Override public void close() throws IOException { closeStream(); }
    }

    private final class Writer extends OutputStream {
        @Override public synchronized void write(int value) throws IOException { write(new byte[] {(byte) value}); }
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
        @Override public void close() throws IOException { closeStream(); }
    }
}
