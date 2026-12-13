package io.github.izuloom.korda.mxc.config;

/**
 * Explicit network policy action. Omission is represented by Optional.empty and keeps native
 * default-deny semantics. Instances are immutable.
 */
public enum NetworkAction {
  /**
   * Exact wire value: allow.
   */
  ALLOW("allow"),
  /**
   * Exact wire value: deny.
   */
  DENY("deny");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private NetworkAction(String wireName) {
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
