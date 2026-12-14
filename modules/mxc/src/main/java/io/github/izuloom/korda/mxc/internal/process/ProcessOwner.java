package io.github.izuloom.korda.mxc.internal.process;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CleanupFailure;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionMetadata;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.WaitResult;
import io.github.izuloom.korda.mxc.internal.async.Operation;
import io.github.izuloom.korda.mxc.internal.errors.NativeErrorReader;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.io.IoEngine;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.CloseSupport;
import io.github.izuloom.korda.mxc.internal.lifetime.Notifications;
import io.github.izuloom.korda.mxc.internal.lifetime.OwnedSandbox;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import io.github.izuloom.korda.mxc.internal.loading.RuntimeTarget;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import io.github.izuloom.korda.mxc.internal.platform.PlatformQueries;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

/** A retained process record and its sole native control owner. */
public class ProcessOwner<P extends MxcProcess> implements MxcProcess {
    private static final boolean MACOS = RuntimeTarget.isMacOs();
    protected final Object lock = new Object();
    private final ClientLifetime client;
    private final ClientOptions options;
    private final NativeLaunch launch;
    private final CompletableFuture<CleanupReport> cleanup = new CompletableFuture<>();
    private final CompletionStage<CleanupReport> cleanupView = cleanup.minimalCompletionStage();
    private final Operation<P> start;
    private final IdentityHashMap<Operation<WaitResult>, CompletableFuture<CleanupReport>> waiters = new IdentityHashMap<>();
    private final LinkedHashMap<Operation<PtySize>, Resize> resizes = new LinkedHashMap<>();
    private final List<CleanupFailure> cleanupFailures = new ArrayList<>();
    private ClientLifetime.Admission admission;
    private IoEngine io;
    private Operation<ExecutionResult> capture;
    private CaptureOptions initialCapture;
    private CompletableFuture<WaitResult> termination;
    private WaitResult terminal;
    private MxcException terminalFailure;
    private MxcException operationFailure;
    private TerminationReason requested;
    private boolean closing;
    private boolean forceIo;
    private boolean started;
    private long pid;
    private List<String> warnings = List.of();
    private Optional<ExecutionMetadata> metadata = Optional.empty();
    private PtySize size;
    private volatile Object retainedRelease;
    private volatile OwnedSandbox retainedSandbox;
    private volatile Arena retainedArena;
    private volatile Thread macControlThread;

    /** Prepares shared observations and retains the launch request before admitting the process. */
    public ProcessOwner(ClientLifetime client, ClientOptions options, NativeLaunch launch) {
        this.client = Objects.requireNonNull(client);
        this.options = Objects.requireNonNull(options);
        this.launch = Objects.requireNonNull(launch);
        size = launch.size().orElse(null);
        start = new Operation<>(lock, () -> request(TerminationReason.CANCELLED, true), cleanupView);
    }

    /** Returns the operation that transfers the process once startup has published it. */
    public Operation<P> startOperation() { return start; }
    /** Claims initial capture before starting the native owner and returns its observation. */
    public Operation<ExecutionResult> captureBeforeStart(CaptureOptions options) {
        synchronized (lock) {
            if (started) throw new IllegalStateException("Initial capture must precede admission");
            initialCapture = Objects.requireNonNull(options);
            capture = new Operation<>(lock, () -> request(TerminationReason.CANCELLED, true), cleanupView);
            return capture;
        }
    }

    /** Registers the process with the client and starts the sole native control thread. */
    public void startOwner() {
        synchronized (lock) {
            if (started) throw new IllegalStateException("Native owner already scheduled");
            admission = client.admit(this::requestClose);
            started = true;
        }
        try { Thread.ofPlatform().daemon(true).name("mxc-control").start(this::control); }
        catch (Throwable failure) {
            MxcException error = asFailure(failure);
            publishFailure(error);
            finishCleanup();
            throw error;
        }
    }

    /**
     * Owns the sandbox from launch through terminal observation, metadata collection and physical cleanup.
     */
    @SuppressWarnings("unchecked")
    private void control() {
        ResourceCounters.controlOwnerStarted();
        OwnedSandbox sandbox = null;
        MxcException primary = null;
        Arena arena = null;
        try {
            MacExitPoll exitPoll = MACOS ? new MacExitPoll() : null;
            if (MACOS) macControlThread = Thread.currentThread();
            arena = Arena.ofConfined();
            synchronized (lock) {
                if (closing || start.cancelled() || (capture != null && capture.cancelled())) {
                    if (!start.cancelled()) start.fail(failure(ErrorCode.CLOSED, "The admitted process start was closed"));
                    if (capture != null && !capture.cancelled()) capture.fail(failure(ErrorCode.CLOSED, "The admitted capture was closed"));
                    return;
                }
            }
            sandbox = launch.invoke(arena);
            long startedNanos = System.nanoTime();
            MemorySegment output = arena.allocate(ValueLayout.ADDRESS);
            MemorySegment exit = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment running = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment timedOut = arena.allocate(ValueLayout.JAVA_INT);
            long absentDescriptor = IoEngine.absentDescriptor();
            long[] descriptors = {absentDescriptor, absentDescriptor, absentDescriptor};
            MemorySegment stdio = arena.allocate(NativeGateway.layout("MxcNativeStdio")).fill((byte) absentDescriptor);
            // Start a waiting IO owner before transfer; every later partial output goes to that owner.
            IoEngine created = IoEngine.pending(options, launch.inherited(), this::ioFailure,
                    MACOS ? this::wakeControl : null);
            created.start();
            synchronized (lock) {
                io = created;
                if (initialCapture != null) { io.capture(initialCapture); initialCapture = null; }
                if (forceIo) io.forceClose();
            }
            if (!launch.inherited()) {
                int transferStatus;
                try { transferStatus = sandbox.call(handle -> NativeGateway.mxc_sandbox_take_native_stdio(handle, stdio)); }
                finally {
                    descriptors[0] = stdio.get(ValueLayout.JAVA_LONG, NativeGateway.offset("MxcNativeStdio", "stdin_handle"));
                    descriptors[1] = stdio.get(ValueLayout.JAVA_LONG, NativeGateway.offset("MxcNativeStdio", "stdout_handle"));
                    descriptors[2] = stdio.get(ValueLayout.JAVA_LONG, NativeGateway.offset("MxcNativeStdio", "stderr_handle"));
                    created.acceptDescriptors(descriptors);
                }
                NativeErrorReader.check(transferStatus);
            } else created.acceptDescriptors(descriptors);
            created.awaitReady();
            long actualPid = Integer.toUnsignedLong(sandbox.call(NativeGateway::mxc_sandbox_id));
            synchronized (lock) { pid = actualPid; }
            refreshMetadata(sandbox, output);
            if (!start.succeed((P) this)) request(TerminationReason.CANCELLED, true);
            TerminationReason issued = null;
            for (;;) {
                long remaining = launch.pollingTimeoutNanos() - (System.nanoTime() - startedNanos);
                boolean hasExited = pollNative(sandbox, exit, running, timedOut);
                if (hasExited) {
                    created.terminalObserved();
                    if (launch.pty()) {
                        while (!created.drainBarrier()) {
                            synchronized (lock) { if (forceIo) created.forceClose(); }
                            LockSupport.parkNanos(20_000_000);
                        }
                    }
                    NativeErrorReader.check(sandbox.call(handle -> NativeGateway.mxc_sandbox_wait(handle, exit, timedOut)));
                    refreshMetadata(sandbox, output);
                    boolean timeout = booleanResult(timedOut.get(ValueLayout.JAVA_INT, 0));
                    WaitResult outcome = new WaitResult(exit.get(ValueLayout.JAVA_INT, 0), timeout,
                            timeout ? TerminationReason.EXECUTION_TIMEOUT : issued == null ? TerminationReason.EXITED : issued);
                    publishTerminal(outcome);
                    break;
                }
                TerminationReason reason;
                synchronized (lock) { reason = requested; if (forceIo) created.forceClose(); }
                if (issued == null && reason != null) {
                    NativeErrorReader.check(sandbox.call(NativeGateway::mxc_sandbox_kill));
                    issued = reason;
                }
                dispatchResize(sandbox);
                long pause = 20_000_000;
                if (issued == null && launch.pollingTimeoutNanos() > 0) {
                    // An expired budget still needs a native completion check before we request timeout.
                    if (remaining <= 0) {
                        NativeErrorReader.check(sandbox.call(NativeGateway::mxc_sandbox_kill_for_timeout));
                        issued = TerminationReason.EXECUTION_TIMEOUT;
                    } else {
                        pause = Math.min(pause, remaining);
                    }
                }
                if (exitPoll != null) pause = Math.min(pause, exitPoll.nextNanos(created.drainBarrier(), issued != null));
                LockSupport.parkNanos(pause);
            }
        } catch (Throwable failure) {
            if (NativeCleanup.unconfirmed(failure)) retainedRelease = failure;
            primary = asFailure(failure);
            publishFailure(primary);
        } finally {
            IoEngine current;
            synchronized (lock) { current = io; }
            if (current != null) current.abandonTransfer();
            if (primary != null && current != null) current.forceClose();
            if (sandbox != null) {
                // PTY destruction is also a bridge finalizer, including failure paths.
                if (launch.pty() && current != null) {
                    while (!current.drainBarrier()) LockSupport.parkNanos(20_000_000);
                }
                try { sandbox.close(); }
                catch (Throwable cleanupFailure) {
                    if (!sandbox.nativeResourcesReleased()) {
                        retainedSandbox = sandbox;
                        if (retainedRelease == null) retainedRelease = cleanupFailure;
                    }
                    MxcException error = asFailure(cleanupFailure);
                    if (primary != null) primary.addSuppressed(error); else publishFailure(error);
                    recordCleanup(error);
                }
            }
            if (current != null) {
                current.finished().join();
                if (!current.nativeResourcesReleased() && retainedRelease == null) retainedRelease = current;
                var endpointFailures = current.cleanupFailures();
                synchronized (lock) {
                    cleanupFailures.addAll(endpointFailures);
                }
            }
            try {
                try { finishCapture(); }
                catch (Throwable failure) {
                    synchronized (lock) { if (capture != null) capture.fail(asFailure(failure)); }
                }
            } finally {
                try { rejectResizes(); }
                finally {
                    try {
                        if (retainedRelease != null) retainedArena = arena;
                        else if (arena != null) arena.close();
                    }
                    catch (Throwable failure) { recordCleanup(asFailure(failure)); }
                    finally { ResourceCounters.controlOwnerFinished(); finishCleanup(); }
                }
            }
        }
    }

    /** Performs the nonblocking native wait and reports whether the child has stopped. */
    private boolean pollNative(OwnedSandbox sandbox, MemorySegment exit, MemorySegment running, MemorySegment timedOut) {
        NativeErrorReader.check(sandbox.call(handle -> NativeGateway.mxc_sandbox_try_wait(handle, exit, running, timedOut)));
        return !booleanResult(running.get(ValueLayout.JAVA_INT, 0));
    }
    /** Decodes a native zero or one flag and rejects any other carrier value. */
    private static boolean booleanResult(int value) {
        return switch (value) {
            case 0 -> false;
            case 1 -> true;
            default -> throw NativeStrings.protocol("Native returned an invalid boolean carrier");
        };
    }

    /** Refreshes warnings and output metadata while releasing the native strings after copying them. */
    private void refreshMetadata(OwnedSandbox sandbox, MemorySegment out) {
        out.fill((byte) 0);
        List<String> nextWarnings = NativeCleanup.withRelease(out, () -> {
            NativeErrorReader.check(sandbox.call(handle -> NativeGateway.mxc_sandbox_warnings_json(handle, out)));
            MemorySegment pointer = out.get(ValueLayout.ADDRESS, 0);
            return pointer.address() == 0 ? List.of()
                    : JsonFields.strings(PlatformQueries.parse(NativeStrings.copy(pointer, NativeStrings.MAX_RESULT_BYTES)));
        }, ProcessOwner::freeOutput);
        out.fill((byte) 0);
        Optional<ExecutionMetadata> nextMetadata = NativeCleanup.withRelease(out, () -> {
            NativeErrorReader.check(sandbox.call(handle -> NativeGateway.mxc_sandbox_output_metadata_json(handle, out)));
            MemorySegment pointer = out.get(ValueLayout.ADDRESS, 0);
            return pointer.address() == 0 ? Optional.empty()
                    : Optional.of(NativeMetadata.parse(NativeStrings.copy(pointer, NativeStrings.MAX_RESULT_BYTES)));
        }, ProcessOwner::freeOutput);
        synchronized (lock) { warnings = nextWarnings; metadata = nextMetadata; }
    }
    /** Releases a native string returned through the provided output pointer. */
    private static void freeOutput(MemorySegment out) {
        MemorySegment pointer = out.get(ValueLayout.ADDRESS, 0);
        if (pointer.address() != 0) NativeCleanup.release(pointer, NativeGateway::mxc_string_free);
    }

    /** Wakes the Darwin owner without taking its lock, including when a drain precedes the park. */
    private void wakeControl() { LockSupport.unpark(macControlThread); }

    /** Signals native termination on an IO failure and distinguishes capture limit failures. */
    private void ioFailure(ErrorCode code) {
        request(code == ErrorCode.CAPTURE_LIMIT ? TerminationReason.CAPTURE_LIMIT : TerminationReason.TERMINATED, false);
    }
    /**
     * Records the first requested termination reason and wakes the control owner, optionally forcing IO
     * closed.
     */
    private void request(TerminationReason reason, boolean closeIo) {
        synchronized (lock) {
            if (requested == null) requested = reason;
            forceIo |= closeIo;
            if (closeIo && io != null) io.forceClose();
            if (MACOS) wakeControl();
            lock.notifyAll();
        }
    }
    /** Requests process closure, rejects pending resizes and keeps unreleased native state reachable. */
    private void requestClose() {
        synchronized (lock) { closing = true; }
        request(TerminationReason.CLIENT_CLOSED, true);
        rejectResizes();
        java.lang.ref.Reference.reachabilityFence(retainedRelease);
        java.lang.ref.Reference.reachabilityFence(retainedSandbox);
        java.lang.ref.Reference.reachabilityFence(retainedArena);
    }

    /**
     * Publishes the authoritative terminal result to registered waiters and termination observers once.
     */
    private void publishTerminal(WaitResult value) {
        synchronized (lock) {
            if (terminal != null || terminalFailure != null) return;
            terminal = value;
            for (var entry : waiters.entrySet()) {
                entry.getKey().succeed(value);
                Notifications.succeed(entry.getValue(), new CleanupReport(true, List.of()));
            }
            waiters.clear();
            if (termination != null) Notifications.succeed(termination, value);
            lock.notifyAll();
        }
    }
    /** Publishes a process failure to applicable observers while preserving an earlier terminal result. */
    private void publishFailure(MxcException error) {
        synchronized (lock) {
            if (operationFailure == null) operationFailure = error;
            if (terminal == null && terminalFailure == null) terminalFailure = error;
            start.fail(error);
            for (var entry : waiters.entrySet()) {
                entry.getKey().fail(error);
                Notifications.succeed(entry.getValue(), new CleanupReport(true, List.of()));
            }
            waiters.clear();
            if (termination != null) Notifications.fail(termination, error);
            lock.notifyAll();
        }
    }
    /** Records a physical cleanup failure for inclusion in the final cleanup report. */
    private void recordCleanup(MxcException error) {
        synchronized (lock) { cleanupFailures.add(new CleanupFailure(error.code(), "MXC physical cleanup reported a failure", error.nativeDetail())); }
    }
    /** Finishes client admission and publishes cleanup only when native release can be confirmed. */
    private void finishCleanup() {
        CleanupReport report;
        synchronized (lock) {
            if (MACOS) macControlThread = null;
            closing = true;
            lock.notifyAll();
            // A failed FFM free has ambiguous physical effects. Preserve the owner,
            // admission and storage; never retry a numeric fd or publish false success.
            if (retainedRelease != null) return;
            report = new CleanupReport(true, List.copyOf(cleanupFailures));
        }
        if (admission != null) admission.release(report);
        Notifications.succeed(cleanup, report);
    }

    /** Returns the cached process identifier supplied by the native backend. */
    @Override public long pid() { synchronized (lock) { return pid; } }
    /** Returns the cached terminal result without polling native state. */
    @Override public Optional<WaitResult> poll() { synchronized (lock) { return Optional.ofNullable(terminal); } }
    /** Claims and returns the optional borrowed stream for writing process input. */
    @Override public Optional<OutputStream> stdin() { synchronized (lock) { return requiredIo().stdin(); } }
    /** Claims and returns the optional borrowed stream for reading process output. */
    @Override public Optional<InputStream> stdout() { synchronized (lock) { return requiredIo().stdout(); } }
    /** Claims and returns the optional borrowed stream for reading process diagnostics. */
    @Override public Optional<InputStream> stderr() { synchronized (lock) { return requiredIo().stderr(); } }
    /** Returns the process stream owner once initialized. */
    private IoEngine requiredIo() { if (io == null) throw new IllegalStateException("Process stdio is not initialized"); return io; }

    /**
     * Waits interruptibly for authoritative termination after applying the unclaimed stream observation
     * policy.
     */
    @Override public WaitResult waitFor() throws InterruptedException {
        synchronized (lock) {
            requiredIo().observeTerminal();
            while (terminal == null && terminalFailure == null) lock.wait();
            if (terminalFailure != null) throw terminalFailure;
            return terminal;
        }
    }
    /** Waits up to the caller's observation budget for authoritative termination. */
    @Override public WaitResult waitFor(Duration timeout) throws InterruptedException, TimeoutException {
        Objects.requireNonNull(timeout);
        if (timeout.isNegative()) throw new IllegalArgumentException("Negative observation timeout");
        final long budget;
        try { budget = timeout.toNanos(); }
        catch (ArithmeticException failure) { throw new IllegalArgumentException("Observation timeout is too large", failure); }
        long began = System.nanoTime();
        synchronized (lock) {
            requiredIo().observeTerminal();
            while (terminal == null && terminalFailure == null) {
                long left = budget - (System.nanoTime() - began);
                if (left <= 0) throw new TimeoutException("MXC process observation timed out");
                lock.wait(left / 1_000_000, (int) (left % 1_000_000));
            }
            if (terminalFailure != null) throw terminalFailure;
            return terminal;
        }
    }

    /** Registers a cancellable wait observer subject to the live observer limit. */
    @Override public MxcOperation<WaitResult> waitForAsync() {
        synchronized (lock) {
            requiredIo().observeTerminal();
            if (waiters.size() >= 1024) throw failure(ErrorCode.RESOURCE_LIMIT, "The live wait-observer limit is reached");
            CompletableFuture<CleanupReport> observerCleanup = new CompletableFuture<>();
            @SuppressWarnings("unchecked") Operation<WaitResult>[] slot = (Operation<WaitResult>[]) new Operation<?>[1];
            Operation<WaitResult> operation = new Operation<>(lock, () -> {
                synchronized (lock) { waiters.remove(slot[0]); }
                Notifications.succeed(observerCleanup, new CleanupReport(true, List.of()));
            }, observerCleanup);
            slot[0] = operation;
            if (terminal != null) {
                operation.succeed(terminal);
                Notifications.succeed(observerCleanup, new CleanupReport(true, List.of()));
            } else if (terminalFailure != null) {
                operation.fail(terminalFailure);
                Notifications.succeed(observerCleanup, new CleanupReport(true, List.of()));
            } else waiters.put(operation, observerCleanup);
            return operation;
        }
    }

    /** Requests native termination once and returns the shared view of the eventual wait result. */
    @Override public CompletionStage<WaitResult> terminate() {
        synchronized (lock) {
            requiredIo().observeTerminal();
            if (termination == null) {
                termination = new CompletableFuture<>();
                if (terminal != null) Notifications.succeed(termination, terminal);
                else if (terminalFailure != null) Notifications.fail(termination, terminalFailure);
                else request(TerminationReason.TERMINATED, false);
            }
            return termination.minimalCompletionStage();
        }
    }
    /** Claims capture and returns an operation that observes its bounded output result. */
    @Override public MxcOperation<ExecutionResult> capture(CaptureOptions requested) {
        synchronized (lock) {
            if (capture != null) throw new IllegalStateException("Capture already owns this process");
            requiredIo().capture(requested);
            capture = new Operation<>(lock, () -> request(TerminationReason.CANCELLED, true), cleanupView);
            if (cleanup.isDone()) finishCapture();
            return capture;
        }
    }
    /**
     * Resolves capture after terminal state and IO cleanup, including any recorded partial result or
     * failure.
     */
    private void finishCapture() {
        synchronized (lock) {
            try {
            if (capture == null || capture.terminal()) return;
            if (operationFailure != null && terminal == null) {
                capture.fail(operationFailure);
                return;
            }
            if (terminal == null || io == null) {
                capture.fail(failure(ErrorCode.CLOSED, "Capture ended before a native process was published"));
                return;
            }
            ExecutionResult result = new ExecutionResult(terminal, io.capturedStdout(), io.capturedStderr(), warnings, metadata,
                    io.stdoutTruncated(), io.stderrTruncated());
            if (operationFailure != null) {
                capture.fail(new MxcException(operationFailure.code(), "MXC capture failed after execution",
                        operationFailure.nativeDetail(), Optional.of(result), Optional.of(operationFailure)));
                return;
            }
            Optional<ErrorCode> code = io.failureCode();
            if (code.isPresent()) capture.fail(new MxcException(code.get(), "MXC capture did not complete its IO contract",
                    Optional.empty(), Optional.of(result), Optional.empty()));
            else capture.succeed(result);
            } finally { if (io != null) io.releaseCapture(); }
        }
    }
    /** Returns the most recently copied native warning list. */
    @Override public List<String> warnings() { synchronized (lock) { return warnings; } }
    /** Returns the most recently copied optional execution metadata. */
    @Override public Optional<ExecutionMetadata> outputMetadata() { synchronized (lock) { return metadata; } }
    /** Requests closure and returns the shared observation of physical cleanup. */
    @Override public CompletionStage<CleanupReport> closeAsync() { requestClose(); return cleanupView; }
    /** Closes the process and waits for cleanup within the client's configured budget. */
    @Override public void close() { CloseSupport.await(closeAsync(), options.closeTimeout()); }

    /** Returns the last acknowledged terminal size. */
    protected PtySize currentSize() { synchronized (lock) { return Objects.requireNonNull(size); } }
    /** Enqueues a resize for the native control owner within the pending resize limit. */
    protected MxcOperation<PtySize> resizeOperation(PtySize nextSize) {
        Objects.requireNonNull(nextSize);
        synchronized (lock) {
            if (closing || terminal != null || terminalFailure != null) throw failure(ErrorCode.CLOSED, "The PTY process is closing");
            if (resizes.size() >= 64) throw failure(ErrorCode.RESOURCE_LIMIT, "The PTY resize queue is full");
            CompletableFuture<CleanupReport> done = new CompletableFuture<>();
            @SuppressWarnings("unchecked") Operation<PtySize>[] slot = (Operation<PtySize>[]) new Operation<?>[1];
            Operation<PtySize> operation = new Operation<>(lock, () -> {
                boolean removed;
                synchronized (lock) { removed = resizes.remove(slot[0]) != null; }
                if (removed) Notifications.succeed(done, new CleanupReport(true, List.of()));
            }, done);
            slot[0] = operation;
            resizes.put(operation, new Resize(nextSize, operation, done));
            if (MACOS) wakeControl();
            return operation;
        }
    }
    /** Dispatches the next eligible resize on the native owner and publishes its result. */
    private void dispatchResize(OwnedSandbox sandbox) {
        Resize resize;
        synchronized (lock) {
            if (closing || resizes.isEmpty()) return;
            var iterator = resizes.entrySet().iterator();
            resize = iterator.next().getValue(); iterator.remove();
            // Several resize requests may have shared one unpark permit.
            if (MACOS && !resizes.isEmpty()) wakeControl();
            if (resize.operation.cancelled()) {
                Notifications.succeed(resize.cleanup, new CleanupReport(true, List.of()));
                return;
            }
        }
        try {
            NativeErrorReader.check(sandbox.call(handle -> NativeGateway.mxc_sandbox_pty_resize(handle,
                    (short) resize.size.rows(), (short) resize.size.columns())));
            synchronized (lock) { size = resize.size; }
            resize.operation.succeed(resize.size);
        } catch (Throwable failure) { resize.operation.fail(asFailure(failure)); }
        finally { Notifications.succeed(resize.cleanup, new CleanupReport(true, List.of())); }
    }
    /** Rejects outstanding resizes once closing prevents their dispatch. */
    private void rejectResizes() {
        synchronized (lock) {
            for (Resize resize : resizes.values()) {
                resize.operation.fail(failure(ErrorCode.CLOSED, "The PTY process closed before resize dispatch"));
                Notifications.succeed(resize.cleanup, new CleanupReport(true, List.of()));
            }
            resizes.clear();
        }
    }
    /** Counts currently registered asynchronous wait observers. */
    public int waitRegistrationCount() { synchronized (lock) { return waiters.size(); } }
    /** Carries a queued terminal size, resize operation and cleanup completion. */
    private record Resize(PtySize size, Operation<PtySize> operation, CompletableFuture<CleanupReport> cleanup) {}
    /** Constructs a process failure with no native detail or partial result. */
    public static MxcException failure(ErrorCode code, String message) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.empty());
    }
    /** Normalizes failures from native ownership to an MXC exception, detaching retained cleanup state. */
    private static MxcException asFailure(Throwable failure) {
        if (NativeCleanup.unconfirmed(failure)) return NativeCleanup.detachedFailure(failure);
        return failure instanceof MxcException value ? value : new MxcException(ErrorCode.INTERNAL_ERROR,
                "MXC internal operation failed", Optional.empty(), Optional.empty(), Optional.of(failure));
    }
}
