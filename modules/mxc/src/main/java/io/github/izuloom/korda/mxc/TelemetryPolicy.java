package io.github.izuloom.korda.mxc;

/**
 * Native administrative telemetry policy; Linux is NOT_APPLICABLE. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 */
public enum TelemetryPolicy {
  /**
   * Exact wire value: unrestricted. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  UNRESTRICTED("unrestricted"),
  /**
   * Exact wire value: allowed. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  ALLOWED("allowed"),
  /**
   * Exact wire value: blocked. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  BLOCKED("blocked"),
  /**
   * Exact wire value: not-applicable. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  private TelemetryPolicy(String wireName) {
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

  /**
   * Mirrors the native policy predicate: true for UNRESTRICTED, ALLOWED and NOT_APPLICABLE; false
   * only for BLOCKED. This policy predicate does not override consent or imply Linux telemetry
   * collection. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean allowsCollection() {
    return this != BLOCKED;
  }
}
