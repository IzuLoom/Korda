package io.github.izuloom.korda.sandbox;

/**
 * Stable sandbox policy axes evaluated during admission.
 *
 * <p>Each feature defines its own canonical value grammar validated before evidence reduction.
 * GPU selector assignment is distinct from {@link #VRAM} caps, and process observation is distinct
 * from {@link #PROCESS_TREE} ownership.
 */
public enum Feature {
    /** Workspace mapping isolation bound by the verified mapping digest. */
    FILESYSTEM,
    /** Immutable tool installation bound by the verified tool digest. */
    TOOL_IDENTITY,
    /** Executable allowlist manifest bound by its SHA-256 digest. */
    EXEC_ALLOWLIST,
    /** Caller-allowed environment key set bound by its framed SHA-256 digest. */
    ENVIRONMENT,
    /** Network isolation mode ({@code deny} or {@code profile/<sha256>}). */
    NETWORK,
    /** Hard CPU quota ceiling in {@code quota/period} microseconds. */
    CPU,
    /** Hard memory limit in positive decimal bytes. */
    MEMORY,
    /** Hard process count ceiling as a positive decimal integer. */
    PIDS,
    /** Hard disk quota limit in positive decimal bytes. */
    DISK,
    /** Registered GPU selector identifier. */
    GPU,
    /** Hard GPU video memory limit in positive decimal bytes. */
    VRAM,
    /** Hard wall-clock runtime ceiling in positive decimal milliseconds. */
    WALL,
    /** Verifiable descendant process-tree containment and group termination. */
    PROCESS_TREE,
    /** Verified support for reusable sandbox leases across sequential processes. */
    REUSE
}
