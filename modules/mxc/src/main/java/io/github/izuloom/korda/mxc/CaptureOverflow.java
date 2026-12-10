package io.github.izuloom.korda.mxc;

/**
 * Explicit capture overflow policy; neither choice silently loses the truncation observation.
 * Validation: Non-null and immutable-value rules apply. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 */
public enum CaptureOverflow {
  /**
   * Terminate the owned workload on the first over-limit byte and complete exceptionally with
   * retained partial bytes. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  FAIL,
  /**
   * Keep the prefix, mark truncation, and continue draining/discarding overflow until completion.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   */
  TRUNCATE;
}
