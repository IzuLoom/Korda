package io.github.izuloom.korda.mxc.dev;

/**
 * Exact phase selector used to validate a Dev lifecycle call; phase availability remains
 * version/backend specific. Instances are immutable.
 */
public enum LifecyclePhase {
  /**
   * Exact wire value: provision.
   */
  PROVISION("provision"),
  /**
   * Exact wire value: start.
   */
  START("start"),
  /**
   * Exact wire value: stop.
   */
  STOP("stop"),
  /**
   * Exact wire value: deprovision.
   */
  DEPROVISION("deprovision"),
  /**
   * Exact wire value: exec.
   */
  EXEC("exec"),
  /**
   * Exact wire value: provision-session.
   */
  PROVISION_SESSION("provision-session"),
  /**
   * Exact wire value: deprovision-session.
   */
  DEPROVISION_SESSION("deprovision-session");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private LifecyclePhase(String wireName) {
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
