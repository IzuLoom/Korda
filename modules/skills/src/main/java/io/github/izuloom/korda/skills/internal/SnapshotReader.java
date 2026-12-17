package io.github.izuloom.korda.skills.internal;

import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillSource;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages owned stream lifecycles, close-once guarantees, bounded concurrent reads, cancellation
 * interruption, and exact byte/digest verification for a {@link Catalog}.
 */
public final class SnapshotReader {
    /** Maximum number of concurrent in-flight {@code read} operations permitted per catalog. */
    public static final int MAX_CONCURRENT_READS = 16;

    private static final int STREAM_BUFFER_SIZE = 8_192;

    private final Semaphore readPermits = new Semaphore(MAX_CONCURRENT_READS);
    private final Set<StreamOwner> activeStreams = ConcurrentHashMap.newKeySet();
    private final Set<OperationHandle> activeOperations = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Creates a new snapshot reader with 16 concurrent read permits. */
    public SnapshotReader() {}

    /**
     * Tracks a single catalog operation so observer cancellation or catalog closure can interrupt
     * its owned stream read and prevent late delivery.
     */
    public final class OperationHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Thread workerThread;
        private volatile StreamOwner currentStream;

        /** Registers this handle with the enclosing reader. */
        OperationHandle() {
            activeOperations.add(this);
        }

        /**
         * Returns whether this operation has been cancelled or the catalog has been closed.
         *
         * @return {@code true} if cancelled or closed
         */
        public boolean isStopped() {
            return cancelled.get() || closed.get();
        }

        /**
         * Returns whether the caller specifically cancelled this operation.
         *
         * @return {@code true} if cancelled
         */
        public boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * Binds the currently executing worker thread while an owned operation runs.
         *
         * @param thread worker thread executing this operation, or {@code null} to clear
         */
        public void bindWorker(Thread thread) {
            this.workerThread = thread;
        }

        /**
         * Cancels this operation, closes any currently owned stream once, and interrupts the
         * worker thread if currently executing an owned read.
         */
        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            stopOwnedIo();
        }

        /**
         * Closes the currently bound stream once and interrupts the bound worker thread if any.
         */
        void stopOwnedIo() {
            StreamOwner owner = this.currentStream;
            if (owner != null) {
                owner.closeOnce();
            }
            Thread t = this.workerThread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
        }

        /**
         * Unregisters this handle after the operation completes and clears any residual interrupt
         * status before returning the worker thread to the host executor.
         */
        public void finish() {
            activeOperations.remove(this);
            this.workerThread = null;
            this.currentStream = null;
            Thread.interrupted();
        }
    }

    /**
     * Close-once wrapper for one {@link InputStream} returned by {@link SkillSource#open}.
     */
    private final class StreamOwner {
        private final InputStream stream;
        private final AtomicBoolean streamClosed = new AtomicBoolean(false);

        /**
         * Creates an owner for {@code stream} and registers it immediately before any read occurs.
         *
         * @param stream host-returned input stream owned by the catalog
         */
        StreamOwner(InputStream stream) {
            this.stream = stream;
            activeStreams.add(this);
        }

        /**
         * Closes the owned stream at most once and removes it from the active registry.
         */
        void closeOnce() {
            if (streamClosed.compareAndSet(false, true)) {
                activeStreams.remove(this);
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Best-effort close on already-failing or cancelled streams.
                }
            }
        }
    }

    /**
     * Creates and registers a new {@link OperationHandle}.
     *
     * @return a fresh handle for tracking an asynchronous catalog operation
     */
    public OperationHandle newOperation() {
        return new OperationHandle();
    }

    /**
     * Attempts to acquire one of the 16 concurrent read permits without blocking.
     *
     * @param id skill identity for safe diagnostics
     * @throws SkillException with {@link SkillError#LIMIT} if all 16 read slots are occupied
     */
    public void acquireReadPermit(SkillId id) {
        if (!readPermits.tryAcquire()) {
            throw new SkillException(
                    SkillError.LIMIT,
                    SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Concurrent read limit of 16 exceeded"));
        }
    }

    /**
     * Releases a previously acquired concurrent read permit.
     */
    public void releaseReadPermit() {
        readPermits.release();
    }

    /**
     * Marks this reader closed, closes all active owned streams once, and interrupts all active
     * owned operations without waiting on the host executor.
     */
    public void closeAll() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<StreamOwner> streams = new ArrayList<>(activeStreams);
        for (StreamOwner owner : streams) {
            owner.closeOnce();
        }
        List<OperationHandle> ops = new ArrayList<>(activeOperations);
        for (OperationHandle op : ops) {
            op.stopOwnedIo();
        }
    }

    /**
     * Opens {@code SKILL.md} and parses only its delimited frontmatter header, closing the owned
     * stream exactly once.
     *
     * @param source host-supplied snapshot source
     * @param manifest validated manifest
     * @param scope caller scope
     * @param handle active operation handle
     * @return parsed progressive-disclosure header
     */
    public FrontMatter.ParsedHeader readFrontMatter(
            SkillSource source,
            Manifest manifest,
            Scope scope,
            OperationHandle handle) {
        checkNotStopped(manifest.id(), handle);
        StreamOwner owner = openOwnedStream(source, manifest, PackageVerifier.SKILL_MD_PATH, scope, handle);
        try {
            return FrontMatter.readAndParse(owner.stream, manifest.id());
        } catch (SkillException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw mapStopOrIo(manifest.id(), handle);
        } finally {
            handle.currentStream = null;
            owner.closeOnce();
        }
    }

    /**
     * Streams a declared file from {@code source}, checks exact length, overflow detection, and
     * SHA-256 digest without allocating unbounded memory, and closes the stream exactly once.
     *
     * @param source host-supplied snapshot source
     * @param manifest validated manifest
     * @param file declared file entry to verify
     * @param scope caller scope
     * @param handle active operation handle
     * @param captureBytes whether to retain and return the verified byte array
     * @return verified byte array if {@code captureBytes} is {@code true}, otherwise {@code null}
     */
    public byte[] streamAndVerifyEntry(
            SkillSource source,
            Manifest manifest,
            SkillFile file,
            Scope scope,
            OperationHandle handle,
            boolean captureBytes) {
        SkillId id = manifest.id();
        checkNotStopped(id, handle);
        long expectedLength = file.length();
        if (captureBytes && expectedLength > PackageVerifier.MAX_RESOURCE_BYTES) {
            throw new SkillException(
                    SkillError.LIMIT,
                    SkillValidation.safeDiagnostic(SkillError.LIMIT, id, "Declared file length exceeds limit"));
        }

        StreamOwner owner = openOwnedStream(source, manifest, file.path(), scope, handle);
        try {
            MessageDigest md = SkillValidation.newSha256();
            byte[] captured = captureBytes ? new byte[(int) expectedLength] : null;
            byte[] scratch = captureBytes ? null : new byte[(int) Math.min(STREAM_BUFFER_SIZE, Math.max(1L, expectedLength))];
            long remaining = expectedLength;
            int offset = 0;

            while (remaining > 0L) {
                checkNotStopped(id, handle);
                int read;
                if (captureBytes) {
                    int chunk = (int) Math.min(STREAM_BUFFER_SIZE, remaining);
                    read = owner.stream.read(captured, offset, chunk);
                } else {
                    int chunk = (int) Math.min(scratch.length, remaining);
                    read = owner.stream.read(scratch, 0, chunk);
                }
                if (read < 0) {
                    throw new SkillException(
                            SkillError.DIGEST_CHANGED,
                            SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Stream ended shorter than declared length"));
                }
                if (read == 0) {
                    continue;
                }
                if (captureBytes) {
                    md.update(captured, offset, read);
                    offset += read;
                } else {
                    md.update(scratch, 0, read);
                }
                remaining -= read;
            }

            checkNotStopped(id, handle);
            int extra = owner.stream.read();
            if (extra != -1) {
                throw new SkillException(
                        SkillError.DIGEST_CHANGED,
                        SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Stream exceeded declared file length"));
            }

            String actualSha = SkillValidation.toLowerHex(md.digest());
            if (!actualSha.equals(file.sha256())) {
                throw new SkillException(
                        SkillError.DIGEST_CHANGED,
                        SkillValidation.safeDiagnostic(SkillError.DIGEST_CHANGED, id, "Stream content SHA-256 mismatch"));
            }
            return captured;
        } catch (SkillException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw mapStopOrIo(id, handle);
        } finally {
            handle.currentStream = null;
            owner.closeOnce();
        }
    }

    /**
     * Invokes {@link SkillSource#open} and registers the returned stream in a close-once owner
     * before any read occurs.
     *
     * @param source host-supplied snapshot source
     * @param manifest validated manifest
     * @param relativePath canonical relative path to open
     * @param scope authenticated caller scope
     * @param handle active operation handle
     * @return registered {@link StreamOwner}
     */
    private StreamOwner openOwnedStream(
            SkillSource source,
            Manifest manifest,
            String relativePath,
            Scope scope,
            OperationHandle handle) {
        SkillId id = manifest.id();
        InputStream stream;
        try {
            stream = source.open(id, manifest.digest(), relativePath, scope);
        } catch (SkillException e) {
            throw new SkillException(e.code(), SkillValidation.safeDiagnostic(e.code(), id, "Source rejected open"));
        } catch (IOException | RuntimeException e) {
            throw mapStopOrIo(id, handle);
        }
        if (stream == null) {
            throw new SkillException(
                    SkillError.IO,
                    SkillValidation.safeDiagnostic(SkillError.IO, id, "Source returned null stream"));
        }
        StreamOwner owner = new StreamOwner(stream);
        handle.currentStream = owner;
        if (handle.isStopped()) {
            handle.currentStream = null;
            owner.closeOnce();
            throw mapStopOrIo(id, handle);
        }
        return owner;
    }

    /**
     * Throws {@link SkillError#CLOSED} or {@link SkillError#IO} if the catalog was closed or the
     * operation was cancelled.
     *
     * @param id skill identity for safe diagnostics
     * @param handle active operation handle
     */
    private void checkNotStopped(SkillId id, OperationHandle handle) {
        if (closed.get()) {
            throw new SkillException(SkillError.CLOSED, SkillValidation.safeDiagnostic(SkillError.CLOSED, id, "Catalog closed"));
        }
        if (handle.isCancelled() || Thread.currentThread().isInterrupted()) {
            throw new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, id, "Operation cancelled"));
        }
    }

    /**
     * Maps an I/O or interruption failure to {@link SkillError#CLOSED} if the catalog is closed,
     * otherwise {@link SkillError#IO}.
     *
     * @param id skill identity for safe diagnostics
     * @param handle active operation handle
     * @return sanitized {@link SkillException}
     */
    private SkillException mapStopOrIo(SkillId id, OperationHandle handle) {
        if (closed.get()) {
            return new SkillException(SkillError.CLOSED, SkillValidation.safeDiagnostic(SkillError.CLOSED, id, "Catalog closed during read"));
        }
        if (handle.isCancelled() || Thread.currentThread().isInterrupted()) {
            return new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, id, "Read cancelled"));
        }
        return new SkillException(SkillError.IO, SkillValidation.safeDiagnostic(SkillError.IO, id, "Source I/O failure"));
    }
}
