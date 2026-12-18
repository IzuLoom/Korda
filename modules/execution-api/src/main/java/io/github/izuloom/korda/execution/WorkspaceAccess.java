package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;

/**
 * Synchronous host port resolving live workspace leases and holding exclusive writer-slot fences
 * across input staging, execution, artifact collection, and cleanup.
 */
public interface WorkspaceAccess {
    /**
     * Returns the live authorized {@link WorkspaceLease} matching the exact generation in
     * {@code ref}.
     *
     * @param ref exact workspace reference and generation
     * @param ctx trusted caller context
     * @return live {@link WorkspaceLease}
     */
    WorkspaceLease current(WorkspaceRef ref, CallContext ctx);

    /**
     * Acquires an exclusive writer fence for {@code spec}, stages verified immutable inputs, and
     * returns a close-once handle releasing the transient preparation fence.
     *
     * @param spec validated execution specification
     * @param ctx trusted caller context
     * @return close-once writer slot handle
     */
    AutoCloseable acquireSlot(ExecutionSpec spec, CallContext ctx);
}
