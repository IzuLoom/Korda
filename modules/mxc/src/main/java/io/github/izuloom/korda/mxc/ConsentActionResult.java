package io.github.izuloom.korda.mxc;

/**
 * Exact consent action result, preserving dismissal and policy-blocked distinctions. Validation:
 * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 */
public enum ConsentActionResult {
  /**
   * Exact wire value: granted. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  GRANTED("granted"),
  /**
   * Exact wire value: denied. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  DENIED("denied"),
  /**
   * Exact wire value: dismissed. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  DISMISSED("dismissed"),
  /**
   * Exact wire value: withdrawn. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  WITHDRAWN("withdrawn"),
  /**
   * Exact wire value: alreadyGranted. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  ALREADY_GRANTED("alreadyGranted"),
  /**
   * Exact wire value: policyBlocked. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  POLICY_BLOCKED("policyBlocked"),
  /**
   * Exact wire value: notApplicable. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  NOT_APPLICABLE("notApplicable");
  private final String wireName;

  private ConsentActionResult(String wireName) {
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
