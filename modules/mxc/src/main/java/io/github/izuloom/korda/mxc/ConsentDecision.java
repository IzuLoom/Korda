package io.github.izuloom.korda.mxc;

/**
 * Synchronous host-presenter choice; mapped internally to ABI 1, 0 and 2 respectively. Instances
 * are immutable.
 */
public enum ConsentDecision {
  /**
   * Exact wire value: yes.
   */
  YES("yes"),
  /**
   * Exact wire value: no.
   */
  NO("no"),
  /**
   * Exact wire value: dismissed.
   */
  DISMISSED("dismissed");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ConsentDecision(String wireName) {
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
}
