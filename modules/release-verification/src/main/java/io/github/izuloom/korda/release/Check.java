package io.github.izuloom.korda.release;

/**
 * Thread-safe synchronous verification callback executed for each logical {@link Operation}.
 *
 * <p>Implementations return normally only after validating the operation. A thrown
 * {@link Exception} or {@link AssertionError} records a failed operation with its logical index.
 * Interrupts request cancellation and preserve the interrupt flag. Fatal virtual machine errors
 * escape after best-effort evidence preservation.
 */
@FunctionalInterface
public interface Check {

    /**
     * Executes and validates one logical operation.
     *
     * @param operation immutable operation inputs, seed, deadline, and optional fixture reference
     * @throws Exception if verification fails with a checked or runtime exception
     */
    void run(Operation operation) throws Exception;
}
