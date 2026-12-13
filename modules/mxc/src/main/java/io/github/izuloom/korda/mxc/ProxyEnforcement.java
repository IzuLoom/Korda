package io.github.izuloom.korda.mxc;

/**
 * Native Bubblewrap proxy capability result; unknown values reject an incompatible runtime rather
 * than implying support. Instances are immutable.
 */
public enum ProxyEnforcement {
  /**
   * Exact wire value: supported.
   */
  SUPPORTED("supported"),
  /**
   * Exact wire value: unsupported.
   */
  UNSUPPORTED("unsupported");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ProxyEnforcement(String wireName) {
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
