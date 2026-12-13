package io.github.izuloom.korda.mxc.config;

/**
 * Transport selector with exact lower-case wire names. Instances are immutable.
 */
public enum NetworkProtocol {
  /**
   * Exact wire value: tcp.
   */
  TCP("tcp"),
  /**
   * Exact wire value: udp.
   */
  UDP("udp"),
  /**
   * Exact wire value: icmp.
   */
  ICMP("icmp"),
  /**
   * Exact wire value: any.
   */
  ANY("any");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private NetworkProtocol(String wireName) {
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
