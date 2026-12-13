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

    public OwnedSandbox(MemorySegment handle) {
        this(handle, NativeGateway::mxc_sandbox_free);
    }
    OwnedSandbox(MemorySegment handle, Consumer<MemorySegment> destructor) {
        this.handle = Objects.requireNonNull(handle);
        this.destructor = Objects.requireNonNull(destructor);
        if (handle.address() == 0) throw new IllegalArgumentException("An owned sandbox cannot be null");
        ResourceCounters.handleAcquired();
    }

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

    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Native sandbox accessed by a competing owner");
    }

    @Override public void close() {
        requireOwner();
        if (releaseAttempted) return;
        if (calls != 0) throw new IllegalStateException("Native sandbox released during an active call");
        releaseAttempted = true;
        NativeCleanup.release(handle, destructor);
        released = true;
        ResourceCounters.handleReleased();
    }
    public boolean nativeResourcesReleased() { return released; }
}
