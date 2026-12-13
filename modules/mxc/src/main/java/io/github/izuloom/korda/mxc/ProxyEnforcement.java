package io.github.izuloom.korda.mxc;

/**
 * Native Bubblewrap proxy capability result; unknown values reject an incompatible runtime rather
 * than implying support. Validation: Non-null and immutable-value rules apply. Values own defensive
 * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
 * null members and are unmodifiable. No native resource is retained. Immutable values may be freely
 * shared across threads.
 */
public enum ProxyEnforcement {
  /**
   * Exact wire value: supported. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  SUPPORTED("supported"),
  /**
   * Exact wire value: unsupported. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  UNSUPPORTED("unsupported");
  private final String wireName;

  private ProxyEnforcement(String wireName) {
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
