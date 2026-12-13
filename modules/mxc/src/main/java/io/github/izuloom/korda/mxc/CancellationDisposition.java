package io.github.izuloom.korda.mxc;

/**
 * Outcome of requesting operation cancellation; acceptance never claims that a blocked native call
 * was preempted or execution has stopped. Validation: Non-null and immutable-value rules apply.
 * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
 * preserve order, reject null members and are unmodifiable. No native resource is retained.
 * Immutable values may be freely shared across threads.
 */
public enum CancellationDisposition {
  /**
   * This call linearized the cancellation request; the observer completes with
   * CancellationException while actual cleanup may remain in progress. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   */
  ACCEPTED,
  /**
   * The same cancellation request already exists. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  ALREADY_REQUESTED,
  /**
   * The operation result was already terminal before the request. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   */
  ALREADY_COMPLETED;
}
