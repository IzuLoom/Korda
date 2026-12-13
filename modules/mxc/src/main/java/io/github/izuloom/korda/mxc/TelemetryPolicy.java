package io.github.izuloom.korda.mxc;

/**
 * Native administrative telemetry policy; Linux is NOT_APPLICABLE. Instances are immutable.
 */
public enum TelemetryPolicy {
  /**
   * Exact wire value: unrestricted.
   */
  UNRESTRICTED("unrestricted"),
  /**
   * Exact wire value: allowed.
   */
  ALLOWED("allowed"),
  /**
   * Exact wire value: blocked.
   */
  BLOCKED("blocked"),
  /**
   * Exact wire value: not-applicable.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private TelemetryPolicy(String wireName) {
    this.wireName = wireName;
  }

  /**
   * Returns this constant's exact, case-sensitive wire spelling. This value is never inferred from
   * enum.name().
   *
   * @return the exact case-sensitive wire identifier
   */
  public String wireName() {
    return wireName;
  }

  /**
   * Mirrors the native policy predicate: true for UNRESTRICTED, ALLOWED and NOT_APPLICABLE; false
   * only for BLOCKED. This policy predicate does not override consent or imply Linux telemetry
   * collection.
   *
   * @return mirrors the native policy predicate: true for UNRESTRICTED, ALLOWED and NOT_APPLICABLE
   */
  public boolean allowsCollection() {
    return this != BLOCKED;
  }
}
