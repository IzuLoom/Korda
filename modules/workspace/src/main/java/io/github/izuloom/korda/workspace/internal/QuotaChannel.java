package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pin-managed {@link SeekableByteChannel} wrappers enforcing serialized slot locking, live policy
 * and quiescence rechecks before every I/O operation, read-only vs write-only restrictions, and
 * cumulative logical high-water byte quota reservations.
 */
public final class QuotaChannel implements SeekableByteChannel {
    private final SeekableByteChannel delegate;
    private final ReentrantLock ioLock;
    private final AccessGuard accessGuard;
    private final QuotaLedger quotaLedger;
    private final FileRef file;
    private final Access access;
    private final boolean writable;
    private final String traceId;
    private final Runnable onClose;

    private boolean closed;
    private long fileHighWater;

    /**
     * Creates a managed read-only or write-only channel attached to a live {@link PinnedRoot}.
     *
     * @param delegate underlying OS channel positioned at offset zero
     * @param ioLock slot reentrant I/O lock serializing pin and channel operations
     * @param accessGuard callback rechecking pin validity, policy, grant, and host quiescence
     * @param quotaLedger slot-level cumulative byte quota ledger (required when {@code writable} is true)
     * @param file logical file reference
     * @param access effective access right ({@code READ}, {@code EXPORT}, or {@code WRITE})
     * @param writable {@code true} for write-only create channels, {@code false} for read-only channels
     * @param traceId correlation trace ID for typed {@link WorkspaceException} failures
     * @param onClose callback removing this channel from its owning pin
     */
    public QuotaChannel(
            SeekableByteChannel delegate,
            ReentrantLock ioLock,
            AccessGuard accessGuard,
            QuotaLedger quotaLedger,
            FileRef file,
            Access access,
            boolean writable,
            String traceId,
            Runnable onClose) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.ioLock = Objects.requireNonNull(ioLock, "ioLock");
        this.accessGuard = Objects.requireNonNull(accessGuard, "accessGuard");
        this.quotaLedger = quotaLedger;
        this.file = Objects.requireNonNull(file, "file");
        this.access = Objects.requireNonNull(access, "access");
        this.writable = writable;
        this.traceId = SegmentRules.requireId(traceId, "traceId");
        this.onClose = Objects.requireNonNull(onClose, "onClose");
    }

    /**
     * Reads bytes from a read-only channel after revalidating pin liveness, policy, and quiescence.
     *
     * @param dst destination byte buffer
     * @return number of bytes read, possibly zero, or {@code -1} at EOF
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public int read(ByteBuffer dst) throws IOException {
        Objects.requireNonNull(dst, "dst");
        if (writable) {
            throw new NonReadableChannelException();
        }
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            return delegate.read(dst);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Reserves high-water logical bytes before writing to a write-only channel; zero-length writes
     * succeed as no-ops after authorization without charging bytes.
     *
     * @param src source byte buffer
     * @return number of bytes written
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public int write(ByteBuffer src) throws IOException {
        Objects.requireNonNull(src, "src");
        if (!writable) {
            throw new NonWritableChannelException();
        }
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            int remaining = src.remaining();
            if (remaining == 0) {
                return 0;
            }
            long pos = delegate.position();
            long end;
            try {
                end = Math.addExact(pos, (long) remaining);
            } catch (ArithmeticException ex) {
                throw WorkspaceException.of("LIMIT_EXCEEDED", traceId);
            }
            long delta = end > fileHighWater ? (end - fileHighWater) : 0L;
            if (delta > 0L) {
                quotaLedger.reserve(delta, traceId);
                fileHighWater = end;
            }
            return delegate.write(src);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Returns this channel's current byte position after revalidating pin liveness and authority.
     *
     * @return current channel position
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public long position() throws IOException {
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            return delegate.position();
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Updates this channel's byte position without reserving quota bytes.
     *
     * @param newPosition nonnegative target position
     * @return this channel
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public SeekableByteChannel position(long newPosition) throws IOException {
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            delegate.position(newPosition);
            return this;
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Returns the current entity size after revalidating pin liveness and authority.
     *
     * @return current file size in bytes
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public long size() throws IOException {
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            return delegate.size();
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Truncates a write-only channel without refunding previously reserved high-water quota bytes.
     *
     * @param size new nonnegative target size
     * @return this channel
     * @throws IOException if the channel is closed or an underlying I/O error occurs
     */
    @Override
    public SeekableByteChannel truncate(long size) throws IOException {
        if (!writable) {
            throw new NonWritableChannelException();
        }
        ioLock.lock();
        try {
            ensureOpenAndAuthorized();
            delegate.truncate(size);
            return this;
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Reports whether this channel remains open.
     *
     * @return {@code true} while open
     */
    @Override
    public boolean isOpen() {
        ioLock.lock();
        try {
            return !closed && delegate.isOpen();
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Idempotently closes the underlying channel and detaches it from its owning pin.
     *
     * @throws IOException if closing the underlying channel fails
     */
    @Override
    public void close() throws IOException {
        ioLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            try {
                delegate.close();
            } finally {
                onClose.run();
            }
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Force-closes this channel from pin invalidation or pin close without calling back into the
     * pin removal list.
     */
    void forceCloseFromPin() {
        ioLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            JobTree.closeQuietly(delegate);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Checks that this channel is open and revalidates policy, grant, expiry, and host quiescence
     * before allowing any I/O operation.
     *
     * @throws ClosedChannelException if this channel has already been closed
     */
    private void ensureOpenAndAuthorized() throws ClosedChannelException {
        if (closed || !delegate.isOpen()) {
            throw new ClosedChannelException();
        }
        accessGuard.verify(file, access);
    }

    /** Callback revalidating pin liveness, live policy, grant, and host quiescence before I/O. */
    @FunctionalInterface
    public interface AccessGuard {
        /**
         * Verifies authorization and fence validity for {@code file} and {@code access}, closing
         * the pin and throwing {@link WorkspaceException} if authority or quiescence was lost.
         *
         * @param file logical file reference
         * @param access required access right
         */
        void verify(FileRef file, Access access);
    }

    /** Slot-level high-water quota reservation ledger guarded by the slot I/O lock. */
    public interface QuotaLedger {
        /**
         * Attempts to reserve {@code deltaBytes} against the lease quota or throws
         * {@link WorkspaceException} with {@code LIMIT_EXCEEDED}.
         *
         * @param deltaBytes positive additional high-water bytes to charge
         * @param traceId correlation trace ID
         */
        void reserve(long deltaBytes, String traceId);
    }
}
