package io.github.izuloom.korda.mxc.config;

/**
 * Cross-platform UI intent retained for structural coverage. Upstream Bubblewrap/LXC ignore it;
 * Java rejects every explicit ui object before execution with POLICY_VALIDATION. Instances are
 * immutable.
 */
public enum ClipboardPolicy {
  /**
   * Exact wire value: none.
   */
  NONE("none"),
  /**
   * Exact wire value: read.
   */
  READ("read"),
  /**
   * Exact wire value: write.
   */
  WRITE("write"),
  /**
   * Exact wire value: all.
   */
  ALL("all");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ClipboardPolicy(String wireName) {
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
