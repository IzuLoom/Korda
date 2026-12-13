package io.github.izuloom.korda.mxc;

/**
 * Exact consent action result, preserving dismissal and policy-blocked distinctions. Instances are
 * immutable.
 */
public enum ConsentActionResult {
  /**
   * Exact wire value: granted.
   */
  GRANTED("granted"),
  /**
   * Exact wire value: denied.
   */
  DENIED("denied"),
  /**
   * Exact wire value: dismissed.
   */
  DISMISSED("dismissed"),
  /**
   * Exact wire value: withdrawn.
   */
  WITHDRAWN("withdrawn"),
  /**
   * Exact wire value: alreadyGranted.
   */
  ALREADY_GRANTED("alreadyGranted"),
  /**
   * Exact wire value: policyBlocked.
   */
  POLICY_BLOCKED("policyBlocked"),
  /**
   * Exact wire value: notApplicable.
   */
  NOT_APPLICABLE("notApplicable");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ConsentActionResult(String wireName) {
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
