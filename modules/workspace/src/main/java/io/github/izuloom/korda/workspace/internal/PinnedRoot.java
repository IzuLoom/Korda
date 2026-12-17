package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Concrete {@link RootPin} bound to one active lease generation, serializing all pin and channel
 * operations under the slot's reentrant I/O lock and revalidating live authority, lease liveness,
 * quiescence, and recorded root identities before every filesystem operation.
 */
public final class PinnedRoot implements RootPin {
    private final WorkspaceRef ref;
    private final CallContext originalAuthority;
    private final CallContext pinContext;
    private final GrantIndex grantIndex;
    private final HostGuard guard;
    private final Path jobDir;
    private final List<String> recordedIdentities;
    private final ReentrantLock ioLock;
    private final LivenessCheck livenessCheck;
    private final QuotaChannel.QuotaLedger quotaLedger;
    private final Runnable onRelease;

    private final List<QuotaChannel> openChannels = new ArrayList<>();
    private final Set<String> createdFileIdentities = new HashSet<>();
    private boolean closed;

    /**
     * Creates a live pinned handle for an active workspace generation.
     *
     * @param ref pinned workspace reference
     * @param originalAuthority session authority retained when the lease was acquired
     * @param pinContext attenuated call context supplied to {@code pin}
     * @param grantIndex compiled grant trie for this workspace's original grants
     * @param guard host guard for live policy, identity, safety, and quiescence checks
     * @param jobDir absolute host path to {@code jobs/<slot>/<generation>}
     * @param recordedIdentities seven recorded identities (job root followed by six area roots)
     * @param ioLock slot reentrant I/O lock
     * @param livenessCheck callback verifying host/slot/lease liveness and deadlines
     * @param quotaLedger slot cumulative byte quota ledger
     * @param onRelease callback releasing the slot pin fence once when closed
     */
    public PinnedRoot(
            WorkspaceRef ref,
            CallContext originalAuthority,
            CallContext pinContext,
            GrantIndex grantIndex,
            HostGuard guard,
            Path jobDir,
            List<String> recordedIdentities,
            ReentrantLock ioLock,
            LivenessCheck livenessCheck,
            QuotaChannel.QuotaLedger quotaLedger,
            Runnable onRelease) {
        this.ref = Objects.requireNonNull(ref, "ref");
        this.originalAuthority = Objects.requireNonNull(originalAuthority, "originalAuthority");
        this.pinContext = Objects.requireNonNull(pinContext, "pinContext");
        this.grantIndex = Objects.requireNonNull(grantIndex, "grantIndex");
        this.guard = Objects.requireNonNull(guard, "guard");
        this.jobDir = Objects.requireNonNull(jobDir, "jobDir");
        this.recordedIdentities = List.copyOf(recordedIdentities);
        this.ioLock = Objects.requireNonNull(ioLock, "ioLock");
        this.livenessCheck = Objects.requireNonNull(livenessCheck, "livenessCheck");
        this.quotaLedger = Objects.requireNonNull(quotaLedger, "quotaLedger");
        this.onRelease = Objects.requireNonNull(onRelease, "onRelease");
    }

    /**
     * Resolves and returns an existing authorized directory path while this pin remains open.
     *
     * @param dir logical directory reference
     * @param access required access right
     * @return existing absolute host directory path
     */
    @Override
    public Path directory(FileRef dir, Access access) {
        Objects.requireNonNull(dir, "dir");
        Objects.requireNonNull(access, "access");
        ioLock.lock();
        try {
            requireOpen();
            revalidatePin(dir, access, true);
            Path areaRoot = areaPath(dir.area());
            String areaId = areaIdentity(dir.area());
            return JobTree.resolveExistingDirectory(
                    areaRoot, areaId, dir.segments(), access, ref, guard, pinContext.traceId());
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Opens an owned read-only channel at offset zero for an existing regular single-link file.
     *
     * @param file logical file reference with non-empty segments
     * @param access {@link Access#READ} or {@link Access#EXPORT}
     * @return owned read-only channel
     */
    @Override
    public SeekableByteChannel read(FileRef file, Access access) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(access, "access");
        if (file.segments().isEmpty()) {
            throw new IllegalArgumentException("file segments must be non-empty");
        }
        if (access != Access.READ && access != Access.EXPORT) {
            throw new IllegalArgumentException("read accepts READ or EXPORT only");
        }
        ioLock.lock();
        try {
            requireOpen();
            revalidatePin(file, access, true);
            Path areaRoot = areaPath(file.area());
            String areaId = areaIdentity(file.area());
            JobTree.OpenedFile opened = JobTree.openForRead(
                    areaRoot, areaId, file.segments(), access, ref, guard, pinContext.traceId());
            return registerChannel(opened.channel(), file, access, false);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Creates a fresh regular file under an existing parent directory and returns an owned
     * quota-enforcing write-only channel at offset zero.
     *
     * @param file logical file reference with non-empty segments
     * @return owned write-only channel
     */
    @Override
    public SeekableByteChannel create(FileRef file) {
        Objects.requireNonNull(file, "file");
        if (file.segments().isEmpty()) {
            throw new IllegalArgumentException("file segments must be non-empty");
        }
        ioLock.lock();
        try {
            requireOpen();
            revalidatePin(file, Access.WRITE, true);
            Path areaRoot = areaPath(file.area());
            String areaId = areaIdentity(file.area());
            JobTree.OpenedFile opened = JobTree.openForCreate(
                    areaRoot, areaId, file.segments(), ref, guard, pinContext.traceId());
            if (!createdFileIdentities.add(opened.identity())) {
                JobTree.closeQuietly(opened.channel());
                throw WorkspaceException.of("UNSAFE_PATH", pinContext.traceId());
            }
            return registerChannel(opened.channel(), file, Access.WRITE, true);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Idempotently closes all channels opened from this pin, invalidates pinned paths, and releases
     * the slot pin fence exactly once.
     */
    @Override
    public void close() {
        ioLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            closeAllChannelsLocked();
            onRelease.run();
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Returns the count of currently open channels managed by this pin (used for diagnostics and
     * lifecycle assertions).
     *
     * @return open channel count
     */
    public int openChannelCount() {
        ioLock.lock();
        try {
            return openChannels.size();
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Invalidates this pin from the host (for example on {@code host.close()} or fence withdrawal),
     * closing all channels and releasing the slot fence idempotently.
     */
    public void invalidate() {
        close();
    }

    /**
     * Wraps a newly opened raw channel in a {@link QuotaChannel} and tracks it for deterministic
     * teardown when this pin closes.
     *
     * @param raw underlying OS byte channel
     * @param file logical file reference
     * @param access effective access right
     * @param writable {@code true} for write-only create channels
     * @return managed {@link QuotaChannel}
     */
    private QuotaChannel registerChannel(
            SeekableByteChannel raw,
            FileRef file,
            Access access,
            boolean writable) {
        QuotaChannel[] holder = new QuotaChannel[1];
        QuotaChannel wrapped = new QuotaChannel(
                raw,
                ioLock,
                (f, a) -> revalidateChannel(f, a),
                writable ? quotaLedger : null,
                file,
                access,
                writable,
                pinContext.traceId(),
                () -> openChannels.remove(holder[0]));
        holder[0] = wrapped;
        openChannels.add(wrapped);
        return wrapped;
    }

    /**
     * Rechecks pin liveness, lease expiry, live policy, grant trie, job identity, and host
     * quiescence before a pin operation. Invalidates the pin if host fence or lease liveness fails.
     *
     * @param target logical file or directory reference
     * @param access requested access right
     * @param checkGrant whether to verify {@link GrantIndex} on {@code target}
     */
    private void revalidatePin(FileRef target, Access access, boolean checkGrant) {
        String traceId = pinContext.traceId();
        if (!target.workspace().equals(ref)) {
            throw WorkspaceException.of("ACCESS_DENIED", traceId);
        }
        try {
            livenessCheck.verifyLive(traceId);
        } catch (WorkspaceException ex) {
            invalidate();
            throw ex;
        }
        boolean permitted;
        try {
            permitted = guard.permits(originalAuthority, pinContext, ref, livenessCheck.originalGrants());
        } catch (Exception ex) {
            permitted = false;
        }
        if (!permitted) {
            invalidate();
            throw WorkspaceException.of("ACCESS_DENIED", traceId);
        }
        if (!JobTree.isQuiescent(guard, ref)) {
            invalidate();
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        String currentJobId;
        try {
            currentJobId = JobTree.requireIdentity(guard, jobDir, traceId);
        } catch (WorkspaceException ex) {
            invalidate();
            throw ex;
        }
        if (!currentJobId.equals(recordedIdentities.get(0))) {
            invalidate();
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (checkGrant && !grantIndex.permits(target, access)) {
            throw WorkspaceException.of("ACCESS_DENIED", traceId);
        }
    }

    /**
     * Rechecks pin state, authority, grant, and fence before every channel read/write/seek/truncate;
     * withdraws the pin and closes all channels immediately if the fence or authority was revoked.
     *
     * @param target logical file reference
     * @param access required access right
     */
    private void revalidateChannel(FileRef target, Access access) {
        String traceId = pinContext.traceId();
        if (closed) {
            throw WorkspaceException.of("CLOSED", traceId);
        }
        revalidatePin(target, access, true);
    }

    /**
     * Throws {@link IllegalStateException} when this pin has already been closed.
     */
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("RootPin is closed");
        }
    }

    /**
     * Resolves the sibling root directory path for {@code area} beneath {@link #jobDir}.
     *
     * @param area workspace area
     * @return area directory path
     */
    private Path areaPath(Area area) {
        return jobDir.resolve(MappingCodec.areaDirectoryName(area));
    }

    /**
     * Returns the recorded identity for {@code area} from {@link #recordedIdentities}.
     *
     * @param area workspace area
     * @return recorded area identity
     */
    private String areaIdentity(Area area) {
        return recordedIdentities.get(area.ordinal() + 1);
    }

    /**
     * Closes every remaining channel registered on this pin while holding {@link #ioLock}.
     */
    private void closeAllChannelsLocked() {
        List<QuotaChannel> snapshot = new ArrayList<>(openChannels);
        openChannels.clear();
        for (QuotaChannel ch : snapshot) {
            ch.forceCloseFromPin();
        }
    }

    /** Callback verifying that the host, slot, and pinned lease snapshot remain active and unexpired. */
    public interface LivenessCheck {
        /**
         * Verifies host open state, active lease token, wall-clock expiry, and monotonic allowance.
         *
         * @param traceId correlation trace ID
         */
        void verifyLive(String traceId);

        /**
         * Returns the immutable original grant list bound to the active lease.
         *
         * @return original grants
         */
        List<io.github.izuloom.korda.workspace.Grant> originalGrants();
    }
}
