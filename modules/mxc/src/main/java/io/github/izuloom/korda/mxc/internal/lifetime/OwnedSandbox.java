package io.github.izuloom.korda.mxc.internal.lifetime;

import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import java.lang.foreign.MemorySegment;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Consumer;

/** A native handle whose every call and destructor is confined to its control owner. */
public final class OwnedSandbox implements AutoCloseable {
    private final Thread owner = Thread.currentThread();
    private final MemorySegment handle;
    private final Consumer<MemorySegment> destructor;
    private boolean releaseAttempted;
    private boolean released;
    private int calls;

    /** Takes ownership of a native sandbox using the SDK destructor. */
    public OwnedSandbox(MemorySegment handle) {
        this(handle, NativeGateway::mxc_sandbox_free);
    }
    /** Takes ownership of a non-null native sandbox and records its destructor and owning thread. */
    OwnedSandbox(MemorySegment handle, Consumer<MemorySegment> destructor) {
        this.handle = Objects.requireNonNull(handle);
        this.destructor = Objects.requireNonNull(destructor);
        if (handle.address() == 0) throw new IllegalArgumentException("An owned sandbox cannot be null");
        ResourceCounters.handleAcquired();
    }

    /** Calls an action with the borrowed handle on the owning thread before release has been requested. */
    public <T> T call(Function<MemorySegment, T> action) {
        requireOwner();
        if (releaseAttempted) throw new IllegalStateException("Native sandbox release has been requested");
        calls++;
        try {
            return action.apply(handle);
        } catch (OutOfMemoryError exhausted) {
            // The Native Image allocation edge must enter this lease's cleanup.
            throw exhausted;
        } finally {
            calls--;
        }
    }

    /** Rejects access by any thread other than the sandbox owner. */
    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Native sandbox accessed by a competing owner");
    }

    /** Releases the handle once on its owning thread after active calls have finished. */
    @Override public void close() {
        requireOwner();
        if (releaseAttempted) return;
        if (calls != 0) throw new IllegalStateException("Native sandbox released during an active call");
        releaseAttempted = true;
        NativeCleanup.release(handle, destructor);
        released = true;
        ResourceCounters.handleReleased();
    }
    /** Reports whether destruction completed successfully. */
    public boolean nativeResourcesReleased() { return released; }
}
