package io.github.izuloom.korda.mxc.dev;

/**
 * Exact phase selector used to validate a Dev lifecycle call; phase availability remains
 * version/backend specific. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 */
public enum LifecyclePhase {
  /**
   * Exact wire value: provision. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  PROVISION("provision"),
  /**
   * Exact wire value: start. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  START("start"),
  /**
   * Exact wire value: stop. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  STOP("stop"),
  /**
   * Exact wire value: deprovision. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  DEPROVISION("deprovision"),
  /**
   * Exact wire value: exec. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  EXEC("exec"),
  /**
   * Exact wire value: provision-session. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   */
  PROVISION_SESSION("provision-session"),
  /**
   * Exact wire value: deprovision-session. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   */
  DEPROVISION_SESSION("deprovision-session");
  private final String wireName;

  private LifecyclePhase(String wireName) {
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
