package io.github.izuloom.korda.mxc;

/**
 * Java terminal-cause observation accompanying the native exit code and timeout bit. Later drain
 * timeout is a separate failure and never rewrites this published outcome. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 */
public enum TerminationReason {
  /**
   * Observed native termination before an owner-issued kill, including nonzero exit or backend
   * signal encoding. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  EXITED,
  /**
   * The native timeout marker is true; this reason takes precedence over competing Java kill
   * requests. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   */
  EXECUTION_TIMEOUT,
  /**
   * Owned run/capture cancellation was the first cause for which the control owner successfully
   * issued kill. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   */
  CANCELLED,
  /**
   * Explicit termination was the first cause for which the control owner successfully issued kill.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   */
  TERMINATED,
  /**
   * Client/process close was the first cause for which the control owner successfully issued kill.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   */
  CLIENT_CLOSED,
  /**
   * FAIL capture overflow was the first cause for which the control owner successfully issued kill.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   */
  CAPTURE_LIMIT;
}
