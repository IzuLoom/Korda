package io.github.izuloom.korda.mxc;

/**
 * Explicit process stdio selection; PTY is a separate operation. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 */
public enum StdioMode {
  /**
   * Create independently owned pipe endpoints managed by the bounded pump. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   */
  PIPE,
  /**
   * Inherit host stdio; Bubblewrap supports this, while the pinned LXC route rejects it. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   */
  INHERIT;
}
