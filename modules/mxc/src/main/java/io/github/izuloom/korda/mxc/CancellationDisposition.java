package io.github.izuloom.korda.mxc;

/**
 * Outcome of requesting operation cancellation; acceptance never claims that a blocked native call
 * was preempted or execution has stopped. Instances are immutable.
 */
public enum CancellationDisposition {
  /**
   * This call linearized the cancellation request; the observer completes with
   * CancellationException while actual cleanup may remain in progress.
   */
  ACCEPTED,
  /**
   * The same cancellation request already exists.
   */
  ALREADY_REQUESTED,
  /**
   * The operation result was already terminal before the request.
   */
  ALREADY_COMPLETED;
}
