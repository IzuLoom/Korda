package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CaptureOverflow;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.CleanupFailure;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import io.github.izuloom.korda.mxc.internal.loading.RuntimeTarget;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** The one platform IO owner for all transferred process descriptors. */
public final class IoEngine {
    /** Selects the descriptor carrier and transfer implementation for the host. */
    private static final boolean WINDOWS = RuntimeTarget.isWindows();
    /** Tracks the consumer entitled to service each native stdio direction. */
    private enum Claim {
        /** Endpoint has not been assigned to a consumer. */
        UNCLAIMED,
        /** Endpoint is reserved for its borrowed Java stream. */
        DIRECT,
        /** Endpoint is reserved for bounded capture. */
        CAPTURE,
        /** Endpoint is serviced without retaining its output. */
        DISCARD
    }
    private final Object lock = new Object();
    private final WindowsPipeWait windowsWait = WINDOWS ? new WindowsPipeWait() : null;
    private final PosixPipeWakeup posixWakeup;
    private final PipeWakeup pipeWait;
    private Runnable outputDrained;
    private final long[] descriptors;
    private final StreamEndpoint[] endpoints = new StreamEndpoint[3];
    private final Claim[] claims = {Claim.UNCLAIMED, Claim.UNCLAIMED, Claim.UNCLAIMED};
    private final ClientOptions options;
    private final boolean inherited;
    private final Consumer<ErrorCode> failureSignal;
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final boolean[] released = new boolean[3];
    private final boolean[] tracked = new boolean[3];
    // Reserve bounded diagnostic storage before accepting native descriptors.
    // Recording an allocation failure must not allocate again during cleanup.
    private final IOException[] failures = new IOException[16];
    private final ErrorCode[] cleanupCodes = new ErrorCode[failures.length];
    private int failureCount;
    private final EmergencyFailure ownerError = new EmergencyFailure("The IO owner failed");
    private final IOException overflowError = new EmergencyFailure("Additional IO failures exceeded the diagnostic budget");
    private final IOException[] releaseErrors = {
        new EmergencyFailure("Native stdin endpoint release could not be confirmed"),
        new EmergencyFailure("Native stdout endpoint release could not be confirmed"),
        new EmergencyFailure("Native stderr endpoint release could not be confirmed")
    };
    private CaptureState capture;
    private volatile boolean closing;
    private volatile boolean terminal;
    private volatile long terminalNanos;
    private volatile boolean barrier;
    private ErrorCode failureCode;
    private ErrorCode terminationSignal;
    private boolean started;
    private boolean transferPending;
    private boolean captureCloseRecorded;
    private volatile IOException initializationFailure;
    private volatile boolean unconfirmedRelease;
    private volatile Object retainedRelease;

    /**
     * Takes ownership of three stdio slots and records transferred descriptors before starting the IO
     * owner.
     */
    public IoEngine(long[] descriptors, ClientOptions options, boolean inherited, Consumer<ErrorCode> failureSignal) {
        if (descriptors.length != 3) throw new IllegalArgumentException("Three stdio endpoints are required");
        this.descriptors = descriptors.clone();
        this.options = Objects.requireNonNull(options);
        this.inherited = inherited;
        posixWakeup = WINDOWS || inherited ? null
                : RuntimeTarget.isMacOs() ? new MacPipeWakeup() : new LinuxPipeWakeup();
        pipeWait = WINDOWS ? windowsWait : posixWakeup;
        this.failureSignal = Objects.requireNonNull(failureSignal);
        // Resolve the destructor before accepting any native endpoints.
        NativeGateway.handle("mxc_native_pipe_close");
        registerDescriptors();
    }

    /** Schedule the IO owner while thread-start failure still owns no native endpoints. */
    public static IoEngine pending(ClientOptions options, boolean inherited, Consumer<ErrorCode> failureSignal) {
        return pending(options, inherited, failureSignal, null);
    }

    /** Registers an optional nonblocking control notification before the owner can observe output EOF. */
    public static IoEngine pending(ClientOptions options, boolean inherited, Consumer<ErrorCode> failureSignal,
                                   Runnable outputDrained) {
        long absent = absentDescriptor();
        IoEngine engine = new IoEngine(new long[] {absent, absent, absent}, options, inherited, failureSignal);
        engine.outputDrained = outputDrained;
        engine.transferPending = true;
        return engine;
    }

    /** Returns the platform carrier value used for an absent endpoint. */
    public static long absentDescriptor() { return WINDOWS ? 0 : -1; }

    /** Checks whether a value represents a valid Windows handle or POSIX descriptor. */
    private static boolean validDescriptor(long descriptor) {
        return WINDOWS ? descriptor != 0 && descriptor != -1 : descriptor >= 0 && descriptor <= Integer.MAX_VALUE;
    }

    /** Transfers pending stdio descriptors to the IO owner and releases its startup barrier. */
    public void acceptDescriptors(long[] values) {
        synchronized (lock) {
            if (!transferPending || values.length != 3) throw new IllegalStateException("Native stdio transfer is not pending");
            System.arraycopy(values, 0, descriptors, 0, 3);
            registerDescriptors();
            transferPending = false;
            lock.notifyAll();
        }
    }

    /**
     * Accounts for every transferred descriptor once even when the native result accidentally aliases
     * endpoints.
     */
    private void registerDescriptors() {
        for (int i = 0; i < 3; i++) {
            if (!validDescriptor(descriptors[i])) continue;
            boolean duplicate = false;
            for (int before = 0; before < i; before++) duplicate |= descriptors[before] == descriptors[i];
            if (duplicate) { released[i] = true; continue; }
            tracked[i] = true;
            ResourceCounters.descriptorAcquired();
        }
    }

    /** Wakes the IO owner without a transfer if startup cannot provide its native descriptors. */
    public void abandonTransfer() {
        synchronized (lock) {
            if (transferPending) {
                transferPending = false;
                closing = true;
                lock.notifyAll();
            }
        }
    }

    /** Starts the dedicated IO thread once and releases resources if thread creation fails. */
    public void start() {
        synchronized (lock) {
            if (started) throw new IllegalStateException("IO owner already started");
            started = true;
        }
        try { Thread.ofPlatform().daemon(true).name("mxc-io").start(this::run); }
        catch (OutOfMemoryError failure) { startFailed(failure); throw failure; }
        catch (Throwable failure) { startFailed(failure); throw failure; }
    }
    /**
     * Records startup failure and completes the owner after attempting release of all transferred
     * descriptors.
     */
    private void startFailed(Throwable failure) {
        // No production descriptor transfer occurs before this start succeeds.
        initializationFailure = ownerError(failure);
        try { releaseAll(); }
        finally { completeOwner(false); }
    }
    /** Waits for endpoint initialization and reports the owner's startup failure. */
    public void awaitReady() {
        ready.join();
        if (initializationFailure != null) {
            throw new MxcException(ErrorCode.IO_ERROR, "MXC native stdio initialization failed",
                    Optional.empty(), Optional.empty(), Optional.of(initializationFailure));
        }
    }
    /** Returns the future signaled when the IO owner has completed. */
    public CompletableFuture<Void> finished() { return finished; }
    /**
     * Reports confirmed release after the owner finishes, keeping any unconfirmed native state reachable.
     */
    public boolean nativeResourcesReleased() {
        java.lang.ref.Reference.reachabilityFence(retainedRelease);
        return finished.isDone() && !unconfirmedRelease;
    }
    /** Reports whether the IO owner has reached the drain barrier. */
    public boolean drainBarrier() { return barrier; }
    /** Claims the optional stdin endpoint for direct writes. */
    public Optional<OutputStream> stdin() { return claim(0).map(StreamEndpoint::writer); }
    /** Claims the optional stdout endpoint for direct reads. */
    public Optional<InputStream> stdout() { return claim(1).map(StreamEndpoint::reader); }
    /** Claims the optional stderr endpoint for direct reads. */
    public Optional<InputStream> stderr() { return claim(2).map(StreamEndpoint::reader); }

    /** Assigns an available endpoint to direct IO unless it is closing or belongs to another consumer. */
    private Optional<StreamEndpoint> claim(int index) {
        synchronized (lock) {
            if (endpoints[index] == null) return Optional.empty();
            if (closing) throw new IllegalStateException("The process streams are closing");
            if (claims[index] != Claim.UNCLAIMED && claims[index] != Claim.DIRECT)
                throw new IllegalStateException("The endpoint already belongs to another consumer");
            claims[index] = Claim.DIRECT;
            return Optional.of(endpoints[index]);
        }
    }

    /** Switches unclaimed outputs to discard and requests closure of unclaimed input before a wait. */
    public void observeTerminal() {
        synchronized (lock) {
            for (int index = 0; index < 3; index++) {
                if (endpoints[index] != null && claims[index] == Claim.UNCLAIMED) {
                    claims[index] = Claim.DISCARD;
                    if (index == 0) endpoints[index].requestClose(false);
                    else endpoints[index].discard();
                    if (pipeWait != null) pipeWait.signal();
                }
            }
        }
    }

    /**
     * Atomically reserves all endpoints for bounded capture before any competing stream accessor claims
     * them.
     */
    public void capture(CaptureOptions requested) {
        Objects.requireNonNull(requested);
        synchronized (lock) {
            if (inherited) throw new IllegalStateException("Inherited stdio cannot be captured");
            if (closing || capture != null) throw new IllegalStateException("The process cannot begin another capture");
            for (Claim claim : claims) if (claim != Claim.UNCLAIMED)
                throw new IllegalStateException("Capture requires untouched stdio endpoints");
            capture = new CaptureState(requested);
            for (int i = 0; i < claims.length; i++) claims[i] = Claim.CAPTURE;
            // A child may have reached EOF before the caller claims capture.
            // Its bounded queues still belong to the process and must be retained.
            if (finished.isDone()) serviceCapture(new byte[PipeIo.BUFFER_SIZE]);
            if (pipeWait != null) pipeWait.signal();
        }
    }

    /** Starts the post-terminal drain timer at the first terminal observation. */
    public void terminalObserved() {
        synchronized (lock) {
            if (!terminal) {
                terminalNanos = System.nanoTime();
                terminal = true;
                if (pipeWait != null) pipeWait.signal();
            }
        }
    }

    /**
     * Requests forced endpoint closure and records cancellation when a capture has not finished draining.
     */
    public void forceClose() {
        closing = true;
        synchronized (lock) {
            for (StreamEndpoint endpoint : endpoints) if (endpoint != null) endpoint.requestClose(true);
            if (capture != null && !allOutputReleased() && !captureCloseRecorded) {
                captureCloseRecorded = true;
                if (failureCode == null) failureCode = ErrorCode.CANCELLED;
            }
        }
    }

    /** Snapshots the retained endpoint failures under the IO lock. */
    public List<IOException> failures() { synchronized (lock) { return List.of(Arrays.copyOf(failures, failureCount)); } }
    /** Returns a stable cleanup report for incomplete IO without exposing raw failures. */
    public List<CleanupFailure> cleanupFailures() {
        synchronized (lock) {
            CleanupFailure[] report = new CleanupFailure[failureCount];
            for (int i = 0; i < report.length; i++) {
                report[i] = new CleanupFailure(cleanupCodes[i], "MXC endpoint cleanup reported incomplete IO", Optional.empty());
            }
            return List.of(report);
        }
    }
    /** Returns the first capture or IO failure category, if any. */
    public Optional<ErrorCode> failureCode() { synchronized (lock) { return Optional.ofNullable(failureCode); } }
    /** Copies retained standard output or returns an empty byte array when capture is absent. */
    public byte[] capturedStdout() { synchronized (lock) { return capture == null ? new byte[0] : capture.stdout.toByteArray(); } }
    /** Copies retained standard error or returns an empty byte array when capture is absent. */
    public byte[] capturedStderr() { synchronized (lock) { return capture == null ? new byte[0] : capture.stderr.toByteArray(); } }
    /** Reports whether bounded capture omitted any standard output bytes. */
    public boolean stdoutTruncated() { synchronized (lock) { return capture != null && capture.stdoutTruncated; } }
    /** Reports whether bounded capture omitted any standard error bytes. */
    public boolean stderrTruncated() { synchronized (lock) { return capture != null && capture.stderrTruncated; } }
    /** Releases accounting for retained capture bytes after the result has taken its copies. */
    public void releaseCapture() {
        synchronized (lock) {
            if (capture != null) {
                ResourceCounters.captureBytes(-((long) capture.stdout.size() + capture.stderr.size()));
                capture = null;
            }
        }
    }

    /**
     * Initializes and services transferred endpoints on the sole IO thread, then closes them and publishes
     * completion.
     */
    private void run() {
        boolean counted = false;
        try {
            ResourceCounters.ioOwnerStarted();
            counted = true;
            synchronized (lock) { while (transferPending) lock.wait(); }
            for (int i = 0; i < 3; i++) if (released[i] && validDescriptor(descriptors[i]))
                throw new IOException("Native stdio transfer aliases two endpoints to the same descriptor");
            for (int index = 0; index < 3; index++) {
                if (validDescriptor(descriptors[index]))
                    endpoints[index] = new StreamEndpoint(index == 0, options.streamBufferBytes(), options.closeTimeout(), pipeWait);
            }
            try (Arena arena = posixWakeup instanceof MacPipeWakeup ? Arena.ofShared() : Arena.ofConfined();
                 PipeIo pipe = WINDOWS ? new WindowsPipes(arena, descriptors) : new Posix(arena, descriptors, posixWakeup)) {
                try {
                    pump(pipe, arena);
                } catch (OutOfMemoryError allocationFailure) {
                    // This handler is inside both resource scopes. Native Image needs
                    // the allocation edge while this owner still holds the descriptors.
                    failOwner(allocationFailure);
                }
            }
        } catch (OutOfMemoryError failure) {
            // Native Image emits allocation exception edges for this direct typed
            // handler. A broader Throwable handler alone cannot provide them.
            failOwner(failure);
        } catch (Throwable failure) {
            failOwner(failure);
        } finally {
            try { releaseAll(); }
            finally { completeOwner(counted); }
        }
    }

    /** Configures the endpoints and pumps input and output until every slot is released. */
    private void pump(PipeIo pipe, Arena arena) throws IOException {
        for (int i = 0; i < 3; i++) {
            long descriptor = descriptors[i];
            if (descriptor == absentDescriptor()) released[i] = true;
            else if (validDescriptor(descriptor)) pipe.configureEndpoint(i);
            else throw new IOException("Native stdio endpoint is outside the platform descriptor domain");
        }
        // A new descriptor must not mask an invalid descriptor in the transferred set.
        if (!allReleased(released) && posixWakeup instanceof LinuxPipeWakeup linux) linux.open(arena);
        if (closing) for (StreamEndpoint endpoint : endpoints) if (endpoint != null) endpoint.requestClose(true);
        ready.complete(null);
        byte[] scratch = new byte[PipeIo.BUFFER_SIZE];
        int[] interests = new int[3];
        while (!allReleased(released)) {
            serviceCapture(scratch);
            ErrorCode signal;
            synchronized (lock) { signal = terminationSignal; terminationSignal = null; }
            if (signal != null) failureSignal.accept(signal);
            applyDeadline();
            int count = 0;
            for (int i = 0; i < 3; i++) {
                StreamEndpoint endpoint = endpoints[i];
                if (released[i] || endpoint == null) continue;
                if ((terminal && i == 0) || endpoint.shouldClose()) {
                    if (terminal && i == 0 && endpoint.size() > 0) {
                        IOException failure = new IOException("The process exited before queued stdin was delivered");
                        endpoint.failed(failure);
                        synchronized (lock) { record(ErrorCode.IO_ERROR, failure); }
                    }
                    release(i, released);
                    continue;
                }
                boolean interested;
                synchronized (lock) {
                    interested = i == 0 ? endpoint.size() > 0
                            : claims[i] == Claim.CAPTURE || claims[i] == Claim.DISCARD || endpoint.remaining() > 0;
                }
                if (interested) {
                    interests[count] = i;
                    pipe.interest(count, i);
                    count++;
                }
            }
            synchronized (lock) {
                if (terminal && capture != null && capture.inputOffset < capture.input.length) {
                    record(ErrorCode.IO_ERROR, new IOException("The process exited before capture input was delivered"));
                    capture.inputOffset = capture.input.length;
                }
            }
            if (allOutputReleased()) markDrained();
            if (allReleased(released)) break;
            boolean progress = false;
            if (pipe.await(count)) {
                for (int slot = 0; slot < count; slot++) {
                    int events = pipe.events(slot);
                    if (events == 0) continue;
                    int index = interests[slot];
                    StreamEndpoint endpoint = endpoints[index];
                    if ((events & PipeIo.INVALID) != 0) {
                        failEndpoint(index, new IOException(pipe.readinessFailure()), released);
                    } else if (index == 0) {
                        progress |= write(pipe, endpoint, scratch, released);
                    } else {
                        progress |= read(pipe, index, endpoint, scratch, released, (events & PipeIo.READABLE) != 0);
                    }
                }
            }
            if (windowsWait != null) windowsWait.afterScan(progress);
        }
    }

    /** Publishes an owner failure to initialized endpoints and notifies native control. */
    private void failOwner(Throwable failure) {
        if (posixWakeup != null && posixWakeup.unconfirmedRelease()) {
            unconfirmedRelease = true;
            retainedRelease = failure;
        }
        IOException error = ownerError(failure);
        if (!ready.isDone()) initializationFailure = error;
        synchronized (lock) { record(ErrorCode.IO_ERROR, error); }
        for (StreamEndpoint endpoint : endpoints) if (endpoint != null) endpoint.failed(error);
        try { failureSignal.accept(ErrorCode.IO_ERROR); }
        catch (OutOfMemoryError ignored) { /* Physical release must still continue. */ }
        catch (Throwable ignored) { /* Physical release must still continue. */ }
    }

    /**
     * Normalizes a failure to a safe IO exception without discarding native state whose release is
     * uncertain.
     */
    private IOException ownerError(Throwable failure) {
        // A raw unconfirmed cleanup carrier stays private on its owner. An OOME
        // can be retained as value data without allocating a second exception.
        boolean expose = failure instanceof OutOfMemoryError && !unconfirmedRelease;
        if (!expose && !unconfirmedRelease) {
            try { expose = !NativeCleanup.unconfirmed(failure); }
            catch (OutOfMemoryError ignored) { /* Diagnostic introspection is optional. */ }
            catch (Throwable ignored) { /* Keep the preallocated detached failure. */ }
        }
        if (expose) {
            if (failure instanceof IOException error) return error;
            ownerError.safeCause(failure);
        }
        return ownerError;
    }

    /** Attempts release of each remaining valid descriptor even after a destructor fails. */
    private void releaseAll() {
        for (int i = 0; i < 3; i++) if (!released[i] && validDescriptor(descriptors[i])) {
            try { release(i, released); }
            catch (OutOfMemoryError failure) { recordReleaseFailure(i); }
            catch (Throwable failure) { recordReleaseFailure(i); }
        }
    }

    /** Records a preallocated descriptor release diagnostic when cleanup may be unable to allocate. */
    private void recordReleaseFailure(int index) {
        synchronized (lock) { record(ErrorCode.IO_ERROR, releaseErrors[index]); }
    }

    /** Publishes the drain barrier once, even if the last endpoint closed during error cleanup. */
    private void markDrained() {
        if (barrier) return;
        barrier = true;
        if (outputDrained != null) outputDrained.run();
    }

    /** Completes startup and finish observations and unwinds the live IO owner count. */
    private void completeOwner(boolean counted) {
        markDrained();
        try { if (counted) ResourceCounters.ioOwnerFinished(); }
        catch (OutOfMemoryError ignored) { /* Completion publication must still continue. */ }
        finally {
            // The result is published before CompletableFuture invokes observers.
            // A failing observer must not prevent publication of the other result.
            try { ready.complete(null); }
            catch (OutOfMemoryError ignored) { /* Continue to the final completion. */ }
            finally { finished.complete(null); }
        }
    }

    /** Sends queued stdin bytes and records native progress without consuming unacknowledged bytes. */
    private boolean write(PipeIo pipe, StreamEndpoint endpoint, byte[] scratch, boolean[] released) throws IOException {
        int length = endpoint.peek(scratch, scratch.length);
        if (length == 0) return false;
        MemorySegment.copy(scratch, 0, pipe.buffer, ValueLayout.JAVA_BYTE, 0, length);
        long written = pipe.writeInput(length);
        if (written > length) throw new IOException("Native write exceeded its offered byte count");
        if (written > 0) endpoint.completeWrite((int) written);
        else if (written < 0 && !pipe.retry(true))
            failEndpoint(0, new IOException("Stdin write failed with " + pipe.errorDetail()), released);
        return written > 0;
    }

    /**
     * Reads output within the active consumer's capacity and services its capture, discard or direct
     * stream claim.
     */
    private boolean read(PipeIo pipe, int index, StreamEndpoint endpoint, byte[] scratch, boolean[] released,
                      boolean readable) throws IOException {
        int maximum;
        synchronized (lock) {
            if (claims[index] == Claim.CAPTURE || claims[index] == Claim.DISCARD) {
                maximum = scratch.length;
            } else if (readable) {
                // Reserve storage before consuming bytes from the kernel pipe.
                maximum = endpoint.writableForRead(scratch.length);
            } else {
                // A hangup without POLLIN may be EOF or an error. Preserve the
                // read result without allocating an idle output queue.
                maximum = Math.min(scratch.length, endpoint.remaining());
            }
        }
        if (maximum == 0) return false;
        long count = pipe.readEndpoint(index, maximum);
        if (count > maximum) throw new IOException("Native read exceeded its offered byte count");
        if (count == 0) { endpoint.naturalEof(); release(index, released); }
        else if (count < 0) {
            if (!pipe.retry(false)) failEndpoint(index, new IOException("Output read failed with " + pipe.errorDetail()), released);
        } else {
            int length = Math.toIntExact(count);
            MemorySegment.copy(pipe.buffer, ValueLayout.JAVA_BYTE, 0, scratch, 0, length);
            synchronized (lock) {
                if (claims[index] == Claim.CAPTURE) retain(index, scratch, length);
                else if (claims[index] != Claim.DISCARD) endpoint.enqueue(scratch, 0, length);
            }
        }
        return count >= 0;
    }

    /** Pumps remaining capture input and consumes buffered output under the IO lock. */
    private void serviceCapture(byte[] scratch) {
        synchronized (lock) {
            if (capture == null) return;
            StreamEndpoint input = endpoints[0];
            if (input != null && !input.closing() && !input.released()) {
                capture.inputOffset += input.enqueue(capture.input, capture.inputOffset, capture.input.length - capture.inputOffset);
                if (capture.inputOffset == capture.input.length) input.requestClose(false);
            }
            for (int index = 1; index < 3; index++) if (endpoints[index] != null) {
                StreamEndpoint endpoint = endpoints[index];
                int count;
                while ((count = endpoint.peek(scratch, scratch.length)) > 0) {
                    retain(index, scratch, count);
                    endpoint.remove(count);
                }
            }
        }
    }

    /**
     * Retains only the configured prefix of captured output, marking truncation and any capture limit
     * failure.
     */
    private void retain(int index, byte[] bytes, int count) {
        ByteArrayOutputStream target = index == 1 ? capture.stdout : capture.stderr;
        int limit = index == 1 ? capture.options.maxStdoutBytes() : capture.options.maxStderrBytes();
        int accepted = Math.min(count, limit - target.size());
        if (accepted > 0) { target.write(bytes, 0, accepted); ResourceCounters.captureBytes(accepted); }
        if (accepted < count) {
            if (index == 1) capture.stdoutTruncated = true; else capture.stderrTruncated = true;
            if (capture.options.overflow() == CaptureOverflow.FAIL && failureCode == null) {
                failureCode = ErrorCode.CAPTURE_LIMIT;
                terminationSignal = ErrorCode.CAPTURE_LIMIT;
            }
        }
    }

    /** Applies the post-terminal drain budget and closes output endpoints that have not reached EOF. */
    private void applyDeadline() {
        if (!terminal) return;
        synchronized (lock) {
            Duration limit = capture == null ? options.drainTimeout() : capture.options.drainTimeout();
            if (System.nanoTime() - terminalNanos < limit.toNanos()) return;
            for (int i = 1; i < 3; i++) if (endpoints[i] != null && !endpoints[i].released() && !endpoints[i].closing()) {
                IOException failure = new IOException("Output drain exceeded the post-terminal deadline");
                endpoints[i].failed(failure);
                record(ErrorCode.DRAIN_TIMEOUT, failure);
            }
        }
    }

    /**
     * Records an endpoint failure, releases its descriptor and reports failed output to the process owner.
     */
    private void failEndpoint(int index, IOException failure, boolean[] released) {
        endpoints[index].failed(failure);
        synchronized (lock) { record(ErrorCode.IO_ERROR, failure); }
        release(index, released);
        if (index != 0) failureSignal.accept(ErrorCode.IO_ERROR);
    }
    /** Retains distinct IO failures up to the preallocated diagnostic budget. */
    private void record(ErrorCode code, IOException failure) {
        if (failureCode == null) failureCode = code;
        for (int i = 0; i < failureCount; i++) if (failures[i] == failure) return;
        if (failureCount < failures.length) {
            cleanupCodes[failureCount] = code;
            failures[failureCount++] = failure;
        } else {
            cleanupCodes[failures.length - 1] = ErrorCode.IO_ERROR;
            failures[failures.length - 1] = overflowError;
        }
    }
    /**
     * Attempts descriptor release once and records unconfirmed destruction without decrementing ownership.
     */
    private void release(int index, boolean[] released) {
        if (released[index]) return;
        // An unconfirmed close cannot be retried because the OS may reuse the descriptor.
        released[index] = true;
        try {
            // The primitive descriptor and this strong owner retain an unconfirmed close.
            NativeGateway.mxc_native_pipe_close(descriptors[index]);
            if (tracked[index]) { tracked[index] = false; ResourceCounters.descriptorReleased(); }
        }
        catch (OutOfMemoryError failure) { unconfirmedRelease = true; retainedRelease = failure; throw failure; }
        catch (Throwable failure) { unconfirmedRelease = true; retainedRelease = failure; throw failure; }
        finally { if (endpoints[index] != null) endpoints[index].releasedByOwner(); }
    }
    /** Reports whether all three descriptor slots have reached their release state. */
    private static boolean allReleased(boolean[] released) { return released[0] && released[1] && released[2]; }
    /** Reports whether both output endpoints are absent or have been released. */
    private boolean allOutputReleased() {
        return (endpoints[1] == null || endpoints[1].released()) && (endpoints[2] == null || endpoints[2].released());
    }

    /** Preallocated IO failure that can retain its diagnostic cause without allocating a stack trace. */
    private static final class EmergencyFailure extends IOException {
        private static final long serialVersionUID = 1L;
        private volatile Throwable safeCause;
        /** Creates a reusable failure message for an owner cleanup path. */
        EmergencyFailure(String message) { super(message); }
        /** Retains the first available cause for this emergency diagnostic. */
        void safeCause(Throwable failure) { if (safeCause == null) safeCause = failure; }
        /** Returns the diagnostic cause retained during the failure. */
        @Override public Throwable getCause() { return safeCause; }
        /** Skips stack trace allocation for the preallocated diagnostic. */
        @Override public Throwable fillInStackTrace() { return this; }
    }

    /** Holds pending stdin and bounded stdout and stderr storage for one capture. */
    private static final class CaptureState {
        final CaptureOptions options;
        final byte[] input;
        final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int inputOffset;
        boolean stdoutTruncated;
        boolean stderrTruncated;
        /** Retains the capture budgets and snapshots the supplied input. */
        CaptureState(CaptureOptions options) { this.options = options; input = options.input(); }
    }
}
