package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.LocalWorkspaceResolver;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceHost;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import io.github.izuloom.korda.workspace.WorkspaceView;
import io.github.izuloom.korda.workspace.Workspaces;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Concrete {@link WorkspaceHost} owning one exclusively locked private base directory, its
 * lifecycle state machine ({@code NEW -> RECOVERING -> OPEN -> CLOSING -> CLOSED | SEALED}),
 * its control-plane registry, and its {@link LeaseCoordinator}.
 */
public final class LocalWorkspaceHost implements WorkspaceHost {
    private static final String OPEN_TRACE = "open";
    private static final String RECOVER_TRACE = "recover";

    private enum State {
        NEW,
        RECOVERING,
        OPEN,
        CLOSING,
        CLOSED,
        SEALED
    }

    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
    private final Object recoveryLock = new Object();
    private final Object closeLock = new Object();

    private final Executor io;
    private final FileChannel lockChannel;
    private final FileLock ownerLock;
    private final LeaseCoordinator coordinator;
    private final LocalWorkspaceResolver resolver;

    private CompletableFuture<Void> recoveryFuture;
    private boolean lockReleased;

    /**
     * Constructs an unstarted host owning an already-acquired exclusive file lock and initialized
     * control layout.
     */
    private LocalWorkspaceHost(
            Path privateBase,
            String baseIdentity,
            TargetRef target,
            HostGuard guard,
            Clock utc,
            LongSupplier tickerNanos,
            Executor io,
            SlotRegistry registry,
            FileChannel lockChannel,
            FileLock ownerLock) {
        this.io = io;
        this.lockChannel = lockChannel;
        this.ownerLock = ownerLock;
        this.coordinator = new LeaseCoordinator(
                privateBase,
                baseIdentity,
                target,
                guard,
                utc,
                tickerNanos,
                io,
                registry,
                new LeaseCoordinator.HostLifecycleView() {
                    /** Reports whether the host is currently open. */
                    @Override
                    public boolean isOpen() {
                        return state.get() == State.OPEN;
                    }

                    /** Reports whether the host is shutting down, closed, or sealed. */
                    @Override
                    public boolean isClosingOrClosed() {
                        State s = state.get();
                        return s == State.CLOSING || s == State.CLOSED || s == State.SEALED;
                    }

                    /** Maps non-open host states to CLOSED or STORE_UNAVAILABLE. */
                    @Override
                    public WorkspaceException checkOpenError(String traceId) {
                        State s = state.get();
                        if (s == State.OPEN) {
                            return null;
                        }
                        if (s == State.SEALED) {
                            return WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                        }
                        return WorkspaceException.of("CLOSED", traceId);
                    }
                });
        this.resolver = new ResolverView();
    }

    /**
     * Validates {@code privateBase}, acquires the exclusive {@code control/owner.lck} file lock
     * once, verifies or initializes control metadata, and returns an unstarted {@link WorkspaceHost}.
     *
     * @param privateBase absolute private host-provisioned base directory
     * @param target concrete target tuple
     * @param guard host guard
     * @param utc UTC wall clock
     * @param tickerNanos monotonic nanosecond supplier
     * @param io bounded I/O executor
     * @return unstarted {@link WorkspaceHost}
     */
    public static WorkspaceHost open(
            Path privateBase,
            TargetRef target,
            HostGuard guard,
            Clock utc,
            LongSupplier tickerNanos,
            Executor io) {
        Objects.requireNonNull(privateBase, "privateBase");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(utc, "utc");
        Objects.requireNonNull(tickerNanos, "tickerNanos");
        Objects.requireNonNull(io, "io");
        if (!privateBase.isAbsolute()) {
            throw new IllegalArgumentException("privateBase must be absolute");
        }

        // Validate base directory: no symlink ancestors, real directory, no group/other write.
        JobTree.requirePrivateDirectory(privateBase, false, OPEN_TRACE);
        JobTree.requireSafe(guard, privateBase, privateBase, Access.WRITE, OPEN_TRACE);
        String baseIdentity = JobTree.requireIdentity(guard, privateBase, OPEN_TRACE);

        // Inspect existing top-level entries: only empty base or {control[, jobs]} allowed.
        Set<String> topEntries = new HashSet<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(privateBase)) {
            for (Path entry : ds) {
                Path fn = entry.getFileName();
                if (fn == null) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
                }
                topEntries.add(fn.toString());
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
        }

        boolean freshBootstrap = topEntries.isEmpty();
        if (!freshBootstrap) {
            if (!topEntries.contains("control")) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
            }
            for (String entry : topEntries) {
                if (!"control".equals(entry) && !"jobs".equals(entry)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
                }
            }
        }

        Path controlDir = privateBase.resolve("control");
        Path requestsDir = controlDir.resolve("requests");
        Path slotsDir = controlDir.resolve("slots");
        Path jobsDir = privateBase.resolve("jobs");
        Path lockFile = controlDir.resolve("owner.lck");

        FileChannel lockChannel = null;
        FileLock lock = null;
        boolean success = false;
        try {
            if (freshBootstrap) {
                JobTree.createPrivateDirectory(controlDir, OPEN_TRACE);
                persistDir(guard, privateBase);
            } else {
                JobTree.requirePrivateDirectory(controlDir, true, OPEN_TRACE);
            }

            if (Files.isSymbolicLink(lockFile)) {
                throw WorkspaceException.of("UNSAFE_PATH", OPEN_TRACE);
            }
            try {
                lockChannel = FileChannel.open(
                        lockFile,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
                lock = lockChannel.tryLock();
            } catch (OverlappingFileLockException ex) {
                throw WorkspaceException.of("BUSY", OPEN_TRACE);
            } catch (IOException ex) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
            }
            if (lock == null) {
                throw WorkspaceException.of("BUSY", OPEN_TRACE);
            }
            // Verify functioning directory persistence under the exclusive lock.
            persistDir(guard, controlDir);

            SlotRegistry registry = new SlotRegistry(controlDir, baseIdentity, target, guard);
            if (freshBootstrap) {
                JobTree.createPrivateDirectory(requestsDir, OPEN_TRACE);
                JobTree.createPrivateDirectory(slotsDir, OPEN_TRACE);
                persistDir(guard, controlDir);
                JobTree.createPrivateDirectory(jobsDir, OPEN_TRACE);
                persistDir(guard, privateBase);
                registry.initializeFresh(OPEN_TRACE);
            } else {
                JobTree.requirePrivateDirectory(requestsDir, true, OPEN_TRACE);
                JobTree.requirePrivateDirectory(slotsDir, true, OPEN_TRACE);
                if (Files.exists(jobsDir, LinkOption.NOFOLLOW_LINKS)) {
                    JobTree.requirePrivateDirectory(jobsDir, true, OPEN_TRACE);
                } else {
                    JobTree.createPrivateDirectory(jobsDir, OPEN_TRACE);
                    persistDir(guard, privateBase);
                }
                registry.verifyHeaderOnly(OPEN_TRACE);
            }

            LocalWorkspaceHost host = new LocalWorkspaceHost(
                    privateBase, baseIdentity, target, guard, utc, tickerNanos, io, registry, lockChannel, lock);
            success = true;
            return host;
        } finally {
            if (!success) {
                releaseLockHandles(lock, lockChannel);
            }
        }
    }

    /**
     * Creates an authority-bound, thread-safe {@link Workspaces} facade after successful recovery.
     *
     * @param authority trusted session authority context
     * @return authority-bound {@link Workspaces} facade
     */
    @Override
    public Workspaces sessions(CallContext authority) {
        Objects.requireNonNull(authority, "authority");
        requireOperational(authority.traceId());
        return new SessionFacade(authority);
    }

    /**
     * Returns the local resolver while this host is open and recovered.
     *
     * @return local workspace resolver
     */
    @Override
    public LocalWorkspaceResolver resolver() {
        requireOperational("resolver");
        return resolver;
    }

    /**
     * Runs serialized startup recovery once; concurrent callers share the first recovery stage,
     * and repeated callers after success observe an already-completed stage.
     *
     * @return stage completing when the host enters {@code OPEN}
     */
    @Override
    public CompletionStage<Void> recover() {
        CompletableFuture<Void> shared;
        boolean launcher = false;
        synchronized (recoveryLock) {
            State current = state.get();
            if (current == State.OPEN) {
                return CompletableFuture.completedFuture(null);
            }
            if (current == State.CLOSING || current == State.CLOSED) {
                return CompletableFuture.failedFuture(WorkspaceException.of("CLOSED", RECOVER_TRACE));
            }
            if (current == State.SEALED) {
                return CompletableFuture.failedFuture(WorkspaceException.of("STORE_UNAVAILABLE", RECOVER_TRACE));
            }
            if (current == State.RECOVERING && recoveryFuture != null) {
                shared = recoveryFuture;
            } else if (state.compareAndSet(State.NEW, State.RECOVERING)) {
                recoveryFuture = new CompletableFuture<>();
                shared = recoveryFuture;
                launcher = true;
            } else {
                // Re-read after CAS race.
                return recover();
            }
        }

        if (launcher) {
            try {
                io.execute(() -> runRecovery(shared));
            } catch (RejectedExecutionException ex) {
                state.compareAndSet(State.RECOVERING, State.NEW);
                synchronized (recoveryLock) {
                    recoveryFuture = null;
                }
                WorkspaceException busy = WorkspaceException.of("BUSY", RECOVER_TRACE);
                shared.completeExceptionally(busy);
            }
        }
        return shared.thenApply(v -> null);
    }

    /**
     * Idempotently closes this host on the calling management thread, sealing new admissions,
     * invalidating active pins, waiting for recovery and outstanding I/O to finish, and releasing
     * the exclusive base file lock exactly once.
     */
    @Override
    public void close() {
        synchronized (closeLock) {
            State prev;
            while (true) {
                prev = state.get();
                if (prev == State.CLOSED) {
                    return;
                }
                if (prev == State.CLOSING) {
                    break;
                }
                if (state.compareAndSet(prev, State.CLOSING)) {
                    break;
                }
            }

            // Wait for any in-flight recovery to finish before releasing file lock.
            CompletableFuture<Void> pendingRecovery;
            synchronized (recoveryLock) {
                pendingRecovery = recoveryFuture;
            }
            if (pendingRecovery != null && !pendingRecovery.isDone()) {
                try {
                    pendingRecovery.join();
                } catch (RuntimeException ignored) {
                    // Recovery may fail with CLOSED or STORE_UNAVAILABLE while closing.
                }
            }

            coordinator.shutdownAndAwaitDrain();

            if (!lockReleased) {
                lockReleased = true;
                releaseLockHandles(ownerLock, lockChannel);
            }
            state.set(State.CLOSED);
        }
    }

    /**
     * Exposes the internal coordinator for package-internal testing and compaction verification.
     *
     * @return internal {@link LeaseCoordinator}
     */
    public LeaseCoordinator coordinator() {
        return coordinator;
    }

    /**
     * Executes recovery on the bounded I/O executor, transitioning {@code RECOVERING -> OPEN}
     * unless {@code close()} won the race or a storage error sealed the host.
     *
     * @param future shared recovery completion future
     */
    private void runRecovery(CompletableFuture<Void> future) {
        try {
            if (state.get() != State.RECOVERING) {
                future.completeExceptionally(WorkspaceException.of("CLOSED", RECOVER_TRACE));
                return;
            }
            coordinator.recoverAll(RECOVER_TRACE);
            if (state.compareAndSet(State.RECOVERING, State.OPEN)) {
                future.complete(null);
            } else {
                // close() raced recovery and won against reopening.
                future.completeExceptionally(WorkspaceException.of("CLOSED", RECOVER_TRACE));
            }
        } catch (WorkspaceException ex) {
            state.compareAndSet(State.RECOVERING, State.SEALED);
            future.completeExceptionally(ex);
        } catch (Exception ex) {
            state.compareAndSet(State.RECOVERING, State.SEALED);
            future.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", RECOVER_TRACE));
        }
    }

    /**
     * Checks that the host has completed recovery and is still open before returning sessions or
     * the resolver.
     *
     * @param traceId correlation trace ID for typed closed/sealed errors
     */
    private void requireOperational(String traceId) {
        State current = state.get();
        switch (current) {
            case NEW, RECOVERING -> throw new IllegalStateException("WorkspaceHost has not completed recover()");
            case OPEN -> {}
            case CLOSING, CLOSED -> throw WorkspaceException.of("CLOSED", traceId);
            case SEALED -> throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Persists a directory via {@link HostGuard#persist(Path)}, mapping failures to
     * {@code STORE_UNAVAILABLE}.
     */
    private static void persistDir(HostGuard guard, Path dir) {
        try {
            guard.persist(dir);
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", OPEN_TRACE);
        }
    }

    /**
     * Releases the file lock and underlying channel in reverse acquisition order without leaking.
     */
    private static void releaseLockHandles(FileLock lock, FileChannel channel) {
        if (lock != null) {
            try {
                if (lock.isValid()) {
                    lock.release();
                }
            } catch (IOException ignored) {
                // Best-effort release before closing the underlying channel.
            }
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Best-effort close on teardown.
            }
        }
    }

    /** Authority-bound {@link Workspaces} facade delegating to {@link LeaseCoordinator}. */
    private final class SessionFacade implements Workspaces {
        private final CallContext authority;

        /**
         * Binds a session facade to {@code authority}.
         *
         * @param authority validated session authority
         */
        private SessionFacade(CallContext authority) {
            this.authority = authority;
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<WorkspaceLease> acquire(WorkspaceRequest request, CallContext ctx) {
            return coordinator.acquire(authority, request, ctx);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<WorkspaceView> describe(WorkspaceRef ref, CallContext ctx) {
            return coordinator.describe(authority, ref, ctx);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<WorkspaceLease> renew(LeaseId id, Duration ttl, CallContext ctx) {
            return coordinator.renew(authority, id, ttl, ctx);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ReleaseResult> release(LeaseId id, ReleaseMode mode) {
            return coordinator.release(authority, id, mode);
        }
    }

    /** Local resolver view delegating to {@link LeaseCoordinator#pin(WorkspaceLease, CallContext)}. */
    private final class ResolverView implements LocalWorkspaceResolver {
        /** Creates the host-bound local resolver view. */
        private ResolverView() {}

        /** {@inheritDoc} */
        @Override
        public CompletionStage<RootPin> pin(WorkspaceLease lease, CallContext ctx) {
            return coordinator.pin(lease, ctx);
        }
    }
}
