package io.github.izuloom.korda.mxc;

/**
 * Stored/effective consent state; Linux returns NOT_APPLICABLE. Instances are immutable.
 */
public enum ConsentState {
  /**
   * Exact wire value: granted.
   */
  GRANTED("granted"),
  /**
   * Exact wire value: denied.
   */
  DENIED("denied"),
  /**
   * Exact wire value: undetermined.
   */
  UNDETERMINED("undetermined"),
  /**
   * Exact wire value: not-applicable.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ConsentState(String wireName) {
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

  /**
   * Returns true only for GRANTED, mirroring optional-collection semantics; Required events are a
   * separate upstream concept and no Linux collection is enabled.
   *
   * @return {@code true} for {@link ConsentState#GRANTED}
   */
  public boolean allowsCollection() {
    return this == GRANTED;
  }

  /**
   * Returns true only for UNDETERMINED before policy evaluation; the Linux NOT_APPLICABLE value
   * returns false.
   *
   * @return {@code true} for {@link ConsentState#UNDETERMINED} before policy evaluation
   */
  public boolean needsPrompt() {
    return this == UNDETERMINED;
  }
}
