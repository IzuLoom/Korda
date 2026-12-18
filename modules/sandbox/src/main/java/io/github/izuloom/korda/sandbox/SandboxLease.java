package io.github.izuloom.korda.sandbox;

import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Durable, serially coordinated sandbox lease governing preparation, process launch, inspection,
 * bounded stop, and verified resource destruction.
 *
 * <p>Repeated terminal operations share the same result. Cancelling an observer stage never mutates
 * the underlying lifecycle state.
 */
public interface SandboxLease {

    /**
     * Returns the stable opaque identifier assigned to this sandbox lease.
     *
     * @return immutable sandbox lease identifier
     */
    String id();

    /**
     * Revalidates workspace, host build, tool, and backend policy and transitions the lease to
     * {@link Phase#READY} idempotently.
     *
     * @return stage completing when the lease is ready for execution
     */
    CompletionStage<Void> start();

    /**
     * Admits and launches a verified {@link Launch} inside this sandbox lease, enforcing at most
     * one concurrent process and respecting {@link Mode#ONE_SHOT} or verified {@link Mode#REUSABLE}
     * semantics.
     *
     * @param launch immutable process launch specification
     * @return stage completing with the running {@link SandboxedProcess}
     */
    CompletionStage<SandboxedProcess> execute(Launch launch);

    /**
     * Returns the latest committed lifecycle {@link Status} snapshot for this lease.
     *
     * @return stage completing with the current {@link Status}
     */
    CompletionStage<Status> inspect();

    /**
     * Seals new launches, initiates cooperative termination, and escalates after the explicit
     * {@code grace} period (0 to 30,000 ms, capped by remaining lease budget) until the group is
     * confirmed empty.
     *
     * @param grace cooperative shutdown grace period in whole milliseconds ({@code 0..30000 ms})
     * @return stage completing with the observed terminal or stopped {@link Status}
     */
    CompletionStage<Status> stop(Duration grace);

    /**
     * Waits for stop, process cleanup, host group emptiness proof, authority revocation, and
     * durable receipt persistence before returning the terminal or pending {@link CleanupReceipt}.
     *
     * @return stage completing with the durable {@link CleanupReceipt}
     */
    CompletionStage<CleanupReceipt> destroy();
}
