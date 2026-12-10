package io.github.izuloom.korda.mxc.internal.async;

import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.Notifications;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import java.lang.foreign.Arena;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Admitted synchronous native invocation with cancellation of observation only. */
public final class HandlelessCall<T> {
    private final Object lock = new Object();
    private final CompletableFuture<CleanupReport> cleanup = new CompletableFuture<>();
    private final Operation<T> operation = new Operation<>(lock, () -> {}, cleanup);
    private final Function<Arena, T> body;
    private final ClientLifetime.Admission admission;
    private boolean started;
    private volatile Object retainedRelease;
    private volatile Arena retainedArena;

    public HandlelessCall(ClientLifetime client, Function<Arena, T> body) {
        this.body = java.util.Objects.requireNonNull(body);
        admission = client.admit(this::requestClose);
    }
    public Operation<T> operation() { return operation; }
    public void start() {
        synchronized (lock) {
            if (started) throw new IllegalStateException("Lifecycle invocation is already scheduled");
            started = true;
        }
        try { Thread.ofPlatform().daemon(true).name("mxc-lifecycle").start(this::run); }
        catch (Throwable failure) { operation.fail(failure); completeCleanup(); throw failure; }
    }
    private void run() {
        ResourceCounters.controlOwnerStarted();
        Arena arena = null;
        try {
            arena = Arena.ofConfined();
            // The shared cancellation lock is also the dispatch decision point.
            // Once this decision wins, the confined call remains owned until return.
            synchronized (lock) { if (operation.cancelled()) return; }
            operation.succeed(body.apply(arena));
        } catch (Throwable failure) {
            Throwable observable = failure;
            if (NativeCleanup.unconfirmed(failure)) {
                retainedRelease = failure;
                observable = NativeCleanup.detachedFailure(failure);
            }
            operation.fail(observable instanceof MxcException ? observable : new MxcException(ErrorCode.INTERNAL_ERROR,
                    "MXC lifecycle invocation failed", Optional.empty(), Optional.empty(), Optional.of(observable)));
        } finally {
            try {
                if (retainedRelease != null) retainedArena = arena;
                else if (arena != null) arena.close();
            } finally { ResourceCounters.controlOwnerFinished(); completeCleanup(); }
        }
    }
    private void requestClose() {
        operation.cancel();
        java.lang.ref.Reference.reachabilityFence(retainedRelease);
        java.lang.ref.Reference.reachabilityFence(retainedArena);
    }
    private void completeCleanup() {
        if (retainedRelease != null) return;
        CleanupReport report = new CleanupReport(true, List.of());
        admission.release(report);
        Notifications.succeed(cleanup, report);
    }
}
