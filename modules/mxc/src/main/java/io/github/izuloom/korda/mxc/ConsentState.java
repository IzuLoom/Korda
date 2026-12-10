package io.github.izuloom.korda.mxc;

/**
 * Stored/effective consent state; Linux returns NOT_APPLICABLE. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 */
public enum ConsentState {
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
   * Exact wire value: undetermined. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  UNDETERMINED("undetermined"),
  /**
   * Exact wire value: not-applicable. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  private ConsentState(String wireName) {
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

  /**
   * Returns true only for GRANTED, mirroring optional-collection semantics; Required events are a
   * separate upstream concept and no Linux collection is enabled. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the value described above
   */
  public boolean allowsCollection() {
    return this == GRANTED;
  }

  /**
   * Returns true only for UNDETERMINED before policy evaluation; the Linux NOT_APPLICABLE value
   * returns false. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean needsPrompt() {
    return this == UNDETERMINED;
  }
}
