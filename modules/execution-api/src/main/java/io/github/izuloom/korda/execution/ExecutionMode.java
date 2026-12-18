package io.github.izuloom.korda.execution;

/**
 * Explicit immutable trust mode selecting whether execution runs on a trusted local host or
 * requires an isolated sandbox backend.
 *
 * <p>The backend mode must match at admission; a refused restricted request can never silently fall
 * back to trusted local execution.
 */
public enum ExecutionMode {
    /** Execution explicitly authorized for a trusted local command runner. */
    LOCAL_TRUSTED,
    /** Execution requiring an isolated sandbox backend. */
    SANDBOX_REQUIRED
}
