package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.LocalWorkspaceHost;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Entry factory for opening an exclusive local {@link WorkspaceHost} over one private host base.
 *
 * <p>No global default host is provided. Callers retain ownership of injected clocks, guards, and
 * executors and must call {@link WorkspaceHost#recover()} before using sessions or the resolver.
 */
public final class LocalWorkspaces {
    /** Prevents instantiation of this stateless factory class. */
    private LocalWorkspaces() {
        throw new UnsupportedOperationException();
    }

    /**
     * Validates and exclusively locks {@code privateBase} on the calling administrative thread and
     * returns an unstarted {@link WorkspaceHost}.
     *
     * @param privateBase absolute private directory provisioned exclusively for this host
     * @param target concrete target identity owned by this host
     * @param guard host-supplied policy, identity, safety, quiescence, and persistence guard
     * @param utc UTC wall clock for durable expiration timestamps
     * @param tickerNanos monotonic nanosecond supplier for local timeout and TTL tracking
     * @param io bounded I/O executor used for worker and guard invocations
     * @return unstarted {@link WorkspaceHost} requiring {@link WorkspaceHost#recover()} before use
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code privateBase} is not absolute
     * @throws WorkspaceException on lock contention ({@code BUSY}), unsafe base ({@code UNSAFE_PATH}), or storage failure ({@code STORE_UNAVAILABLE})
     */
    public static WorkspaceHost open(
            Path privateBase,
            TargetRef target,
            HostGuard guard,
            Clock utc,
            LongSupplier tickerNanos,
            Executor io) {
        return LocalWorkspaceHost.open(privateBase, target, guard, utc, tickerNanos, io);
    }
}
