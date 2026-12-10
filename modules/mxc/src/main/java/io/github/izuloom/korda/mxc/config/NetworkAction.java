package io.github.izuloom.korda.mxc.config;

/**
 * Explicit network policy action. Omission is represented by Optional.empty and keeps native
 * default-deny semantics. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 */
public enum NetworkAction {
  /**
   * Exact wire value: allow. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  ALLOW("allow"),
  /**
   * Exact wire value: deny. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  DENY("deny");
  private final String wireName;

  private NetworkAction(String wireName) {
    this.wireName = wireName;
  }

  /**
   * Returns this constant's exact, case-sensitive wire spelling. This value is never inferred from
   * enum.name(). Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String wireName() {
    return wireName;
  }
}
