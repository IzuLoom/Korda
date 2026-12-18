package io.github.izuloom.korda.execution;

/**
 * Evidence-backed cleanup disposition tracked orthogonally from process {@link Outcome}.
 */
public enum Cleanup {
    /** Quiescence and resource release were positively proven by the backend and workspace slot. */
    CLEAN,
    /** Cleanup proof is incomplete or failed; workspace slot remains sealed pending verification. */
    CLEANUP_PENDING
}
